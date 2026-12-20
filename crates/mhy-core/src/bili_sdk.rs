//! Bilibili 游戏 SDK（崩坏3 B服）登录，移植自原版 BSGameSDK.hpp。
//! 安全改进：设备标识（buvid/android_id/MAC/IMEI/udid）随机生成，
//! 不再所有用户共用原版硬编码的模拟器指纹。

use anyhow::{anyhow, Result};
use rand::Rng;
use reqwest::Client;
use serde_json::{json, Map, Value};

use crate::crypto::{md5_hex, rsa_encrypt_base64};
use crate::models::{GeetestData, ServerType};

const BASE: &str = "https://line1-sdk-center-login-sh.biligame.net";
const SIGN_KEY: &str = "dbf8f1b4496f430b8a3c0f436a35b931";

#[derive(Debug, Clone)]
pub struct DeviceProfile {
    pub buvid: String,
    pub android_id: String,
    pub mac: String,
    pub imei: String,
    pub udid: String,
}

impl DeviceProfile {
    pub fn random() -> Self {
        let mut rng = rand::thread_rng();
        let hex = |rng: &mut rand::rngs::ThreadRng, n: usize| -> String {
            (0..n)
                .map(|_| format!("{:X}", rng.gen_range(0..16)))
                .collect()
        };
        Self {
            buvid: format!("XZ{}", hex(&mut rng, 32)),
            android_id: hex(&mut rng, 16).to_lowercase(),
            mac: (0..6)
                .map(|i| {
                    let b: u8 = if i == 0 {
                        rng.gen::<u8>() & 0xFE | 0x02 // 本地管理单播地址
                    } else {
                        rng.gen()
                    };
                    format!("{b:02X}")
                })
                .collect::<Vec<_>>()
                .join(":"),
            imei: (0..15).map(|_| rng.gen_range(0..10).to_string()).collect(),
            udid: format!("XX{}", hex(&mut rng, 32)),
        }
    }

    fn base_params(&self) -> Map<String, Value> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis()
            .to_string();
        let mut m = Map::new();
        let fields: Vec<(&str, Value)> = vec![
            ("operators", json!("5")),
            ("merchant_id", json!("590")),
            ("isRoot", json!("0")),
            ("domain_switch_count", json!("0")),
            ("sdk_type", json!("1")),
            ("sdk_log_type", json!("1")),
            ("timestamp", json!(now)),
            ("client_timestamp", json!(now)),
            ("support_abis", json!("x86,armeabi-v7a,armeabi")),
            ("access_key", json!("")),
            ("sdk_ver", json!("3.4.2")),
            ("oaid", json!("")),
            ("dp", json!("1280*720")),
            ("original_domain", json!("")),
            ("imei", json!(self.imei)),
            ("version", json!("1")),
            ("udid", json!(self.udid)),
            ("apk_sign", json!("4502a02a00395dec05a4134ad593224d")),
            ("platform_type", json!("3")),
            ("old_buvid", json!(self.buvid)),
            ("cur_buvid", json!(self.buvid)),
            ("android_id", json!(self.android_id)),
            ("fingerprint", json!("")),
            ("mac", json!(self.mac)),
            ("server_id", json!("378")),
            ("domain", json!("line1-sdk-center-login-sh.biligame.net")),
            ("app_id", json!("180")),
            ("version_code", json!("510")),
            ("net", json!("4")),
            ("pf_ver", json!("12")),
            ("c", json!("1")),
            ("brand", json!("Android")),
            ("channel_id", json!("1")),
            ("uid", json!("")),
            ("game_id", json!("180")),
            ("ver", json!("6.1.0")),
            ("model", json!("MuMu")),
        ];
        for (k, v) in fields {
            m.insert(k.to_string(), v);
        }
        m
    }
}

/// 原版 SetSign：body 为 k=v&...&sign=MD5(全部值拼接 + key)
/// serde_json::Map 默认按 key 排序，与 nlohmann::json 一致。
fn sign_body(params: &Map<String, Value>) -> String {
    let mut body = String::new();
    let mut sign_src = String::new();
    for (k, v) in params {
        let value = v.as_str().map(|s| s.to_string()).unwrap_or_else(|| v.to_string());
        if k == "pwd" {
            body.push_str(&format!("{k}={}&", url_encode(&value)));
        } else {
            body.push_str(&format!("{k}={value}&"));
        }
        sign_src.push_str(&value);
    }
    sign_src.push_str(SIGN_KEY);
    format!("{body}sign={}", md5_hex(&sign_src))
}

fn url_encode(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                (b as char).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect()
}

pub struct BiliSdk {
    client: Client,
    device: DeviceProfile,
}

#[derive(Debug, Clone)]
pub struct BiliLoginResult {
    pub code: i64,
    pub message: String,
    pub uid: String,
    pub access_key: String,
    pub uname: String,
}

impl BiliSdk {
    pub fn new() -> Self {
        Self {
            client: Client::new(),
            device: DeviceProfile::random(),
        }
    }

    async fn post(&self, path: &str, params: &Map<String, Value>) -> Result<Value> {
        let j: Value = self
            .client
            .post(format!("{BASE}{path}"))
            .header("User-Agent", "Mozilla/5.0 BSGameSDK")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body(sign_body(params))
            .send()
            .await?
            .json()
            .await?;
        Ok(j)
    }

    async fn encrypted_pwd(&self, pwd: &str) -> Result<String> {
        let j = self.post("/api/client/rsa", &self.device.base_params()).await?;
        let public_key = j["rsa_key"].as_str().ok_or_else(|| anyhow!("no rsa_key"))?;
        let hash = j["hash"].as_str().unwrap_or_default();
        rsa_encrypt_base64(&format!("{hash}{pwd}"), public_key)
    }

    pub async fn login(
        &self,
        account: &str,
        pwd: &str,
        geetest: Option<(&str, &str, &str)>, // (gt_user_id, challenge, validate)
    ) -> Result<BiliLoginResult> {
        let mut params = self.device.base_params();
        let (gt_user, challenge, validate) = geetest.unwrap_or(("", "", ""));
        params.insert("gt_user_id".into(), json!(gt_user));
        params.insert("challenge".into(), json!(challenge));
        params.insert("validate".into(), json!(validate));
        params.insert(
            "seccode".into(),
            json!(if validate.is_empty() {
                String::new()
            } else {
                format!("{validate}|jordan")
            }),
        );
        params.insert("captcha_type".into(), json!("1"));
        params.insert("user_id".into(), json!(account));
        params.insert("pwd".into(), json!(self.encrypted_pwd(pwd).await?));

        let j = self.post("/api/client/login", &params).await?;
        let code = j["code"].as_i64().unwrap_or(-1);
        if code != 0 {
            return Ok(BiliLoginResult {
                code,
                message: j["message"].as_str().unwrap_or("意外登录错误").into(),
                uid: String::new(),
                access_key: String::new(),
                uname: String::new(),
            });
        }
        let uid = j["uid"].as_i64().unwrap_or_default().to_string();
        let access_key = j["access_key"].as_str().unwrap_or_default().to_string();
        let uname = self
            .user_info(&uid, &access_key)
            .await
            .map(|(_, name)| name)
            .unwrap_or_default();
        Ok(BiliLoginResult {
            code,
            message: String::new(),
            uid,
            access_key,
            uname,
        })
    }

    /// 返回 (code, uname)
    pub async fn user_info(&self, uid: &str, access_key: &str) -> Result<(i64, String)> {
        let mut params = self.device.base_params();
        params.insert("uid".into(), json!(uid));
        params.insert("access_key".into(), json!(access_key));
        params.insert("channel_id".into(), json!(1));
        let j = self.post("/api/client/user.info", &params).await?;
        Ok((
            j["code"].as_i64().unwrap_or(-1),
            j["uname"].as_str().unwrap_or_default().into(),
        ))
    }

    pub async fn start_captcha(&self) -> Result<GeetestData> {
        let j = self
            .post("/api/client/start_captcha", &self.device.base_params())
            .await?;
        Ok(GeetestData {
            action_type: String::new(),
            session_id: j["gt_user_id"].as_str().unwrap_or_default().into(),
            mmt_type: 0,
            gt: j["gt"].as_str().unwrap_or_default().into(),
            challenge: j["challenge"].as_str().unwrap_or_default().into(),
            server_type: ServerType::Bh3Bilibili,
        })
    }
}

impl Default for BiliSdk {
    fn default() -> Self {
        Self::new()
    }
}
