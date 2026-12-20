//! 屏幕捕获 + 二维码解码（Windows 目标；API 待在 Windows 上验证）。

use mhy_core::models::GameType;
use mhy_core::scanner::parse_game_qrcode;

pub fn scan_screen_once() -> Option<(GameType, String)> {
    let monitors = xcap::Monitor::all().ok()?;
    let monitor = monitors.first()?;
    let image = monitor.capture_image().ok()?;
    decode_qr(&image::DynamicImage::ImageRgba8(image))
}

pub fn decode_qr(image: &image::DynamicImage) -> Option<(GameType, String)> {
    let decoder = bardecoder::default_decoder();
    for result in decoder.decode(image) {
        if let Ok(text) = result {
            if let Some(hit) = parse_game_qrcode(&text) {
                return Some(hit);
            }
        }
    }
    None
}

pub fn decode_bgr_frame(data: &[u8], width: u32, height: u32) -> Option<(GameType, String)> {
    let img = image::ImageBuffer::<image::Rgb<u8>, _>::from_raw(width, height, data.to_vec())?;
    // bardecoder 按灰度解码，BGR/RGB 通道顺序不影响二维码识别
    decode_qr(&image::DynamicImage::ImageRgb8(img))
}
