use std::path::PathBuf;

use anyhow::Result;

use crate::models::AppConfig;

/// 配置路径：与原版一致的 ./Config/userinfo.json（便于迁移），
/// 但重写版建议改到系统 app config 目录并加密令牌。
/// TODO: 令牌用 Windows DPAPI（CryptProtectData）加密后再落盘。
pub fn config_path() -> PathBuf {
    PathBuf::from("./Config/userinfo.json")
}

pub fn load() -> AppConfig {
    std::fs::read_to_string(config_path())
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

pub fn save(config: &AppConfig) -> Result<()> {
    let path = config_path();
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(path, serde_json::to_string_pretty(config)?)?;
    Ok(())
}
