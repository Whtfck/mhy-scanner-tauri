//! 屏幕捕获 + 二维码解码。解码用 mhy-core 的 rxing（ZXing 移植）。

use mhy_core::models::GameType;
use mhy_core::scanner::decode_luma;

pub fn scan_screen_once() -> Option<(GameType, String)> {
    let monitors = xcap::Monitor::all().ok()?;
    // 优先主显示器
    let monitor = monitors
        .iter()
        .find(|m| m.is_primary())
        .or_else(|| monitors.first())?;
    let image = monitor.capture_image().ok()?;
    let (w, h) = (image.width(), image.height());
    let luma: Vec<u8> = image
        .as_raw()
        .chunks_exact(4)
        .map(|px| ((px[0] as u32 * 299 + px[1] as u32 * 587 + px[2] as u32 * 114) / 1000) as u8)
        .collect();
    decode_luma(&luma, w, h)
}

pub fn decode_bgr_frame(data: &[u8], width: u32, height: u32) -> Option<(GameType, String)> {
    let luma: Vec<u8> = data
        .chunks_exact(3)
        .map(|px| ((px[2] as u32 * 299 + px[1] as u32 * 587 + px[0] as u32 * 114) / 1000) as u8)
        .collect();
    decode_luma(&luma, width, height)
}
