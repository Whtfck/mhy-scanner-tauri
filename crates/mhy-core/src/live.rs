//! 直播间流地址解析，移植自 LiveStreamLink.cpp。
//! 差异：不硬编码抖音 Cookie（原版整段浏览器 Cookie 已移除），
//! 抖音接口无 Cookie 时可能被风控，需实测或允许用户自备 Cookie。

use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LiveStatus {
    Normal,
    Absent,
    NotLive,
    Error,
}

pub async fn bilibili_stream_url(client: &Client, room_id: &str) -> Result<(LiveStatus, String)> {
    let j: Value = client
        .get(format!(
            "https://api.live.bilibili.com/room/v1/Room/room_init?id={room_id}"
        ))
        .send()
        .await?
        .json()
        .await?;
    match j["code"].as_i64() {
        Some(60004) => return Ok((LiveStatus::Absent, String::new())),
        Some(0) => {}
        _ => return Ok((LiveStatus::Error, String::new())),
    }
    if j["data"]["live_status"].as_i64() != Some(1) {
        return Ok((LiveStatus::NotLive, String::new()));
    }
    let real_id = j["data"]["room_id"].as_i64().unwrap_or_default();
    let play: Value = client
        .get("https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo")
        .query(&[
            ("codec", "0"),
            ("format", "0,2"),
            ("only_audio", "0"),
            ("only_video", "0"),
            ("protocol", "0,1"),
            ("qn", "10000"),
            ("room_id", &real_id.to_string()),
        ])
        .send()
        .await?
        .json()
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
    Ok((LiveStatus::Normal, url))
}

pub async fn douyin_stream_url(client: &Client, room_id: &str) -> Result<(LiveStatus, String)> {
    let url = format!(
        "https://live.douyin.com/webcast/room/web/enter/?aid=6383&app_name=douyin_web&live_id=1&device_platform=web&browser_language=zh-CN&browser_platform=Win32&browser_name=Edge&browser_version=139.0.0.0&is_need_double_stream=false&web_rid={room_id}"
    );
    let j: Value = client
        .get(url)
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/92.0.4515.159 Safari/537.36")
        .header("referer", "https://live.douyin.com/")
        .send()
        .await?
        .json()
        .await?;
    if j["status_code"].as_i64() != Some(0) {
        return Ok((LiveStatus::Absent, String::new()));
    }
    let data = &j["data"]["data"][0];
    match data["status"].as_i64() {
        Some(2) => {}
        Some(4) => return Ok((LiveStatus::NotLive, String::new())),
        _ => return Ok((LiveStatus::Error, String::new())),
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
    Ok((LiveStatus::Normal, flv))
}

// TODO: 拉流解码。方案：FFmpeg sidecar 输出 rawvideo bgr24 管道，
// Rust 侧按帧切分后交给 scanner 解码；或 ffmpeg-next 绑定（需 FFmpeg 开发库）。
