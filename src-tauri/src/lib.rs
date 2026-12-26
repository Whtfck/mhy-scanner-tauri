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
    live_scanning: Arc<AtomicBool>,
    last_ticket: Arc<std::sync::Mutex<String>>,
    /// 识别瞬间已占用（Panda scan 成功）的二维码，确认时直接用，
    /// 不再重复 scan——重复 scan 同一 ticket 会被服务器判为已被使用。
    pending_qr: Arc<std::sync::Mutex<Option<PendingQr>>>,
}

struct PendingQr {
    ticket: String,
    passport_url: String,
}

/// 二维码占用：识别到官服二维码的瞬间立刻发 Panda scan（与原版一致），
/// 在弹窗/账号匹配/stoken 校验之前先把 ticket 占住，避免直播等场景被别人先扫。
/// 返回 (是否已占用, 失败原因)。鸣潮无此接口，返回 (false, "")。
fn occupy_qr(
    api: &mhy_api::MhyApi,
    pending: &Arc<std::sync::Mutex<Option<PendingQr>>>,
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
            *pending.lock().unwrap() = Some(PendingQr {
                ticket: ticket.to_string(),
                passport_url,
            });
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
    pending: &Arc<std::sync::Mutex<Option<PendingQr>>>,
    ticket: &str,
) -> Option<String> {
    let mut slot = pending.lock().unwrap();
    match slot.as_ref() {
        Some(p) if p.ticket == ticket => slot.take().map(|p| p.passport_url),
        _ => None,
    }
}

#[tauri::command]
fn get_config() -> AppConfig {
    let mut cfg = config::load();
    for acc in &mut cfg.account {
        acc.access_key = secure::unprotect(&acc.access_key);
    }
    cfg
}

#[tauri::command]
fn save_config(cfg: AppConfig) -> Result<(), String> {
    let mut stored = cfg.clone();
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
    log::log("start_screen_scan");
    *state.last_ticket.lock().unwrap() = String::new();
    if state.screen_scanning.swap(true, Ordering::SeqCst) {
        return;
    }
    let scanning = state.screen_scanning.clone();
    let last_ticket = state.last_ticket.clone();
    let api = state.api.clone();
    let pending_qr = state.pending_qr.clone();
    std::thread::spawn(move || {
        while scanning.load(Ordering::SeqCst) {
            if let Some((game, ticket)) = screen::scan_screen_once() {
                let fresh = {
                    let mut last = last_ticket.lock().unwrap();
                    if *last == ticket { false } else { *last = ticket.clone(); true }
                };
                if fresh {
                    log::log(&format!("屏幕二维码识别成功 game={} ticket={ticket}", game.label()));
                    // 先占用再通知前端：弹窗/确认再慢，ticket 也已经是我们的
                    let (occupied, occupy_error) = occupy_qr(&api, &pending_qr, game, &ticket);
                    let _ = app.emit(
                        "qr-found",
                        serde_json::json!({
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
    state.live_scanning.store(false, Ordering::SeqCst);
}

#[tauri::command]
fn stop_screen_scan(state: State<'_, AppState>) {
    log::log("停止屏幕监视");
    state.screen_scanning.store(false, Ordering::SeqCst);
}

#[tauri::command]
fn stop_live_scan(state: State<'_, AppState>) {
    log::log("停止直播监视");
    state.live_scanning.store(false, Ordering::SeqCst);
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

/// 开始监视直播间：解析流地址 -> FFmpeg 拉流 -> 逐帧识别
#[tauri::command]
async fn start_live_scan(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    platform: String,
    room_id: String,
) -> Result<(), String> {
    if state.live_scanning.swap(true, Ordering::SeqCst) {
        return Ok(());
    }
    log::log(&format!("start_live_scan platform={platform} room={room_id}"));
    *state.last_ticket.lock().unwrap() = String::new();
    let client = reqwest_client();
    let (status, urls) = if platform == "douyin" {
        live::douyin_stream_url(&client, &room_id, &get_config().douyin_cookie).await
    } else {
        live::bilibili_stream_url(&client, &room_id).await
    }
    .map_err(|e| {
        state.live_scanning.store(false, Ordering::SeqCst);
        e.to_string()
    })?;
    log::log(&format!("直播拉流地址获取成功 status={status:?}"));
    if status != live::LiveStatus::Normal {
        state.live_scanning.store(false, Ordering::SeqCst);
        return Err(format!("直播间状态异常: {status:?}"));
    }
    let scanning = state.live_scanning.clone();
    let last_ticket = state.last_ticket.clone();
    let api = state.api.clone();
    let pending_qr = state.pending_qr.clone();
    std::thread::spawn(move || {
        let mut result = Ok((false, 0u64));
        for (i, url) in urls.iter().enumerate() {
            if !scanning.load(Ordering::SeqCst) { break; }
            log::log(&format!("尝试拉流地址 {}/{}", i + 1, urls.len()));
            result = stream::run_ffmpeg_stream(url, get_config().live_scan_fps, scanning.clone(), |frame, w, h| {
            if let Some((game, ticket)) = screen::decode_bgr_frame(frame, w, h) {
                let fresh = {
                    let mut last = last_ticket.lock().unwrap();
                    if *last == ticket { false } else { *last = ticket.clone(); true }
                };
                if fresh {
                    log::log(&format!("直播二维码识别成功 game={} ticket={ticket}", game.label()));
                    let (occupied, occupy_error) = occupy_qr(&api, &pending_qr, game, &ticket);
                    let _ = app.emit(
                        "qr-found",
                        serde_json::json!({
                            "game": game.label(), "gameId": game as i64, "ticket": ticket,
                            "occupied": occupied, "occupyError": occupy_error
                        }),
                    );
                    return false;
                }
            }
            true
            });
            match &result {
                Ok((true, _)) => break,               // 命中或用户停止
                Ok((false, frames)) if *frames > 0 => break, // 拉到过帧后中断
                Ok((false, _)) => log::log("该地址未拉到帧，换下一个"),
                Err(e) => log::log(&format!("拉流错误: {e}")),
            }
        }
        if let Ok((false, _)) = result {
            let _ = app.emit("live-stopped", ());
        }
        scanning.store(false, Ordering::SeqCst);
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
    #[cfg(windows)]
    {
        let _ = std::process::Command::new("notepad.exe").arg(&path).spawn();
    }
    Ok(path.to_string_lossy().into_owned())
}

pub fn run() {
    tauri::Builder::default()
        .manage(AppState {
            api: mhy_api::MhyApi::new(),
            screen_scanning: Arc::new(AtomicBool::new(false)),
            live_scanning: Arc::new(AtomicBool::new(false)),
            last_ticket: Arc::new(std::sync::Mutex::new(String::new())),
            pending_qr: Arc::new(std::sync::Mutex::new(None)),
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
            log_event,
            kuro_sms_send,
            kuro_login,
            confirm_kuro,
            kuro_scan_sms
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
