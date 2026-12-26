//! PC / Android 共用的账号备份格式。
//!
//! 文件是 JSON 信封，账号与设置放在 AES-256-GCM 密文中；
//! 密钥由用户口令经 PBKDF2-HMAC-SHA256 派生。Android 端用
//! javax.crypto 实现同一协议，因此两端可直接互导。
//! 同时兼容旧版/PC 的 Config/userinfo.json（明文令牌版本）。

use aes_gcm::{
    aead::{Aead, KeyInit},
    Aes256Gcm, Nonce,
};
use anyhow::{anyhow, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use hmac::{Hmac, Mac};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::Sha256;

use crate::models::{Account, AppConfig};

pub const BACKUP_MAGIC: &str = "MHY_SCANNER_ACCOUNT_BACKUP";
pub const BACKUP_VERSION: u32 = 1;
const ITERATIONS: u32 = 310_000;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackupPayload {
    pub version: u32,
    pub exported_at: i64,
    pub accounts: Vec<Account>,
    #[serde(default)]
    pub settings: BackupSettings,
    /// 导出端的默认账号（type + uid），导入后尽量恢复选中项
    #[serde(default)]
    pub selected_type: String,
    #[serde(default)]
    pub selected_uid: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackupSettings {
    pub auto_login: bool,
    pub auto_exit: bool,
    pub allow_v6qbb_dispatch: bool,
    pub bh3_dispatch: String,
    pub douyin_cookie: String,
    #[serde(default = "default_screen_scan_interval_ms")]
    pub screen_scan_interval_ms: u64,
    #[serde(default = "default_live_scan_fps")]
    pub live_scan_fps: u64,
}

fn default_screen_scan_interval_ms() -> u64 {
    200
}

fn default_live_scan_fps() -> u64 {
    5
}

impl Default for BackupSettings {
    fn default() -> Self {
        Self {
            auto_login: true,
            auto_exit: false,
            allow_v6qbb_dispatch: false,
            bh3_dispatch: String::new(),
            douyin_cookie: String::new(),
            screen_scan_interval_ms: default_screen_scan_interval_ms(),
            live_scan_fps: default_live_scan_fps(),
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct Envelope {
    magic: String,
    version: u32,
    created_at: i64,
    kdf: Kdf,
    cipher: Cipher,
    ciphertext: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct Kdf {
    name: String,
    iterations: u32,
    salt: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct Cipher {
    name: String,
    nonce: String,
}

fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn derive_key(password: &str, salt: &[u8], iterations: u32) -> [u8; 32] {
    // PBKDF2-HMAC-SHA256，输出 32 字节，只需要第一个 block。
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(password.as_bytes()).expect("hmac key");
    mac.update(salt);
    mac.update(&1u32.to_be_bytes());
    let mut u = mac.finalize().into_bytes();
    let mut out = u;
    for _ in 1..iterations {
        let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(password.as_bytes()).expect("hmac key");
        mac.update(&u);
        u = mac.finalize().into_bytes();
        for (a, b) in out.iter_mut().zip(u.iter()) {
            *a ^= *b;
        }
    }
    out.into()
}

pub fn payload_from_config(cfg: &AppConfig) -> BackupPayload {
    let selected = cfg
        .last_account
        .checked_sub(1)
        .and_then(|i| cfg.account.get(i));
    BackupPayload {
        version: BACKUP_VERSION,
        exported_at: now_secs(),
        accounts: cfg.account.clone(),
        settings: BackupSettings {
            auto_login: cfg.auto_login,
            auto_exit: cfg.auto_exit,
            allow_v6qbb_dispatch: cfg.allow_v6qbb_dispatch,
            bh3_dispatch: cfg.bh3_dispatch.clone(),
            douyin_cookie: cfg.douyin_cookie.clone(),
            screen_scan_interval_ms: cfg.screen_scan_interval_ms,
            live_scan_fps: cfg.live_scan_fps,
        },
        selected_type: selected.map(|a| a.account_type.clone()).unwrap_or_default(),
        selected_uid: selected.map(|a| a.uid.clone()).unwrap_or_default(),
    }
}

pub fn encrypt_backup(payload: &BackupPayload, password: &str) -> Result<String> {
    if password.chars().count() < 8 {
        return Err(anyhow!("导出密码至少需要 8 个字符"));
    }
    let mut salt = [0u8; 16];
    let mut nonce_bytes = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut salt);
    rand::thread_rng().fill_bytes(&mut nonce_bytes);
    let key = derive_key(password, &salt, ITERATIONS);
    let cipher = Aes256Gcm::new_from_slice(&key).expect("32-byte key");
    let plaintext = serde_json::to_vec(payload)?;
    let ciphertext = cipher
        .encrypt(Nonce::from_slice(&nonce_bytes), plaintext.as_ref())
        .map_err(|_| anyhow!("加密备份失败"))?;
    let envelope = Envelope {
        magic: BACKUP_MAGIC.into(),
        version: BACKUP_VERSION,
        created_at: now_secs(),
        kdf: Kdf {
            name: "PBKDF2-HMAC-SHA256".into(),
            iterations: ITERATIONS,
            salt: STANDARD.encode(salt),
        },
        cipher: Cipher {
            name: "AES-256-GCM".into(),
            nonce: STANDARD.encode(nonce_bytes),
        },
        ciphertext: STANDARD.encode(ciphertext),
    };
    Ok(serde_json::to_string_pretty(&envelope)?)
}

pub fn decrypt_backup(content: &str, password: &str) -> Result<BackupPayload> {
    let envelope: Envelope =
        serde_json::from_str(content).context("不是有效的账号备份文件")?;
    if envelope.magic != BACKUP_MAGIC || envelope.version != BACKUP_VERSION {
        return Err(anyhow!("不支持的备份格式或版本"));
    }
    if envelope.kdf.name != "PBKDF2-HMAC-SHA256" || envelope.cipher.name != "AES-256-GCM" {
        return Err(anyhow!("不支持的备份加密算法"));
    }
    if !(10_000..=2_000_000).contains(&envelope.kdf.iterations) {
        return Err(anyhow!("备份 KDF 参数异常"));
    }
    let salt = STANDARD.decode(envelope.kdf.salt).context("备份 salt 损坏")?;
    let nonce = STANDARD.decode(envelope.cipher.nonce).context("备份 nonce 损坏")?;
    if salt.len() != 16 || nonce.len() != 12 {
        return Err(anyhow!("备份加密参数损坏"));
    }
    let ciphertext = STANDARD
        .decode(envelope.ciphertext)
        .context("备份密文损坏")?;
    let key = derive_key(password, &salt, envelope.kdf.iterations);
    let cipher = Aes256Gcm::new_from_slice(&key).expect("32-byte key");
    let plaintext = cipher
        .decrypt(Nonce::from_slice(&nonce), ciphertext.as_ref())
        .map_err(|_| anyhow!("密码错误或备份文件已损坏"))?;
    let payload: BackupPayload =
        serde_json::from_slice(&plaintext).context("备份内容损坏")?;
    if payload.version != BACKUP_VERSION {
        return Err(anyhow!("不支持的备份内容版本"));
    }
    Ok(payload)
}

/// 解析加密备份或旧版 PC Config/userinfo.json。
/// 旧配置里的 dpapi: 令牌只能在原 Windows 用户下由 PC 端先解密；
/// Android 导入时会明确报错，引导用户改用加密备份导出。
pub fn parse_import(content: &str, password: &str) -> Result<BackupPayload> {
    parse_import_inner(content, password, false)
}

/// PC 本机导入时允许 dpapi: 令牌，调用方随后用当前 Windows 用户解密。
pub fn parse_import_allow_dpapi(content: &str, password: &str) -> Result<BackupPayload> {
    parse_import_inner(content, password, true)
}

fn parse_import_inner(
    content: &str,
    password: &str,
    allow_dpapi: bool,
) -> Result<BackupPayload> {
    let value: serde_json::Value =
        serde_json::from_str(content).context("导入文件不是有效 JSON")?;
    if value.get("magic").and_then(|v| v.as_str()) == Some(BACKUP_MAGIC) {
        return decrypt_backup(content, password);
    }
    let cfg: AppConfig = serde_json::from_value(value)
        .context("既不是加密备份，也不是 PC 版 userinfo.json 配置")?;
    if !allow_dpapi
        && cfg
            .account
            .iter()
            .any(|a| a.access_key.starts_with("dpapi:"))
    {
        return Err(anyhow!(
            "该 PC 配置中的令牌由 Windows DPAPI 加密，无法直接导入；请在 PC 端使用“导出账号”生成加密备份"
        ));
    }
    Ok(payload_from_config(&cfg))
}

/// 把导入账号合并/替换进现有配置，返回 (新增数, 更新数)。
pub fn apply_import(
    cfg: &mut AppConfig,
    payload: BackupPayload,
    replace: bool,
    import_settings: bool,
) -> (usize, usize) {
    if replace {
        cfg.account.clear();
    }
    let mut added = 0;
    let mut updated = 0;
    for account in payload.accounts {
        if let Some(existing) = cfg
            .account
            .iter_mut()
            .find(|a| a.account_type == account.account_type && a.uid == account.uid)
        {
            *existing = account;
            updated += 1;
        } else {
            cfg.account.push(account);
            added += 1;
        }
    }
    if import_settings {
        cfg.auto_login = payload.settings.auto_login;
        cfg.auto_exit = payload.settings.auto_exit;
        cfg.allow_v6qbb_dispatch = payload.settings.allow_v6qbb_dispatch;
        cfg.bh3_dispatch = payload.settings.bh3_dispatch;
        cfg.douyin_cookie = payload.settings.douyin_cookie;
        cfg.screen_scan_interval_ms = payload.settings.screen_scan_interval_ms.clamp(10, 5000);
        cfg.live_scan_fps = payload.settings.live_scan_fps.clamp(1, 30);
    }
    cfg.num = cfg.account.len();
    if let Some(index) = cfg.account.iter().position(|a| {
        a.account_type == payload.selected_type && a.uid == payload.selected_uid
    }) {
        cfg.last_account = index + 1;
    } else if cfg.last_account > cfg.account.len() {
        cfg.last_account = if cfg.account.is_empty() { 0 } else { 1 };
    }
    (added, updated)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_config() -> AppConfig {
        AppConfig {
            account: vec![Account {
                uid: "10001".into(),
                name: "测试账号".into(),
                account_type: "鸣潮官服".into(),
                note: "主号".into(),
                access_key: "secret-token".into(),
                mid: String::new(),
            }],
            last_account: 1,
            num: 1,
            ..Default::default()
        }
    }

    #[test]
    fn encrypted_backup_round_trip() {
        let payload = payload_from_config(&sample_config());
        let content = encrypt_backup(&payload, "correct horse battery").unwrap();
        assert!(!content.contains("secret-token"));
        let decoded = parse_import(&content, "correct horse battery").unwrap();
        assert_eq!(decoded.accounts[0].access_key, "secret-token");
        assert!(parse_import(&content, "wrong password").is_err());
    }

    #[test]
    fn legacy_pc_config_import() {
        let content = serde_json::to_string(&sample_config()).unwrap();
        let decoded = parse_import(&content, "").unwrap();
        assert_eq!(decoded.accounts.len(), 1);
    }

    #[test]
    fn merge_updates_same_type_and_uid() {
        let mut cfg = sample_config();
        let mut payload = payload_from_config(&sample_config());
        payload.accounts[0].access_key = "new-token".into();
        let (added, updated) = apply_import(&mut cfg, payload, false, false);
        assert_eq!((added, updated), (0, 1));
        assert_eq!(cfg.account[0].access_key, "new-token");
    }
}
