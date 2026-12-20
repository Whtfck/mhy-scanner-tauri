use crate::models::GameType;

/// 解析游戏登录二维码文本：长度 >= 85，第 79 位起 3 字符判断游戏，最后 24 位为 ticket。
/// 与原版 QRCodeForScreen/QRCodeForStream 的判断逻辑一致。
pub fn parse_game_qrcode(text: &str) -> Option<(GameType, String)> {
    // 鸣潮：G152#KURO_<uuid>，整串作为 qrCode 传给库街区接口
    if text.contains("KURO") {
        return Some((GameType::WutheringWaves, text.trim().to_string()));
    }
    if text.len() < 85 {
        return None;
    }
    let marker = text.get(79..82)?;
    let game = match marker {
        "8F3" => GameType::Honkai3,
        "9E&" => GameType::Genshin,
        "8F%" => GameType::HonkaiStarRail,
        "%BA" => GameType::ZenlessZoneZero,
        _ => return None,
    };
    let ticket = text[text.len() - 24..].to_string();
    Some((game, ticket))
}


/// 用 ZXing 的 Rust 移植 rxing 解码灰度帧（原版用 ZXing-C++）。
/// bardecoder 对大图/小二维码识别率太差，已弃用。
pub fn decode_luma(luma: &[u8], width: u32, height: u32) -> Option<(GameType, String)> {
    use rxing::common::HybridBinarizer;
    use rxing::{BarcodeFormat, BinaryBitmap, DecodeHints, Luma8Source, MultiFormatReader, Reader};
    use std::collections::HashSet;

    // 快速通道：不带 TryHarder 先扫全图，命中即返回（多数情况）
    // 慢速通道：TryHarder + 中心裁剪，兜底小/糊二维码
    for (try_harder, data, w, h) in [
        (false, luma.to_vec(), width, height),
        (true, crop_center(luma, width, height).0, width * 3 / 4, height * 3 / 4),
        (true, luma.to_vec(), width, height),
    ] {
        let mut hints = DecodeHints::default();
        hints.TryHarder = Some(try_harder);
        hints.PossibleFormats = Some(HashSet::from([BarcodeFormat::QR_CODE]));
        let Ok(source) = Luma8Source::new(data, w, h) else { continue };
        let mut bitmap = BinaryBitmap::new(HybridBinarizer::new(source));
        let mut reader = MultiFormatReader::default();
        if let Ok(result) = reader.decode_with_hints(&mut bitmap, &hints) {
            if let Some(hit) = parse_game_qrcode(result.getText()) {
                return Some(hit);
            }
        }
    }
    None
}

fn crop_center(luma: &[u8], width: u32, height: u32) -> (Vec<u8>, u32, u32) {
    let cw = width * 3 / 4;
    let ch = height * 3 / 4;
    let x0 = (width - cw) / 2;
    let y0 = (height - ch) / 2;
    let mut out = Vec::with_capacity((cw * ch) as usize);
    for y in y0..y0 + ch {
        let start = (y * width + x0) as usize;
        out.extend_from_slice(&luma[start..start + cw as usize]);
    }
    (out, cw, ch)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_zzz_sample() {
        let text = "https://user.mihoyo.com/qr_code_in_game.html?app_id=12&app_name=%E7%BB%9D%E5%8C%BA%E9%9B%B6&bbs=true&biz_key=nap_cn&expire=1725289083&ticket=66cf3afb2a1c7a308832bd56";
        let (game, ticket) = parse_game_qrcode(text).unwrap();
        assert_eq!(game, GameType::ZenlessZoneZero);
        assert_eq!(ticket, "66cf3afb2a1c7a308832bd56");
    }

    #[test]
    fn parse_bh3_sample() {
        let text = "https://user.mihoyo.com/qr_code_in_game.html?app_id=1&app_name=%E5%B4%A9%E5%9D%8F3&bbs=true&biz_key=bh3_cn&expire=1683143216&ticket=644c22b06fd4de50d3fd5e36";
        let (game, ticket) = parse_game_qrcode(text).unwrap();
        assert_eq!(game, GameType::Honkai3);
        assert_eq!(ticket, "644c22b06fd4de50d3fd5e36");
    }

    #[test]
    fn decode_generated_qr() {
        // 用 rxing 编码一个游戏二维码，再解码验证整条链路
        use rxing::{BarcodeFormat, EncodeHints, MultiFormatWriter, Writer};
        let text = "https://user.mihoyo.com/qr_code_in_game.html?app_id=12&app_name=%E7%BB%9D%E5%8C%BA%E9%9B%B6&bbs=true&biz_key=nap_cn&expire=1725289083&ticket=66cf3afb2a1c7a308832bd56";
        let writer = MultiFormatWriter::default();
        let matrix = writer
            .encode_with_hints(text, &BarcodeFormat::QR_CODE, 400, 400, &EncodeHints::default())
            .unwrap();
        // 放到 1280x720 灰度画布中央，模拟屏幕截图
        let (w, h) = (1280u32, 720u32);
        let mut luma = vec![255u8; (w * h) as usize];
        for y in 0..400 {
            for x in 0..400 {
                if matrix.get(x, y) {
                    luma[((y + 160) * w + x + 440) as usize] = 0;
                }
            }
        }
        let (game, ticket) = decode_luma(&luma, w, h).expect("should decode");
        assert_eq!(game, GameType::ZenlessZoneZero);
        assert_eq!(ticket, "66cf3afb2a1c7a308832bd56");
    }

    #[test]
    fn parse_kuro_sample() {
        let text = "G152#KURO_6e6b23ca-397f-49ae-b943-647e4feefc81";
        let (game, ticket) = parse_game_qrcode(text).unwrap();
        assert_eq!(game, GameType::WutheringWaves);
        assert_eq!(ticket, text);
    }

    #[test]
    fn reject_short() {
        assert!(parse_game_qrcode("https://example.com").is_none());
    }
}
