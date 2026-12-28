//! 米哈游接口移植自原版 MhyApi.hpp / ApiDefs.hpp。
//! 差异：不在启动时请求 api.v6qbb.cloud；B服 dispatch 仅在确认登录时按需获取。

use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::{json, Value};

use crate::crypto::{ds_sign, hmac_sha256_hex, rsa_encrypt_base64, MIHOYO_PUBLIC_KEY};
use crate::models::{GameType, GeetestData, ServerType};

#[derive(Clone)]
pub struct MhyApi {
    client: Client,
    device_id: String,
}

impl MhyApi {
    pub fn new() -> Self {
        Self {
            client: Client::new(),
            device_id: uuid::Uuid::new_v4().to_string(),
        }
    }

    /// 预热到占用/确认两个域名的连接（DNS+TCP+TLS），
    /// 识别瞬间占用请求直接复用现成连接，省掉冷连接握手。
    /// 结果不关心，失败静默（真请求时会再建）。
    pub async fn prewarm(&self) {
        for host in ["https://api-sdk.mihoyo.com/", "https://passport-api.mihoyo.com/"] {
            let started = std::time::Instant::now();
            let _ = self.client.get(host).send().await;
            crate::log::log(&format!(
                "连接预热 {host} 耗时={}ms",
                started.elapsed().as_millis()
            ));
        }
    }

    pub async fn check_stoken_valid(&self, stoken: &str, mid: &str, uid: &str) -> bool {
        let resp = self
            .client
            .get("https://api-takumi.mihoyo.com/auth/api/getActionTicketBySToken?action_type=game_role")
            .header("Cookie", format!("stuid={uid};stoken={stoken};mid={mid}"))
            .send()
            .await;
        match resp {
            Ok(r) if r.status().is_success() => r
                .json::<Value>()
                .await
                .map(|j| j["retcode"].as_i64() == Some(0))
                .unwrap_or(false),
            _ => false,
        }
    }

    /// 创建米游社扫码登录二维码，返回 (ticket, qrcode_url)
    pub async fn create_qr_login(&self) -> Result<(String, String)> {
        let j: Value = self
            .client
            .post("https://passport-api.mihoyo.com/account/ma-cn-passport/app/createQRLogin")
            .header("Content-Type", "application/json")
            .header("x-rpc-app_id", "dw9y09jqjpxc")
            .header("x-rpc-device_id", &self.device_id)
            .send()
            .await?
            .json()
            .await?;
        Ok((
            j["data"]["ticket"].as_str().unwrap_or_default().into(),
            j["data"]["url"].as_str().unwrap_or_default().into(),
        ))
    }

    /// 轮询扫码状态；Confirmed 时返回 (uid, mid, stoken)
    pub async fn query_qr_login(&self, ticket: &str) -> Result<Option<(String, String, String)>> {
        let j: Value = self
            .client
            .post("https://passport-api.mihoyo.com/account/ma-cn-passport/app/queryQRLoginStatus")
            .header("Content-Type", "application/json")
            .header("x-rpc-app_id", "dw9y09jqjpxc")
            .header("x-rpc-device_id", &self.device_id)
            .json(&json!({ "ticket": ticket }))
            .send()
            .await?
            .json()
            .await?;
        if j["data"]["status"].as_str() != Some("Confirmed") {
            return Ok(None);
        }
        Ok(Some((
            j["data"]["user_info"]["aid"].as_str().unwrap_or_default().into(),
            j["data"]["user_info"]["mid"].as_str().unwrap_or_default().into(),
            j["data"]["tokens"][0]["token"].as_str().unwrap_or_default().into(),
        )))
    }

    pub async fn nickname(&self, uid: &str) -> Result<String> {
        let j: Value = self
            .client
            .get(format!("https://bbs-api.miyoushe.com/user/api/getUserFullInfo?uid={uid}"))
            .send()
            .await?
            .json()
            .await?;
        Ok(j["data"]["user_info"]["nickname"]
            .as_str()
            .unwrap_or_default()
            .into())
    }

    /// 官服：Panda scan，返回 passport_qr_url
    pub async fn panda_scan(&self, game: GameType, ticket: &str) -> Result<String> {
        let url = game.scan_url().ok_or_else(|| anyhow!("no scan url"))?;
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)?
            .as_secs();
        let j: Value = self
            .client
            .post(url)
            .header("x-rpc-app_id", "bll8iq97cem8")
            .header("x-rpc-device_id", &self.device_id)
            .json(&json!({
                "passport_app_id": "bll8iq97cem8",
                "ticket": ticket,
                "app_id": game as i64,
                "device": self.device_id,
                "ts": ts,
            }))
            .send()
            .await?
            .json()
            .await?;
        if j["retcode"].as_i64() != Some(0) {
            return Err(anyhow!("二维码占用失败 retcode={} message={}", j["retcode"], j["message"].as_str().unwrap_or("")));
        }
        Ok(j["data"]["passport_qr_url"].as_str().unwrap_or_default().into())
    }

    /// 官服：passport scan / confirm（confirm=true 为确认）
    pub async fn qr_login_step(
        &self,
        stoken: &str,
        mid: &str,
        passport_url: &str,
        confirm: bool,
    ) -> Result<()> {
        let tk = extract_param(passport_url, "tk=");
        let token_types = extract_param(passport_url, "token_types=");
        let url = if confirm {
            "https://passport-api.mihoyo.com/account/ma-cn-passport/app/confirmQRLogin"
        } else {
            "https://passport-api.mihoyo.com/account/ma-cn-passport/app/scanQRLogin"
        };
        let j: Value = self
            .client
            .post(url)
            .header("x-rpc-app_id", "bll8iq97cem8")
            .header("x-rpc-device_id", &self.device_id)
            .header("Cookie", format!("stoken={stoken};mid={mid}"))
            .json(&json!({ "ticket": tk, "token_types": [token_types] }))
            .send()
            .await?
            .json()
            .await?;
        if j["retcode"].as_i64() == Some(0) {
            Ok(())
        } else {
            Err(anyhow!(
                "{}失败 retcode={} message={}",
                if confirm { "确认登录" } else { "扫码登录" },
                j["retcode"],
                j["message"].as_str().unwrap_or("")
            ))
        }
    }

    /// 短信发码（原版 CreateLoginCaptcha）；返回 (retcode, 极验数据)
    pub async fn create_login_captcha(
        &self,
        mobile: &str,
        aigis: Option<&str>,
    ) -> Result<(i64, Option<GeetestData>)> {
        let body = json!({
            "area_code": rsa_encrypt_base64("+86", MIHOYO_PUBLIC_KEY)?,
            "mobile": rsa_encrypt_base64(mobile, MIHOYO_PUBLIC_KEY)?,
        })
        .to_string();
        let mut req = self
            .client
            .post("https://passport-api.mihoyo.com/account/ma-cn-passport/app/loginByMobileCaptcha")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) miHoYoBBS/2.76.1")
            .header("x-rpc-app_id", "bll8iq97cem8")
            .header("x-rpc-app_version", "2.76.1")
            .header("x-rpc-client_type", "2")
            .header("x-rpc-device_id", &self.device_id)
            .header("DS", ds_sign(&body, ""))
            .body(body);
        if let Some(a) = aigis {
            req = req.header("X-Rpc-Aigis", a);
        }
        let resp = req.send().await?;
        let aigis_header = resp
            .headers()
            .get("X-Rpc-Aigis")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.to_string());
        let j: Value = resp.json().await?;
        let retcode = j["retcode"].as_i64().unwrap_or(-1);
        if retcode == -3101 {
            if let Some(h) = aigis_header {
                let a: Value = serde_json::from_str(&h)?;
                let c: Value = serde_json::from_str(a["data"].as_str().unwrap_or("{}"))?;
                return Ok((
                    retcode,
                    Some(GeetestData {
                        action_type: String::new(),
                        session_id: a["session_id"].as_str().unwrap_or_default().into(),
                        mmt_type: a["mmt_type"].as_i64().unwrap_or(0),
                        gt: c["gt"].as_str().unwrap_or_default().into(),
                        challenge: c["challenge"].as_str().unwrap_or_default().into(),
                        server_type: ServerType::Official,
                    }),
                ));
            }
        }
        Ok((retcode, None))
    }

    // ---- 崩坏3 B服 ----

    pub async fn bh3_bili_scan_check(&self, ticket: &str) -> Result<bool> {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)?
            .as_secs();
        let j: Value = self
            .client
            .post("https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/scan")
            .json(&json!({"app_id":"1","device":"0000000000000000","ticket":ticket,"ts":ts}))
            .send()
            .await?
            .json()
            .await?;
        Ok(j["retcode"].as_i64() == Some(0))
    }

    /// B服确认登录。dispatch 由调用方传入（原版来自 api.v6qbb.cloud，
    /// 重写版应改为可配置/可关闭，见 README）。
    pub async fn bh3_bili_scan_confirm(
        &self,
        ticket: &str,
        uid: &str,
        access_key: &str,
        name: &str,
        dispatch: &str,
    ) -> Result<bool> {
        let (open_id, combo_token, combo_id) =
            self.bh3_external_login(uid, access_key).await?;
        let raw = json!({
            "heartbeat": false, "open_id": open_id, "device_id": "0000000000000000",
            "app_id": "1", "channel_id": "14", "combo_token": combo_token,
            "asterisk_name": name, "combo_id": combo_id, "account_type": "2"
        });
        let ext = json!({ "data": {
            "accountType": "2", "accountID": "", "c": open_id,
            "accountToken": combo_token, "dispatch": dispatch
        }});
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)?
            .as_secs();
        let j: Value = self
            .client
            .post("https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/confirm")
            .json(&json!({
                "device": "0000000000000000", "app_id": 1, "ts": ts, "ticket": ticket,
                "payload": { "proto": "Combo", "raw": raw.to_string(), "ext": ext.to_string() }
            }))
            .send()
            .await?
            .json()
            .await?;
        Ok(j["retcode"].as_i64() == Some(0))
    }

    async fn bh3_external_login(
        &self,
        uid: &str,
        access_key: &str,
    ) -> Result<(String, String, String)> {
        let mut body = json!({
            "device": "0000000000000000", "app_id": 1, "channel_id": 14,
            "data": format!(r#"{{"access_key":"{access_key}","uid":{uid}}}"#)
        });
        body["sign"] = json!(make_sign(&body));
        let j: Value = self
            .client
            .post("https://api-sdk.mihoyo.com/bh3_cn/combo/granter/login/v2/login")
            .json(&body)
            .send()
            .await?
            .json()
            .await?;
        if j["retcode"].as_i64() != Some(0) {
            return Err(anyhow!("bh3 external login failed: {j}"));
        }
        Ok((
            j["data"]["open_id"].as_str().unwrap_or_default().into(),
            j["data"]["combo_token"].as_str().unwrap_or_default().into(),
            j["data"]["combo_id"].as_str().unwrap_or_default().into(),
        ))
    }
}

fn extract_param(url: &str, key: &str) -> String {
    url.split(key)
        .nth(1)
        .map(|s| s.split(['&', '#']).next().unwrap_or_default().to_string())
        .unwrap_or_default()
}

/// 原版 makeSign：参数按 key 排序拼 k=v&... 后 HMAC-SHA256（硬编码 key）
fn make_sign(data: &Value) -> String {
    let mut pairs: Vec<(String, String)> = data
        .as_object()
        .map(|o| {
            o.iter()
                .filter(|(k, _)| *k != "sign")
                .map(|(k, v)| {
                    (
                        k.clone(),
                        v.as_str().map(|s| s.to_string()).unwrap_or_else(|| v.to_string()),
                    )
                })
                .collect()
        })
        .unwrap_or_default();
    pairs.sort();
    let param = pairs
        .iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join("&");
    hmac_sha256_hex(&param, "0ebc517adb1b62c6b408df153331f9aa")
}
