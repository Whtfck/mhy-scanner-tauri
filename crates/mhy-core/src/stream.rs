//! 直播拉流：调用系统 FFmpeg（sidecar）输出 rawvideo 管道，逐帧回调。
//! 安全改进：不随包分发未锁定的 FFmpeg nightly；使用用户系统中的 ffmpeg，
//! 或在打包时锁定版本并校验哈希后作为 sidecar 放入。

use std::io::Read;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use anyhow::{Context, Result};

pub const FRAME_WIDTH: u32 = 1280;
pub const FRAME_HEIGHT: u32 = 720;

/// 拉取直播流并逐帧回调 BGR24 数据，直到 stop 置位或流结束。
/// 返回 Ok(true) 表示正常停止，Ok(false) 表示直播中断/流错误。
pub fn run_ffmpeg_stream<F>(
    url: &str,
    stop: Arc<AtomicBool>,
    mut on_frame: F,
) -> Result<bool>
where
    F: FnMut(&[u8], u32, u32) -> bool, // 返回 false 表示已命中，停止拉流
{
    let mut child: Child = Command::new("ffmpeg")
        .args([
            "-hide_banner",
            "-loglevel", "fatal",
            "-fflags", "nobuffer",
            "-flags", "low_delay",
            "-probesize", "32768",
            "-i", url,
            "-an",
            "-vf", &format!("scale={FRAME_WIDTH}:{FRAME_HEIGHT}"),
            "-f", "rawvideo",
            "-pix_fmt", "bgr24",
            "pipe:1",
        ])
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .context("启动 ffmpeg 失败，请确认已安装 FFmpeg 并在 PATH 中")?;

    let mut stdout = child.stdout.take().expect("stdout piped");
    let frame_size = (FRAME_WIDTH * FRAME_HEIGHT * 3) as usize;
    let mut buf = vec![0u8; frame_size];
    let mut hit = false;
    while !stop.load(Ordering::SeqCst) {
        if stdout.read_exact(&mut buf).is_err() {
            break;
        }
        if !on_frame(&buf, FRAME_WIDTH, FRAME_HEIGHT) {
            hit = true;
            break;
        }
    }
    let _ = child.kill();
    let _ = child.wait();
    Ok(hit || stop.load(Ordering::SeqCst))
}
