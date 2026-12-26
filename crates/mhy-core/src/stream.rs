//! 直播拉流：FFmpeg 拉取 FLV 直播流，限帧率输出 rawvideo 管道。
//! 读取线程与识别线程分离：通道容量 1，识别忙时丢弃旧帧，
//! 保证识别的永远是最新画面，不会因积压越拖越旧。

use std::io::{BufRead, BufReader, Read};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc};
use std::time::Duration;

use anyhow::{Context, Result};

pub const FRAME_WIDTH: u32 = 1280;
pub const FRAME_HEIGHT: u32 = 720;

pub fn run_ffmpeg_stream<F>(
    url: &str,
    fps: u64,
    running: Arc<AtomicBool>,
    mut on_frame: F,
) -> Result<(bool, u64)>
where
    F: FnMut(&[u8], u32, u32) -> bool,
{
    crate::log::log(&format!("ffmpeg 启动拉流 url={}", &url[..url.len().min(120)]));
    let mut cmd = Command::new("ffmpeg");
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let mut child = cmd
        .args([
            "-hide_banner",
            "-loglevel", "error",
            "-fflags", "nobuffer+flush_packets",
            "-flags", "low_delay",
            "-probesize", "32768",
            "-analyzeduration", "0",
            "-max_delay", "0",
            "-rw_timeout", "10000000",
            "-user_agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "-headers", "Referer: https://live.douyin.com/\r\n",
            "-i", url,
            "-an",
            "-vf", &format!("fps={},scale={FRAME_WIDTH}:{FRAME_HEIGHT}", fps.clamp(1, 30)),
            "-f", "rawvideo",
            "-pix_fmt", "bgr24",
            "pipe:1",
        ])
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .context("启动 ffmpeg 失败，请确认已安装 FFmpeg 并在 PATH 中")?;

    if let Some(stderr) = child.stderr.take() {
        std::thread::spawn(move || {
            for line in BufReader::new(stderr).lines().map_while(|l| l.ok()) {
                crate::log::log(&format!("ffmpeg: {line}"));
            }
        });
    }

    let mut stdout = child.stdout.take().expect("stdout piped");
    let frame_size = (FRAME_WIDTH * FRAME_HEIGHT * 3) as usize;
    let (tx, rx) = mpsc::sync_channel::<Vec<u8>>(1);
    let dropped = Arc::new(AtomicU64::new(0));
    let received = Arc::new(AtomicU64::new(0));
    let (dropped_r, received_r) = (dropped.clone(), received.clone());
    let reader = std::thread::spawn(move || {
        let mut buf = vec![0u8; frame_size];
        while stdout.read_exact(&mut buf).is_ok() {
            received_r.fetch_add(1, Ordering::Relaxed);
            // 通道满说明识别还没处理完上一帧：丢弃当前帧保最新节奏，
            // 下一帧进来时识别线程大概率已空闲。
            if tx.try_send(buf.clone()).is_err() {
                dropped_r.fetch_add(1, Ordering::Relaxed);
            }
        }
        crate::log::log("ffmpeg 输出结束（流中断或进程退出）");
    });

    let mut hit = false;
    let mut decoded: u64 = 0;
    while running.load(Ordering::SeqCst) {
        match rx.recv_timeout(Duration::from_millis(500)) {
            Ok(frame) => {
                decoded += 1;
                if decoded % 15 == 0 {
                    crate::log::log(&format!(
                        "直播识别中: 已收帧={} 已识别={} 丢弃旧帧={}",
                        received.load(Ordering::Relaxed),
                        decoded,
                        dropped.load(Ordering::Relaxed)
                    ));
                }
                if !on_frame(&frame, FRAME_WIDTH, FRAME_HEIGHT) {
                    hit = true;
                    crate::log::log("直播二维码识别成功，停止拉流");
                    break;
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {
                if reader.is_finished() {
                    break;
                }
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
    let _ = child.kill();
    let status = child.wait();
    crate::log::log(&format!("ffmpeg 退出状态: {status:?}"));
    crate::log::log(&format!(
        "直播拉流结束 hit={hit} 已收帧={} 已识别={} 丢弃={}",
        received.load(Ordering::Relaxed),
        decoded,
        dropped.load(Ordering::Relaxed)
    ));
    Ok((hit || !running.load(Ordering::SeqCst), decoded))
}
