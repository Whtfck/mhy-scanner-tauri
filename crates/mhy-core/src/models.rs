use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ServerType {
    Official,
    Bh3Bilibili,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum GameType {
    Honkai3 = 1,
    Genshin = 4,
    HonkaiStarRail = 8,
    ZenlessZoneZero = 12,
    Honkai3Bilibili = 10000,
    WutheringWaves = 152,
}

impl GameType {
    pub fn scan_url(self) -> Option<&'static str> {
        match self {
            GameType::Honkai3 => Some("https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/scan"),
            GameType::Genshin => Some("https://api-sdk.mihoyo.com/hk4e_cn/combo/panda/qrcode/scan"),
            GameType::HonkaiStarRail => {
                Some("https://api-sdk.mihoyo.com/hkrpg_cn/combo/panda/qrcode/scan")
            }
            GameType::ZenlessZoneZero => {
                Some("https://api-sdk.mihoyo.com/nap_cn/combo/panda/qrcode/scan")
            }
            GameType::Honkai3Bilibili | GameType::WutheringWaves => None,
        }
    }
    pub fn label(self) -> &'static str {
        match self {
            GameType::Honkai3 => "崩坏3",
            GameType::Genshin => "原神",
            GameType::HonkaiStarRail => "星穹铁道",
            GameType::ZenlessZoneZero => "绝区零",
            GameType::Honkai3Bilibili => "BiliBili崩坏3",
            GameType::WutheringWaves => "鸣潮",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Account {
    pub uid: String,
    pub name: String,
    /// "官服" 或 "崩坏3B服"，与原版配置兼容
    #[serde(rename = "type")]
    pub account_type: String,
    pub note: String,
    /// 官服为 stoken，B服为 access_key
    pub access_key: String,
    pub mid: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfig {
    pub auto_exit: bool,
    pub auto_login: bool,
    pub auto_start: bool,
    pub account: Vec<Account>,
    pub last_account: usize,
    pub num: usize,
    /// 安全改进：是否允许请求 api.v6qbb.cloud 获取 B服 dispatch（默认关）
    #[serde(default)]
    pub allow_v6qbb_dispatch: bool,
    /// 用户自备的 B服 dispatch 字符串（优先于远程获取）
    #[serde(default)]
    pub bh3_dispatch: String,
    /// 抖音直播请求是否使用用户自备 Cookie（默认空，不硬编码）
    #[serde(default)]
    pub douyin_cookie: String,
    /// 屏幕识别间隔（毫秒），越小越快、CPU 占用越高
    #[serde(default = "default_screen_scan_interval_ms")]
    pub screen_scan_interval_ms: u64,
    /// 直播识别抽帧帧率（fps，1~30），越高采样等待越短、CPU 占用越高
    #[serde(default = "default_live_scan_fps")]
    pub live_scan_fps: u64,
    /// 每游戏默认账号：游戏名 -> "type|uid"，每游戏至多一个
    #[serde(default)]
    pub default_accounts: std::collections::HashMap<String, String>,
    /// 日志开关（默认开，记录每个事件）
    #[serde(default = "default_true")]
    pub log_enabled: bool,
    /// 主题：system/dark/light
    #[serde(default = "default_theme_mode")]
    pub theme_mode: String,
    /// 窗口置顶
    #[serde(default)]
    pub pin_top: bool,
    /// 直播识别行（地址 + 账号 type|uid），重启恢复
    #[serde(default)]
    pub live_rows: Vec<LiveRowCfg>,
    /// 记住窗口大小和位置（默认开）
    #[serde(default = "default_true")]
    pub remember_window: bool,
    #[serde(default)]
    pub window_x: i32,
    #[serde(default)]
    pub window_y: i32,
    #[serde(default)]
    pub window_width: u32,
    #[serde(default)]
    pub window_height: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LiveRowCfg {
    pub url: String,
    #[serde(default)]
    pub account_key: String,
}

fn default_true() -> bool { true }
fn default_theme_mode() -> String { "system".into() }

fn default_screen_scan_interval_ms() -> u64 {
    200
}

fn default_live_scan_fps() -> u64 {
    5
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            auto_exit: false,
            auto_login: true,
            auto_start: false,
            account: Vec::new(),
            last_account: 0,
            num: 0,
            allow_v6qbb_dispatch: false,
            bh3_dispatch: String::new(),
            douyin_cookie: String::new(),
            screen_scan_interval_ms: default_screen_scan_interval_ms(),
            live_scan_fps: default_live_scan_fps(),
            default_accounts: Default::default(),
            log_enabled: true,
            theme_mode: default_theme_mode(),
            pin_top: false,
            live_rows: Vec::new(),
            remember_window: true,
            window_x: 0,
            window_y: 0,
            window_width: 0,
            window_height: 0,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GeetestData {
    pub action_type: String,
    pub session_id: String,
    pub mmt_type: i64,
    pub gt: String,
    pub challenge: String,
    pub server_type: ServerType,
}
