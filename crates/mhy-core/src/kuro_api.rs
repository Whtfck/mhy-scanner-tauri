//! 库街区（鸣潮）API：移植自 DSVVA/KuRo_Scanner 的 KuRoApi。
//! 安全改进：devCode 每台机器随机生成并持久化，不共用原版硬编码值。

use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::Value;

fn dev_code() -> String {
    // 持久化到配置目录旁的 devcode.txt，保证同一机器稳定
    let path = crate::config::config_path()
        .parent()
        .map(|d| d.join("devcode.txt"))
        .unwrap_or_else(|| std::path::PathBuf::from("devcode.txt"));
    if let Ok(s) = std::fs::read_to_string(&path) {
        let s = s.trim().to_string();
        if !s.is_empty() {
            return s;
        }
    }
    let code = uuid_like();
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let _ = std::fs::write(&path, &code);
    code
}

fn uuid_like() -> String {
    use rand::Rng;
    let mut rng = rand::thread_rng();
    let hex = |n: usize, rng: &mut rand::rngs::ThreadRng| -> String {
        (0..n).map(|_| format!("{:x}", rng.gen_range(0..16))).collect()
    };
    format!(
        "{}-{}-4{}-{}-{}",
        hex(8, &mut rng),
        hex(4, &mut rng),
        hex(3, &mut rng),
        hex(4, &mut rng),
        hex(12, &mut rng)
    )
}

async fn post_form(
    client: &Client,
    url: &str,
    token: Option<&str>,
    form: &[(&str, &str)],
) -> Result<Value> {
    let mut req = client
        .post(url)
        .header("devCode", dev_code())
        .header("source", "android")
        .header("version", "2.5.0")
        .header("versionCode", "2500")
        .form(form);
    if let Some(t) = token {
        req = req.header("token", t);
    }
    let resp = req.send().await?;
    let status = resp.status();
    let text = resp.text().await?;
    crate::log::log(&format!(
        "kuro {url} HTTP {status} body={}",
        text.chars().take(200).collect::<String>()
    ));
    serde_json::from_str(&text).map_err(|_| anyhow!("库街区接口返回非 JSON（HTTP {status}）"))
}

pub async fn get_sms_code(client: &Client, phone: &str, geetest_json: &str) -> Result<Value> {
    post_form(
        client,
        "https://api.kurobbs.com/user/getSmsCode",
        None,
        &[("mobile", phone), ("geeTestData", geetest_json)],
    )
    .await
}

pub async fn login_by_sms(client: &Client, phone: &str, code: &str) -> Result<(String, String)> {
    let j = post_form(
        client,
        "https://api.kurobbs.com/user/sdkLogin",
        None,
        &[("mobile", phone), ("code", code)],
    )
    .await?;
    if j["code"].as_i64() != Some(200) {
        return Err(anyhow!("鸣潮登录失败: {}", j["msg"].as_str().unwrap_or("")));
    }
    let uid = j["data"]["userId"]
        .as_str()
        .map(|s| s.to_string())
        .or_else(|| j["data"]["userId"].as_i64().map(|n| n.to_string()))
        .ok_or_else(|| anyhow!("登录响应缺少 userId"))?;
    let token = j["data"]["token"]
        .as_str()
        .ok_or_else(|| anyhow!("登录响应缺少 token"))?
        .to_string();
    Ok((uid, token))
}

pub async fn user_name(client: &Client, uid: &str, token: &str) -> Result<String> {
    let j = post_form(
        client,
        "https://api.kurobbs.com/user/mineV2",
        Some(token),
        &[("otherUserId", uid)],
    )
    .await?;
    Ok(j["data"]["mine"]["userName"]
        .as_str()
        .unwrap_or("")
        .to_string())
}

/// 扫码第一步：roleInfos 校验二维码
pub async fn scan_qr(client: &Client, qr: &str, token: &str) -> Result<(i64, String)> {
    let j = post_form(
        client,
        "https://api.kurobbs.com/user/auth/roleInfos",
        Some(token),
        &[("qrCode", qr)],
    )
    .await?;
    Ok((
        j["code"].as_i64().unwrap_or(-1),
        j["msg"].as_str().unwrap_or("").to_string(),
    ))
}

/// 扫码第二步：scanLogin 确认。返回 code：200 成功，2240 需要短信验证码
pub async fn confirm_qr(
    client: &Client,
    qr: &str,
    token: &str,
    auto_login: bool,
    sms_code: &str,
) -> Result<(i64, String)> {
    let j = post_form(
        client,
        "https://api.kurobbs.com/user/auth/scanLogin",
        Some(token),
        &[
            ("autoLogin", if auto_login { "true" } else { "false" }),
            ("qrCode", qr),
            ("id", ""),
            ("verifyCode", sms_code),
        ],
    )
    .await?;
    Ok((
        j["code"].as_i64().unwrap_or(-1),
        j["msg"].as_str().unwrap_or("").to_string(),
    ))
}

pub async fn send_scan_sms(client: &Client, token: &str) -> Result<()> {
    post_form(
        client,
        "https://api.kurobbs.com/user/sms/scanSms",
        Some(token),
        &[("geeTestData", "")],
    )
    .await?;
    Ok(())
}
