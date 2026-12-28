mod screen;
mod secure;

use mhy_core::{backup, bili_sdk, config, kuro_api, live, log, mhy_api, models, stream};

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use models::{Account, AppConfig, GeetestData};
use tauri::{Emitter, State};

struct AppState {
    api: mhy_api::MhyApi,
    screen_scanning: Arc<AtomicBool>,
    /// 每条直播行一个独立监视标志：row_id -> scanning，互不影响
    live_flows: Arc<std::sync::Mutex<std::collections::HashMap<String, Arc<AtomicBool>>>>,
    /// 每流程上次识别的 ticket，避免同一码重复触发
    last_tickets: Arc<std::sync::Mutex<std::collections::HashMap<String, String>>>,
    /// 识别瞬间已占用（Panda scan 成功）的二维码，按 ticket 存，
    /// 确认时直接用，不再重复 scan——重复 scan 会被判为已被使用。
    pending_qr: Arc<std::sync::Mutex<std::collections::HashMap<String, String>>>,
}


/// 监视期间保持到米哈游两个域名的连接热着：启动时预热一次，
/// 之后每 25 秒保活，直到屏幕和直播监视都停止。
fn start_prewarm(state: &AppState) {
    let api = state.api.clone();
    let screen = state.screen_scanning.clone();
    let flows = state.live_flows.clone();
    let any_live = move || flows.lock().unwrap().values().any(|f| f.load(Ordering::SeqCst));
    std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(50));
        while screen.load(Ordering::SeqCst) || any_live() {
            tauri::async_runtime::block_on(api.prewarm());
            for _ in 0..25 {
                if !screen.load(Ordering::SeqCst) && !any_live() {
                    return;
                }
                std::thread::sleep(std::time::Duration::from_secs(1));
            }
        }
    });
}

/// 二维码占用：识别到官服二维码的瞬间立刻发 Panda scan（与原版一致），
/// 在弹窗/账号匹配/stoken 校验之前先把 ticket 占住，避免直播等场景被别人先扫。
/// 返回 (是否已占用, 失败原因)。鸣潮无此接口，返回 (false, "")。
fn occupy_qr(
    api: &mhy_api::MhyApi,
    pending: &Arc<std::sync::Mutex<std::collections::HashMap<String, String>>>,
    game: models::GameType,
    ticket: &str,
) -> (bool, String) {
    if game.scan_url().is_none() {
        return (false, String::new());
    }
    let started = std::time::Instant::now();
    log::log(&format!("二维码占用开始 game={} ticket={ticket}", game.label()));
    match tauri::async_runtime::block_on(api.panda_scan(game, ticket)) {
        Ok(passport_url) if !passport_url.is_empty() => {
            log::log(&format!(
                "二维码占用成功 game={} 耗时={}ms",
                game.label(),
                started.elapsed().as_millis()
            ));
            pending.lock().unwrap().insert(ticket.to_string(), passport_url);
            (true, String::new())
        }
        Ok(_) => {
            let msg = "二维码占用失败：服务器未返回 passport_qr_url".to_string();
            log::log(&msg);
            (false, msg)
        }
        Err(e) => {
            let msg = e.to_string();
            log::log(&format!("{msg} 耗时={}ms", started.elapsed().as_millis()));
            (false, msg)
        }
    }
}

/// 取出已占用的 passport_url（ticket 必须匹配）；没有则 None，确认时再补占用。
fn take_pending(
    pending: &Arc<std::sync::Mutex<std::collections::HashMap<String, String>>>,
    ticket: &str,
) -> Option<String> {
    pending.lock().unwrap().remove(ticket)
}

#[tauri::command]
fn get_config() -> AppConfig {
    let mut cfg = config::load();
    log::set_enabled(cfg.log_enabled);
    for acc in &mut cfg.account {
        acc.access_key = secure::unprotect(&acc.access_key);
    }
    cfg
}

#[tauri::command]
fn save_config(cfg: AppConfig) -> Result<(), String> {
    log::set_enabled(cfg.log_enabled);
    let mut stored = cfg.clone();
    // 窗口位置由后端事件维护，前端保存时不要用旧值覆盖
    let disk = config::load();
    stored.window_x = disk.window_x;
    stored.window_y = disk.window_y;
    stored.window_width = disk.window_width;
    stored.window_height = disk.window_height;
    for acc in &mut stored.account {
        acc.access_key = secure::protect(&acc.access_key);
    }
    config::save(&stored).map_err(|e| e.to_string())
}

/// 导出跨端加密备份。get_config 已把 DPAPI 令牌解回明文，
/// 再由用户口令加密，Android 端可直接导入。
#[tauri::command]
fn export_accounts(password: String) -> Result<String, String> {
    let cfg = get_config();
    if cfg.account.is_empty() {
        return Err("没有可导出的账号".into());
    }
    log::log(&format!("导出账号备份 count={}", cfg.account.len()));
    backup::encrypt_backup(&backup::payload_from_config(&cfg), &password)
        .map_err(|e| e.to_string())
}

/// 导入跨端加密备份或旧版 PC userinfo.json。
/// 返回 [新增数, 更新数, 导入后配置]，配置中的令牌为明文供前端使用，
/// 落盘时仍走 save_config 的 DPAPI 加密。
#[tauri::command]
fn import_accounts(
    content: String,
    password: String,
    replace: bool,
    import_settings: bool,
) -> Result<(usize, usize, AppConfig), String> {
    let mut payload = backup::parse_import_allow_dpapi(&content, &password)
        .map_err(|e| e.to_string())?;
    for acc in &mut payload.accounts {
        if acc.access_key.starts_with("dpapi:") {
            acc.access_key = secure::unprotect(&acc.access_key);
            if acc.access_key.is_empty() {
                return Err("DPAPI 令牌解密失败：该配置不属于当前 Windows 用户，请在原电脑导出加密备份".into());
            }
        }
    }
    let mut cfg = get_config();
    let (added, updated) = backup::apply_import(&mut cfg, payload, replace, import_settings);
    save_config(cfg.clone())?;
    log::log(&format!("导入账号备份 added={added} updated={updated} replace={replace}"));
    Ok((added, updated, cfg))
}

/// 米游社扫码登录：创建二维码，返回 [ticket, url]
#[tauri::command]
async fn create_qr_login(state: State<'_, AppState>) -> Result<(String, String), String> {
    state.api.create_qr_login().await.map_err(|e| e.to_string())
}

/// 轮询扫码登录；成功返回账号
#[tauri::command]
async fn poll_qr_login(
    state: State<'_, AppState>,
    ticket: String,
) -> Result<Option<Account>, String> {
    match state.api.query_qr_login(&ticket).await {
        Ok(Some((uid, mid, stoken))) => {
            let name = state.api.nickname(&uid).await.unwrap_or_default();
            Ok(Some(Account {
                uid,
                name,
                account_type: "官服".into(),
                note: String::new(),
                access_key: stoken,
                mid,
            }))
        }
        Ok(None) => Ok(None),
        Err(e) => Err(e.to_string()),
    }
}

/// Cookie 登录：解析 stoken/mid/stuid 后取昵称
#[tauri::command]
async fn cookie_login(state: State<'_, AppState>, cookie: String) -> Result<Account, String> {
    let get = |key: &str| {
        cookie.split(';').find_map(|part| {
            let (k, v) = part.trim().split_once('=')?;
            (k == key).then(|| v.to_string())
        })
    };
    let uid = get("stuid")
        .or_else(|| get("ltuid"))
        .or_else(|| get("account_id"))
        .ok_or("Cookie格式错误")?;
    let stoken = get("stoken").ok_or("Cookie格式错误")?;
    let mid = get("mid").ok_or("Cookie格式错误")?;
    let name = state.api.nickname(&uid).await.map_err(|e| e.to_string())?;
    Ok(Account {
        uid,
        name,
        account_type: "官服".into(),
        note: String::new(),
        access_key: stoken,
        mid,
    })
}

/// 开始监视屏幕：后台循环识别，命中后发 "qr-found" 事件给前端确认，
/// 前端确认后调用 confirm_login。auto_login 时前端可直接确认。
#[tauri::command]
fn start_screen_scan(app: tauri::AppHandle, state: State<'_, AppState>) {
    log::log("屏幕 开始监视");
    state.last_tickets.lock().unwrap().remove("screen");
    if state.screen_scanning.swap(true, Ordering::SeqCst) {
        return;
    }
    start_prewarm(&state);
    let scanning = state.screen_scanning.clone();
    let last_tickets = state.last_tickets.clone();
    let api = state.api.clone();
    let pending_qr = state.pending_qr.clone();
    std::thread::spawn(move || {
        while scanning.load(Ordering::SeqCst) {
            if let Some((game, ticket)) = screen::scan_screen_once() {
                let fresh = {
                    let mut map = last_tickets.lock().unwrap();
                    if map.get("screen").map(|t| t.as_str()) == Some(ticket.as_str()) {
                        false
                    } else {
                        map.insert("screen".into(), ticket.clone());
                        true
                    }
                };
                if fresh {
                    log::log(&format!("屏幕 二维码识别成功 game={} ticket={ticket}", game.label()));
                    // 先占用再通知前端：弹窗/确认再慢，ticket 也已经是我们的
                    let (occupied, occupy_error) = occupy_qr(&api, &pending_qr, game, &ticket);
                    let _ = app.emit(
                        "qr-found",
                        serde_json::json!({
                            "flow": "screen",
                            "game": game.label(),
                            "gameId": game as i64,
                            "ticket": ticket,
                            "occupied": occupied,
                            "occupyError": occupy_error,
                        }),
                    );
                    break;
                }
            }
            let interval = get_config().screen_scan_interval_ms.clamp(10, 5000);
            std::thread::sleep(std::time::Duration::from_millis(interval));
        }
        scanning.store(false, Ordering::SeqCst);
    });
}

#[tauri::command]
fn stop_scan(state: State<'_, AppState>) {
    log::log("停止全部监视");
    state.screen_scanning.store(false, Ordering::SeqCst);
    for flag in state.live_flows.lock().unwrap().values() {
        flag.store(false, Ordering::SeqCst);
    }
}

#[tauri::command]
fn stop_screen_scan(state: State<'_, AppState>) {
    log::log("停止屏幕监视");
    state.screen_scanning.store(false, Ordering::SeqCst);
}

#[tauri::command]
fn stop_live_scan(state: State<'_, AppState>, row_id: String) {
    log::log(&format!("直播行{row_id} 停止监视"));
    if let Some(flag) = state.live_flows.lock().unwrap().get(&row_id) {
        flag.store(false, Ordering::SeqCst);
    }
}

/// 官服确认登录：Panda scan -> passport scan -> confirm
#[tauri::command]
async fn confirm_login(
    state: State<'_, AppState>,
    account: Account,
    game_id: i64,
    ticket: String,
) -> Result<bool, String> {
    let game = match game_id {
        1 => models::GameType::Honkai3,
        4 => models::GameType::Genshin,
        8 => models::GameType::HonkaiStarRail,
        12 => models::GameType::ZenlessZoneZero,
        _ => return Err("未知游戏".into()),
    };
    // 优先用识别瞬间已占用的结果；没有（占用失败/旧流程）才在这里补占用。
    // 不再在占用前校验 stoken——那次额外请求正是把 ticket 让给别人的窗口，
    // stoken 失效会在下面的 passport scan 直接报错。
    let passport_url = match take_pending(&state.pending_qr, &ticket) {
        Some(url) => {
            log::log("确认登录：使用已占用的二维码，不重复 scan");
            url
        }
        None => state
            .api
            .panda_scan(game, &ticket)
            .await
            .map_err(|e| e.to_string())?,
    };
    state
        .api
        .qr_login_step(&account.access_key, &account.mid, &passport_url, false)
        .await
        .map_err(|e| e.to_string())?;
    state
        .api
        .qr_login_step(&account.access_key, &account.mid, &passport_url, true)
        .await
        .map_err(|e| e.to_string())?;
    Ok(true)
}


/// B服账号密码登录；code=200000 时前端弹极验后带参数重试
#[tauri::command]
async fn bili_login(
    account: String,
    pwd: String,
    geetest: Option<(String, String, String)>,
) -> Result<serde_json::Value, String> {
    let sdk = bili_sdk::BiliSdk::new();
    let gt = geetest
        .as_ref()
        .map(|(a, b, c)| (a.as_str(), b.as_str(), c.as_str()));
    let r = sdk.login(&account, &pwd, gt).await.map_err(|e| e.to_string())?;
    Ok(serde_json::json!({
        "code": r.code, "message": r.message,
        "account": if r.code == 0 {
            serde_json::json!({
                "uid": r.uid, "name": r.uname, "type": "崩坏3B服",
                "note": "", "access_key": r.access_key, "mid": ""
            })
        } else { serde_json::Value::Null }
    }))
}

#[tauri::command]
async fn bili_captcha() -> Result<GeetestData, String> {
    bili_sdk::BiliSdk::new()
        .start_captcha()
        .await
        .map_err(|e| e.to_string())
}

/// 短信发码；返回极验数据（需要时）或 null
#[tauri::command]
async fn sms_send_code(
    state: State<'_, AppState>,
    mobile: String,
    aigis: Option<String>,
) -> Result<serde_json::Value, String> {
    let (code, geetest) = state
        .api
        .create_login_captcha(&mobile, aigis.as_deref())
        .await
        .map_err(|e| e.to_string())?;
    Ok(serde_json::json!({ "retcode": code, "geetest": geetest }))
}

/// 开始监视一条直播行：解析流地址 -> FFmpeg 拉流 -> 逐帧识别。
/// 每行独立标志与状态，命中/失败只停自己，不影响屏幕和其他行。
#[tauri::command]
async fn start_live_scan(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    row_id: String,
    platform: String,
    room_id: String,
) -> Result<(), String> {
    let scanning = {
        let mut flows = state.live_flows.lock().unwrap();
        if let Some(flag) = flows.get(&row_id) {
            if flag.load(Ordering::SeqCst) {
                return Ok(());
            }
        }
        let flag = Arc::new(AtomicBool::new(true));
        flows.insert(row_id.clone(), flag.clone());
        flag
    };
    start_prewarm(&state);
    log::log(&format!("直播行{row_id} 开始监视 platform={platform} room={room_id}"));
    state.last_tickets.lock().unwrap().remove(&row_id);
    let client = reqwest_client();
    let resolved = if platform == "douyin" {
        live::douyin_stream_url(&client, &room_id, &get_config().douyin_cookie).await
    } else {
        live::bilibili_stream_url(&client, &room_id).await
    };
    let (status, urls) = match resolved {
        Ok(v) => v,
        Err(e) => {
            scanning.store(false, Ordering::SeqCst);
            log::log(&format!("直播行{row_id} 解析失败: {e}"));
            return Err(e.to_string());
        }
    };
    log::log(&format!("直播行{row_id} 拉流地址获取成功 status={status:?}"));
    if status != live::LiveStatus::Normal {
        scanning.store(false, Ordering::SeqCst);
        let msg = match status {
            live::LiveStatus::NotLive => "直播间未开播".to_string(),
            live::LiveStatus::Absent => "直播间不存在".to_string(),
            _ => format!("直播间状态异常: {status:?}"),
        };
        return Err(msg);
    }
    let last_tickets = state.last_tickets.clone();
    let api = state.api.clone();
    let pending_qr = state.pending_qr.clone();
    std::thread::spawn(move || {
        let mut result = Ok((false, 0u64));
        for (i, url) in urls.iter().enumerate() {
            if !scanning.load(Ordering::SeqCst) { break; }
            log::log(&format!("直播行{row_id} 尝试拉流地址 {}/{}", i + 1, urls.len()));
            let row = row_id.clone();
            result = stream::run_ffmpeg_stream(url, get_config().live_scan_fps, scanning.clone(), |frame, w, h| {
                if let Some((game, ticket)) = screen::decode_bgr_frame(frame, w, h) {
                    let fresh = {
                        let mut map = last_tickets.lock().unwrap();
                        if map.get(&row).map(|t| t.as_str()) == Some(ticket.as_str()) {
                            false
                        } else {
                            map.insert(row.clone(), ticket.clone());
                            true
                        }
                    };
                    if fresh {
                        log::log(&format!("直播行{row} 二维码识别成功 game={} ticket={ticket}", game.label()));
                        let (occupied, occupy_error) = occupy_qr(&api, &pending_qr, game, &ticket);
                        let _ = app.emit(
                            "qr-found",
                            serde_json::json!({
                                "flow": row, "game": game.label(), "gameId": game as i64,
                                "ticket": ticket, "occupied": occupied, "occupyError": occupy_error
                            }),
                        );
                        return false;
                    }
                }
                true
            });
            match &result {
                Ok((true, _)) => break,
                Ok((false, frames)) if *frames > 0 => break,
                Ok((false, _)) => log::log(&format!("直播行{row_id} 该地址未拉到帧，换下一个")),
                Err(e) => log::log(&format!("直播行{row_id} 拉流错误: {e}")),
            }
        }
        let was_scanning = scanning.swap(false, Ordering::SeqCst);
        if was_scanning {
            if let Ok((false, _)) = result {
                log::log(&format!("直播行{row_id} 拉流中断"));
                let _ = app.emit("live-stopped", serde_json::json!({ "flow": row_id }));
            }
        }
    });
    Ok(())
}

fn reqwest_client() -> mhy_core::reqwest::Client {
    mhy_core::reqwest::Client::new()
}

/// B服确认登录。dispatch 优先用用户自备值；为空且用户显式允许时才请求 v6qbb。
#[tauri::command]
async fn confirm_bh3_bili(
    state: State<'_, AppState>,
    account: Account,
    ticket: String,
) -> Result<bool, String> {
    let cfg = get_config();
    let dispatch = if !cfg.bh3_dispatch.is_empty() {
        cfg.bh3_dispatch.clone()
    } else if cfg.allow_v6qbb_dispatch {
        reqwest_client()
            .get("https://api.v6qbb.cloud/get_bh3_bilibili_oa")
            .send()
            .await
            .map_err(|e| e.to_string())?
            .text()
            .await
            .map_err(|e| e.to_string())?
    } else {
        return Err("未配置 B服 dispatch，且未允许请求 api.v6qbb.cloud（设置中可开启）".into());
    };
    if take_pending(&state.pending_qr, &ticket).is_some() {
        log::log("B服确认：二维码已占用，跳过重复 scanCheck");
    } else if !state
        .api
        .bh3_bili_scan_check(&ticket)
        .await
        .map_err(|e| e.to_string())?
    {
        return Ok(false);
    }
    state
        .api
        .bh3_bili_scan_confirm(
            &ticket,
            &account.uid,
            &account.access_key,
            &account.name,
            &dispatch,
        )
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn kuro_sms_send(phone: String, geetest: String) -> Result<(), String> {
    log::log("kuro_sms_send");
    let j = kuro_api::get_sms_code(&reqwest_client(), &phone, &geetest)
        .await
        .map_err(|e| e.to_string())?;
    if j["success"].as_bool() == Some(true) {
        Ok(())
    } else {
        Err(format!("获取验证码失败: {}", j["msg"].as_str().unwrap_or("")))
    }
}

#[tauri::command]
async fn kuro_login(phone: String, code: String) -> Result<Account, String> {
    log::log("kuro_login");
    let client = reqwest_client();
    let (uid, token) = kuro_api::login_by_sms(&client, &phone, &code)
        .await
        .map_err(|e| e.to_string())?;
    let name = kuro_api::user_name(&client, &uid, &token)
        .await
        .unwrap_or_default();
    Ok(Account {
        uid,
        name,
        account_type: "鸣潮官服".into(),
        note: String::new(),
        access_key: token,
        mid: String::new(),
    })
}

/// 鸣潮确认：roleInfos -> scanLogin。返回 code：200 成功，2240 需短信
#[tauri::command]
async fn confirm_kuro(
    account: Account,
    ticket: String,
    auto_login: bool,
    sms_code: String,
) -> Result<(i64, String), String> {
    log::log(&format!("confirm_kuro qr={ticket}"));
    let client = reqwest_client();
    if sms_code.is_empty() {
        let (code, msg) = kuro_api::scan_qr(&client, &ticket, &account.access_key)
            .await
            .map_err(|e| e.to_string())?;
        if code != 200 {
            return Ok((code, msg));
        }
    }
    kuro_api::confirm_qr(&client, &ticket, &account.access_key, auto_login, &sms_code)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn kuro_scan_sms(account: Account) -> Result<(), String> {
    kuro_api::send_scan_sms(&reqwest_client(), &account.access_key)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn log_event(msg: String) {
    log::log(&format!("UI: {msg}"));
}

#[tauri::command]
fn open_log() -> Result<String, String> {
    let path = log::log_path();
    log::log("open_log");
    // 用系统默认应用打开，不指定具体程序
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        let _ = std::process::Command::new("cmd")
            .args(["/C", "start", ""])
            .arg(&path)
            .creation_flags(CREATE_NO_WINDOW)
            .spawn();
    }
    #[cfg(target_os = "macos")]
    {
        let _ = std::process::Command::new("open").arg(&path).spawn();
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        let _ = std::process::Command::new("xdg-open").arg(&path).spawn();
    }
    Ok(path.to_string_lossy().into_owned())
}

#[tauri::command]
fn read_log() -> String {
    let text = std::fs::read_to_string(log::log_path()).unwrap_or_default();
    // 只回最后 500 行，避免日志过大卡界面
    let lines: Vec<&str> = text.lines().collect();
    let start = lines.len().saturating_sub(500);
    lines[start..].join("\n")
}

#[tauri::command]
fn clear_log() {
    let _ = std::fs::write(log::log_path(), "");
    log::log("日志已清空");
}

#[tauri::command]
fn set_always_on_top(app: tauri::AppHandle, on: bool) {
    use tauri::Manager;
    log::log(&format!("窗口置顶={on}"));
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.set_always_on_top(on);
    }
}

fn save_window_state(pos: Option<tauri::PhysicalPosition<i32>>, size: Option<tauri::PhysicalSize<u32>>) {
    use std::sync::atomic::{AtomicU64, Ordering as AOrd};
    static LAST: AtomicU64 = AtomicU64::new(0);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    if now.saturating_sub(LAST.load(AOrd::SeqCst)) < 400 {
        return;
    }
    LAST.store(now, AOrd::SeqCst);
    let mut cfg = config::load();
    if !cfg.remember_window {
        return;
    }
    if let Some(p) = pos {
        // Windows 最小化时窗口被移到 (-32000,-32000)，绝不能保存
        if p.x <= -10000 || p.y <= -10000 {
            return;
        }
        cfg.window_x = p.x;
        cfg.window_y = p.y;
    }
    if let Some(sz) = size {
        if sz.width < 200 || sz.height < 200 {
            return;
        }
        cfg.window_width = sz.width;
        cfg.window_height = sz.height;
    }
    let _ = config::save(&cfg);
}

pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            use tauri::Manager;
            let cfg = config::load();
            log::set_enabled(cfg.log_enabled);
            if let Some(win) = app.get_webview_window("main") {
                if cfg.remember_window && cfg.window_width >= 200 && cfg.window_height >= 200
                    && cfg.window_x > -10000 && cfg.window_y > -10000
                {
                    // 校验保存的矩形与任一显示器相交，否则放弃恢复（防屏幕外/已拔显示器）
                    let (x, y) = (cfg.window_x, cfg.window_y);
                    let (w, h) = (cfg.window_width as i32, cfg.window_height as i32);
                    let on_screen = win.available_monitors().map(|mons| {
                        mons.iter().any(|m| {
                            let mp = m.position();
                            let ms = m.size();
                            x < mp.x + ms.width as i32 && x + w > mp.x
                                && y < mp.y + ms.height as i32 && y + h > mp.y
                        })
                    }).unwrap_or(false);
                    if on_screen {
                        let _ = win.set_size(tauri::PhysicalSize::new(cfg.window_width, cfg.window_height));
                        let _ = win.set_position(tauri::PhysicalPosition::new(x, y));
                        log::log(&format!("恢复窗口位置 x={x} y={y} {w}x{h}"));
                    } else {
                        log::log(&format!("保存的窗口位置在屏幕外 x={x} y={y}，使用默认位置"));
                        let _ = win.center();
                    }
                }
                if cfg.pin_top {
                    let _ = win.set_always_on_top(true);
                }
                // 窗口初始隐藏，恢复完成后再显示，避免默认大小闪现后跳变
                let _ = win.show();
                let _ = win.set_focus();
            }
            Ok(())
        })
        .on_window_event(|win, event| match event {
            _ if win.is_minimized().unwrap_or(false) => {}
            tauri::WindowEvent::Moved(pos) => save_window_state(Some(*pos), None),
            tauri::WindowEvent::Resized(size) => save_window_state(None, Some(*size)),
            _ => {}
        })
        .manage(AppState {
            api: mhy_api::MhyApi::new(),
            screen_scanning: Arc::new(AtomicBool::new(false)),
            live_flows: Default::default(),
            last_tickets: Default::default(),
            pending_qr: Default::default(),
        })
        .invoke_handler(tauri::generate_handler![
            get_config,
            save_config,
            export_accounts,
            import_accounts,
            create_qr_login,
            poll_qr_login,
            cookie_login,
            start_screen_scan,
            stop_scan,
            stop_screen_scan,
            stop_live_scan,
            confirm_login,
            bili_login,
            bili_captcha,
            sms_send_code,
            start_live_scan,
            confirm_bh3_bili,
            open_log,
            read_log,
            clear_log,
            set_always_on_top,
            log_event,
            kuro_sms_send,
            kuro_login,
            confirm_kuro,
            kuro_scan_sms
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
