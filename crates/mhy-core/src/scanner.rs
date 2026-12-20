use crate::models::GameType;

/// 解析游戏登录二维码文本：长度 >= 85，第 79 位起 3 字符判断游戏，最后 24 位为 ticket。
/// 与原版 QRCodeForScreen/QRCodeForStream 的判断逻辑一致。
pub fn parse_game_qrcode(text: &str) -> Option<(GameType, String)> {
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
    fn reject_short() {
        assert!(parse_game_qrcode("https://example.com").is_none());
    }
}
