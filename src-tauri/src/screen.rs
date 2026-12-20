//! 屏幕捕获 + 二维码解码（Windows 目标）。
//! xcap 使用 image 0.25，bardecoder 使用 image 0.24，
//! 这里统一用原始 RGBA 字节在两者之间转换，避免版本冲突。

use mhy_core::models::GameType;
use mhy_core::scanner::parse_game_qrcode;

pub fn scan_screen_once() -> Option<(GameType, String)> {
    let monitors = xcap::Monitor::all().ok()?;
    let monitor = monitors.first()?;
    let image = monitor.capture_image().ok()?;
    let (w, h) = (image.width(), image.height());
    decode_rgba(image.as_raw(), w, h)
}

pub fn decode_rgba(data: &[u8], width: u32, height: u32) -> Option<(GameType, String)> {
    let img = image24::ImageBuffer::<image24::Rgba<u8>, _>::from_raw(width, height, data.to_vec())?;
    let dynamic = image24::DynamicImage::ImageRgba8(img);
    let decoder = bardecoder::default_decoder();
    for result in decoder.decode(&dynamic) {
        if let Ok(text) = result {
            if let Some(hit) = parse_game_qrcode(&text) {
                return Some(hit);
            }
        }
    }
    None
}

pub fn decode_bgr_frame(data: &[u8], width: u32, height: u32) -> Option<(GameType, String)> {
    let mut rgba = Vec::with_capacity(data.len() / 3 * 4);
    for px in data.chunks_exact(3) {
        rgba.extend_from_slice(&[px[2], px[1], px[0], 255]);
    }
    decode_rgba(&rgba, width, height)
}
