//! 简单文件日志：写到 exe 同目录 mhy-scanner.log，方便排查问题。

use std::io::Write;
use std::sync::Mutex;

static LOCK: Mutex<()> = Mutex::new(());
static ENABLED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);

pub fn set_enabled(on: bool) {
    ENABLED.store(on, std::sync::atomic::Ordering::SeqCst);
}

pub fn log_path() -> std::path::PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.join("mhy-scanner.log")))
        .unwrap_or_else(|| std::path::PathBuf::from("mhy-scanner.log"))
}

pub fn log(msg: &str) {
    if !ENABLED.load(std::sync::atomic::Ordering::SeqCst) {
        return;
    }
    let _guard = LOCK.lock();
    let dur = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default();
    // UTC+8 显示
    let secs = dur.as_secs() + 8 * 3600;
    let (h, m, s) = ((secs / 3600) % 24, (secs / 60) % 60, secs % 60);
    let ts = format!("{h:02}:{m:02}:{s:02}.{:03}", dur.subsec_millis());
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(log_path())
    {
        let _ = writeln!(f, "[{ts}] {msg}");
    }
}
