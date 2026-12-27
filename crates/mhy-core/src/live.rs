//! 直播间流地址解析，移植自 LiveStreamLink.cpp。
//! 差异：不硬编码抖音 Cookie（原版整段浏览器 Cookie 已移除），
//! 抖音接口无 Cookie 时可能被风控，需实测或允许用户自备 Cookie。

use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::Value;

/// 从用户输入中提取直播间 ID：支持纯数字、完整链接、带参数链接
pub fn parse_room_id(input: &str) -> String {
    let s = input.trim();
    if s.chars().all(|c| c.is_ascii_digit()) && !s.is_empty() {
        return s.to_string();
    }
    // live.douyin.com/123456 或 live.bilibili.com/123456?...
    for host in [
        "live.douyin.com/",
        "douyin.com/follow/live/",
        "douyin.com/root/live/",
        "douyin.com/live/",
        "live.bilibili.com/",
        "live_web_rid=",
        "web_rid=",
    ] {
        if let Some(rest) = s.split(host).nth(1) {
            let id: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
            if !id.is_empty() {
                return id;
            }
        }
    }
    // 通用：任意路径下的 /live/<数字>（如 root/live、follow/live 的新变体）
    if s.contains("douyin.com") {
        if let Some(rest) = s.split("/live/").nth(1) {
            let id: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
            if !id.is_empty() {
                return id;
            }
        }
    }
    // 兜底：取最长的一段数字
    s.split(|c: char| !c.is_ascii_digit())
        .max_by_key(|part| part.len())
        .unwrap_or_default()
        .to_string()
}

async fn get_json(req: reqwest::RequestBuilder, what: &str) -> Result<Value> {
    let resp = req.send().await?;
    let status = resp.status();
    let text = resp.text().await?;
    if serde_json::from_str::<Value>(&text).is_err() {
        crate::log::log(&format!(
            "{what} 非 JSON HTTP {status} len={} body={}",
            text.len(),
            text.chars().take(300).collect::<String>()
        ));
    }
    serde_json::from_str(&text).map_err(|_| {
        anyhow!(
            "{what} 返回非 JSON（HTTP {status}）：{}",
            text.chars().take(200).collect::<String>()
        )
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LiveStatus {
    Normal,
    Absent,
    NotLive,
    Error,
}

pub async fn bilibili_stream_url(client: &Client, room_id: &str) -> Result<(LiveStatus, Vec<String>)> {
    let room_id = parse_room_id(room_id);
    let j: Value = get_json(
        client
            .get(format!(
                "https://api.live.bilibili.com/room/v1/Room/room_init?id={room_id}"
            ))
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0 Safari/537.36"),
        "B站直播间接口",
    )
    .await?;
    match j["code"].as_i64() {
        Some(60004) => return Ok((LiveStatus::Absent, Vec::new())),
        Some(0) => {}
        _ => return Ok((LiveStatus::Error, Vec::new())),
    }
    if j["data"]["live_status"].as_i64() != Some(1) {
        return Ok((LiveStatus::NotLive, Vec::new()));
    }
    let real_id = j["data"]["room_id"].as_i64().unwrap_or_default();
    let play: Value = get_json(
        client
            .get("https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo")
        .query(&[
            ("codec", "0"),
            ("format", "0,2"),
            ("only_audio", "0"),
            ("only_video", "0"),
            ("protocol", "0,1"),
            ("qn", "10000"),
            ("room_id", &real_id.to_string()),
        ]),
        "B站播放地址接口",
    )
    .await?;
    let codec = &play["data"]["playurl_info"]["playurl"]["stream"][0]["format"][0]["codec"][0];
    let url = format!(
        "{}{}{}",
        codec["url_info"][0]["host"].as_str().unwrap_or_default(),
        codec["base_url"].as_str().unwrap_or_default(),
        codec["url_info"][0]["extra"].as_str().unwrap_or_default()
    );
    if url.is_empty() {
        return Err(anyhow!("empty bilibili stream url"));
    }
    Ok((LiveStatus::Normal, vec![url]))
}

pub async fn douyin_stream_url(
    client: &Client,
    room_id: &str,
    cookie: &str,
) -> Result<(LiveStatus, Vec<String>)> {
    let room_id = parse_room_id(room_id);
    let url = format!(
        "https://live.douyin.com/webcast/room/web/enter/?aid=6383&app_name=douyin_web&live_id=1&device_platform=web&browser_language=zh-CN&browser_platform=Win32&browser_name=Edge&browser_version=139.0.0.0&is_need_double_stream=false&web_rid={room_id}"
    );
    let mut req = client
        .get(url)
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        .header("referer", format!("https://live.douyin.com/{room_id}"))
        .header("Accept", "application/json, text/plain, */*");
    if !cookie.trim().is_empty() {
        req = req.header("Cookie", cookie.trim());
    }
    // 直播页解析优先：enter 接口对无签名请求返回空响应，页面解析更稳定
    match douyin_stream_url_from_page(client, &room_id, cookie).await {
        Ok(found) => return Ok(found),
        Err(e) => crate::log::log(&format!("抖音直播页解析失败，改走 enter 接口: {e}")),
    }
    let j: Value = get_json(req, "抖音直播间接口").await?;
    if j["status_code"].as_i64() != Some(0) {
        return Err(anyhow!(
            "抖音接口 status_code={}，可能被风控，请在安全设置里填抖音 Cookie 后重试",
            j["status_code"]
        ));
    }
    let data = &j["data"]["data"][0];
    match data["status"].as_i64() {
        Some(2) => {}
        Some(4) => return Ok((LiveStatus::NotLive, Vec::new())),
        _ => return Ok((LiveStatus::Error, Vec::new())),
    }
    let stream_url = &data["stream_url"];
    let stream_data_str = if let Some(pull) = stream_url["pull_datas"].as_object() {
        pull.values().next().and_then(|v| v["stream_data"].as_str())
    } else {
        stream_url["live_core_sdk_data"]["pull_data"]["stream_data"].as_str()
    }
    .ok_or_else(|| anyhow!("no douyin stream_data"))?;
    let stream_data: Value = serde_json::from_str(stream_data_str)?;
    let flv = stream_data["data"]["origin"]["main"]["flv"]
        .as_str()
        .unwrap_or_default()
        .to_string();
    Ok((LiveStatus::Normal, vec![flv]))
}

// TODO: 拉流解码。方案：FFmpeg sidecar 输出 rawvideo bgr24 管道，
// Rust 侧按帧切分后交给 scanner 解码；或 ffmpeg-next 绑定（需 FFmpeg 开发库）。

/// 兜底：直接抓直播间页面 HTML，提取 FLV 拉流地址。
/// enter 接口被风控返回空响应时走这条路，通常不需要 Cookie。
async fn douyin_stream_url_from_page(
    client: &Client,
    room_id: &str,
    cookie: &str,
) -> Result<(LiveStatus, Vec<String>)> {
    let mut req = client
        .get(format!("https://live.douyin.com/{room_id}"))
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        .header("Accept", "text/html,application/xhtml+xml");
    if !cookie.trim().is_empty() {
        req = req.header("Cookie", cookie.trim());
    }
    let resp = req.send().await?;
    let status = resp.status();
    let html = resp.text().await?;
    crate::log::log(&format!(
        "抖音直播页 room={room_id} HTTP {status} len={}",
        html.len()
    ));
    let normalized = html
        .replace("\\u0026", "&")
        .replace("&amp;", "&")
        .replace("\\/", "/");
    let mut urls: Vec<String> = Vec::new();
    for (scheme, part) in normalized
        .split("https://")
        .skip(1)
        .map(|part| ("https://", part))
        .chain(normalized.split("http://").skip(1).map(|part| ("http://", part)))
    {
        if let Some(end) = part.find(|c: char| c == '"' || c == '\\' || c.is_whitespace()) {
            let candidate = format!("{scheme}{}", &part[..end]);
            if candidate.contains(".flv") && !urls.contains(&candidate) {
                urls.push(candidate);
            }
        }
    }
    crate::log::log(&format!("抖音直播页提取到 {} 个 FLV 地址", urls.len()));
    if urls.is_empty() {
        return Err(anyhow!(
            "抖音直播页未找到拉流地址（可能未开播或被风控），日志见 exe 目录 mhy-scanner.log"
        ));
    }
    // origin/hd 优先，其余作为备用逐个尝试
    urls.sort_by_key(|u| {
        if u.contains("origin") { 0 } else if u.contains("_hd") { 1 } else { 2 }
    });
    Ok((LiveStatus::Normal, urls))
}

#[cfg(test)]
mod tests {
    use super::parse_room_id;

    #[test]
    fn follow_live_room_id_wins_over_anchor_id() {
        assert_eq!(
            parse_room_id(
                "https://www.douyin.com/follow/live/648778605394?anchor_id=7663559157177992241"
            ),
            "648778605394"
        );
    }

    #[test]
    fn root_live_room_id_wins_over_anchor_id() {
        assert_eq!(
            parse_room_id(
                "https://www.douyin.com/root/live/648778605394?anchor_id=7663559157177992241&is_game_live=0&r_id=f_648778605394"
            ),
            "648778605394"
        );
    }
}
