<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import QRCode from "qrcode";
import {
  NAlert, NButton, NCard, NCheckbox, NConfigProvider, NGlobalStyle, NInput,
  NInputGroup, NInputNumber, NModal, NPopover, NSelect, NSpace, NSwitch,
  NTag, NText, createDiscreteApi, darkTheme, useOsTheme,
} from "naive-ui";
import { runGeetest, runGeetest4 } from "./geetest";

interface Account {
  uid: string; name: string; type: string; note: string;
  access_key: string; mid: string;
}
interface LiveRowCfg { url: string; account_key: string }
interface AppConfig {
  auto_exit: boolean; auto_login: boolean; auto_start: boolean;
  account: Account[]; last_account: number; num: number;
  allow_v6qbb_dispatch: boolean; bh3_dispatch: string; douyin_cookie: string;
  screen_scan_interval_ms: number; live_scan_fps: number;
  default_accounts: Record<string, string>; log_enabled: boolean;
  theme_mode: string; pin_top: boolean; live_rows: LiveRowCfg[];
  remember_window: boolean; window_x: number; window_y: number;
  window_width: number; window_height: number;
}
type FlowState = "idle" | "running" | "success" | "failed";
interface FlowStatus { state: FlowState; text: string }
interface LiveRow {
  id: number; url: string; accountKey: string; status: FlowStatus;
}
interface QrFound {
  flow: string; game: string; gameId: number; ticket: string;
  occupied?: boolean; occupyError?: string;
}
interface ConfirmItem extends QrFound { account: Account; flowLabel: string }

const GAMES = [
  { id: 1, label: "崩坏3" }, { id: 4, label: "原神" },
  { id: 8, label: "星穹铁道" }, { id: 12, label: "绝区零" },
  { id: 152, label: "鸣潮" },
];

const osTheme = useOsTheme();
const config = ref<AppConfig>({
  auto_exit: false, auto_login: true, auto_start: false,
  account: [], last_account: 0, num: 0,
  allow_v6qbb_dispatch: false, bh3_dispatch: "", douyin_cookie: "",
  screen_scan_interval_ms: 200, live_scan_fps: 5,
  default_accounts: {}, log_enabled: true, theme_mode: "system",
  pin_top: false, live_rows: [], remember_window: true,
  window_x: 0, window_y: 0, window_width: 0, window_height: 0,
});
const theme = computed(() =>
  config.value.theme_mode === "dark" ||
  (config.value.theme_mode === "system" && osTheme.value === "dark")
    ? darkTheme : null);
const darkSwitch = computed({
  get: () => theme.value === darkTheme,
  set: (v: boolean) => { config.value.theme_mode = v ? "dark" : "light"; save(); },
});

// 顶部中间通知（Naive UI Message，多条堆叠、自动上移）
let discrete = createDiscreteApi(["message"], {
  configProviderProps: { theme: theme.value },
  messageProviderProps: { placement: "top", duration: 3000 },
});
watch(theme, (t) => {
  discrete = createDiscreteApi(["message"], {
    configProviderProps: { theme: t },
    messageProviderProps: { placement: "top", duration: 3000 },
  });
});
function notify(text: string, type: "success" | "error" | "info" | "warning" = "info") {
  discrete.message[type](text);
  logEvent(`通知: ${text}`);
}

const page = ref<"main" | "acct" | "general" | "douyin" | "bili" | "log">("main");
const drawerOpen = ref(false);
const settingsOpen = ref(true);
function go(p: typeof page.value) {
  page.value = p;
  drawerOpen.value = false;
  if (p === "log") refreshLog();
  logEvent(`切换页面 ${p}`);
}
function toggleLog() { go(page.value === "log" ? "main" : "log"); }

// ---------- 账号 ----------
const accountKey = (a: Account) => `${a.type}|${a.uid}`;
const accountByKey = (key: string) =>
  config.value.account.find((a) => accountKey(a) === key) ?? null;
const accountOptions = computed(() => config.value.account.map((a) => ({
  label: `${a.type === "官服" ? "官服" : a.type} · ${a.name || a.uid}`,
  value: accountKey(a),
})));
function compatible(acc: Account, gameId: number): boolean {
  if (acc.type === "鸣潮官服") return gameId === 152;
  if (acc.type === "崩坏3B服") return gameId === 1;
  return [1, 4, 8, 12].includes(gameId); // 官服
}
function gamesForAccount(acc: Account) {
  return GAMES.filter((g) => compatible(acc, g.id));
}
function isDefault(acc: Account, gameLabel: string) {
  return config.value.default_accounts[gameLabel] === accountKey(acc);
}
function toggleDefault(acc: Account, gameLabel: string) {
  if (isDefault(acc, gameLabel)) delete config.value.default_accounts[gameLabel];
  else config.value.default_accounts[gameLabel] = accountKey(acc);
  logEvent(`设置默认账号 ${gameLabel}=${acc.name}`);
  save();
}
function defaultAccountFor(gameLabel: string): Account | null {
  const key = config.value.default_accounts[gameLabel];
  return key ? accountByKey(key) : null;
}
function addAccount(acc: Account) {
  if (config.value.account.some((a) => a.uid === acc.uid && a.type === acc.type)) {
    notify("该账号已添加", "warning");
    return;
  }
  config.value.account.push(acc);
  save();
  showAdd.value = false;
  notify(`添加账号成功：${acc.name || acc.uid}`, "success");
}
function deleteAccount(acc: Account) {
  config.value.account = config.value.account.filter((a) => accountKey(a) !== accountKey(acc));
  for (const g of Object.keys(config.value.default_accounts)) {
    if (config.value.default_accounts[g] === accountKey(acc)) {
      delete config.value.default_accounts[g];
    }
  }
  rows.value.forEach((r) => { if (r.accountKey === accountKey(acc)) r.accountKey = ""; });
  if (screenAccountKey.value === accountKey(acc)) screenAccountKey.value = "";
  logEvent(`删除账号 ${acc.name} ${acc.type}`);
  save();
  notify(`已删除账号：${acc.name || acc.uid}`, "info");
}
async function copyCookie(acc: Account) {
  if (acc.type !== "官服") { notify("暂时不支持该类型复制 Cookie", "warning"); return; }
  await navigator.clipboard.writeText(`stoken=${acc.access_key}; stuid=${acc.uid}; mid=${acc.mid}`);
  notify("Cookie 已复制（注意剪贴板泄露风险）", "success");
}

// ---------- 添加账号（类型联动方式） ----------
const showAdd = ref(false);
const addType = ref<"mhy" | "bili" | "kuro">("mhy");
const addMethod = ref("qr");
const addTypeOptions = [
  { label: "米哈游官服", value: "mhy" },
  { label: "崩坏3 B服", value: "bili" },
  { label: "鸣潮（库洛）", value: "kuro" },
];
const methodOptions = computed(() => {
  if (addType.value === "mhy") return [
    { label: "扫码登录", value: "qr" },
    { label: "Cookie 登录", value: "cookie" },
    { label: "短信登录（确认接口损坏，暂不可用）", value: "sms" },
  ];
  if (addType.value === "bili") return [{ label: "账号密码登录", value: "pwd" }];
  return [{ label: "短信验证码登录", value: "kuro-sms" }];
});
watch(addType, () => {
  addMethod.value = methodOptions.value[0].value;
  if (addMethod.value === "qr" && showAdd.value) startQrLogin();
});
watch(addMethod, (m) => { if (m === "qr" && showAdd.value) startQrLogin(); });
function openAdd() {
  showAdd.value = true;
  logEvent("点击添加账号");
  if (addMethod.value === "qr") startQrLogin();
}
const qrImage = ref("");
const cookieText = ref("");
const biliAccount = ref("");
const biliPwd = ref("");
const mobile = ref("");
const smsCode = ref("");
const kuroMobile = ref("");
const kuroCode = ref("");
async function startQrLogin() {
  qrImage.value = "";
  try {
    const [ticket, url] = await invoke<[string, string]>("create_qr_login");
    qrImage.value = await QRCode.toDataURL(url, { width: 240, margin: 1 });
    const timer = setInterval(async () => {
      if (!showAdd.value || addMethod.value !== "qr") { clearInterval(timer); return; }
      const acc = await invoke<Account | null>("poll_qr_login", { ticket }).catch(() => null);
      if (acc) { clearInterval(timer); addAccount(acc); }
    }, 1000);
  } catch (e) { notify(String(e), "error"); }
}
async function cookieLogin() {
  try { addAccount(await invoke<Account>("cookie_login", { cookie: cookieText.value })); }
  catch (e) { notify(String(e), "error"); }
}
async function biliLogin(geetest?: [string, string, string]) {
  try {
    const r = await invoke<any>("bili_login", {
      account: biliAccount.value, pwd: biliPwd.value, geetest: geetest ?? null,
    });
    if (r.code === 0) { addAccount(r.account); return; }
    if (r.code === 200000) {
      const cap = await invoke<any>("bili_captcha");
      const validate = await runGeetest(cap.gt, cap.challenge);
      await biliLogin([cap.session_id, validate.geetest_challenge, validate.geetest_validate]);
      return;
    }
    notify(r.message || `B服登录失败 code=${r.code}`, "error");
  } catch (e) { notify(String(e), "error"); }
}
async function smsSend() {
  try {
    const r = await invoke<any>("sms_send_code", { mobile: mobile.value, aigis: null });
    if (r.geetest) {
      const validate = await runGeetest(r.geetest.gt, r.geetest.challenge);
      const aigis = `${r.geetest.session_id};${btoa(JSON.stringify(validate))}`;
      await invoke("sms_send_code", { mobile: mobile.value, aigis });
    }
    notify("验证码已发送（确认登录接口待逆向，暂不可用）", "warning");
  } catch (e) { notify(String(e), "error"); }
}
async function kuroSmsSend() {
  try {
    const validate = await runGeetest4("3f7e2d848ce0cb7e7d019d621e556ce2");
    await invoke("kuro_sms_send", { phone: kuroMobile.value, geetest: JSON.stringify(validate) });
    notify("验证码已发送", "success");
  } catch (e) { notify(String(e), "error"); }
}
async function kuroLogin() {
  try {
    addAccount(await invoke<Account>("kuro_login", { phone: kuroMobile.value, code: kuroCode.value }));
  } catch (e) { notify(String(e), "error"); }
}

// ---------- 导入 / 导出 ----------
const showTransfer = ref(false);
const transferTab = ref<"export" | "import">("export");
const exportPassword = ref("");
const exportPassword2 = ref("");
const importPassword = ref("");
const importContent = ref("");
const importFileName = ref("");
const importReplace = ref(false);
const importSettings = ref(true);
const transferBusy = ref(false);
async function exportAccounts() {
  if (exportPassword.value.length < 8) { notify("导出密码至少需要 8 个字符", "warning"); return; }
  if (exportPassword.value !== exportPassword2.value) { notify("两次输入的导出密码不一致", "warning"); return; }
  transferBusy.value = true;
  try {
    const content = await invoke<string>("export_accounts", { password: exportPassword.value });
    const url = URL.createObjectURL(new Blob([content], { type: "application/json" }));
    const a = document.createElement("a");
    a.href = url;
    a.download = `mhy-scanner-accounts-${new Date().toISOString().slice(0, 10)}.mhyscanner`;
    a.click();
    URL.revokeObjectURL(url);
    exportPassword.value = ""; exportPassword2.value = "";
    showTransfer.value = false;
    notify("账号已导出，请妥善保管文件和密码", "success");
  } catch (e) { notify(String(e), "error"); }
  finally { transferBusy.value = false; }
}
async function chooseImportFile(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0];
  if (!file) return;
  importFileName.value = file.name;
  importContent.value = await file.text();
}
async function importAccounts() {
  if (!importContent.value) { notify("请先选择备份或 PC 配置文件", "warning"); return; }
  transferBusy.value = true;
  try {
    const [added, updated, cfg] = await invoke<[number, number, AppConfig]>(
      "import_accounts",
      { content: importContent.value, password: importPassword.value,
        replace: importReplace.value, importSettings: importSettings.value });
    config.value = { ...config.value, ...cfg };
    importPassword.value = ""; importContent.value = ""; importFileName.value = "";
    showTransfer.value = false;
    notify(`导入完成：新增 ${added} 个，更新 ${updated} 个`, "success");
  } catch (e) { notify(String(e), "error"); }
  finally { transferBusy.value = false; }
}

// ---------- 屏幕扫码 ----------
const screenAccountKey = ref("");
const screenStatus = ref<FlowStatus>({ state: "idle", text: "未开始" });
const screenOptions = computed(() => [
  { label: "不选（按游戏用默认账号）", value: "" },
  ...accountOptions.value,
]);
async function toggleScreen() {
  if (screenStatus.value.state === "running") {
    await invoke("stop_screen_scan").catch(() => {});
    screenStatus.value = { state: "idle", text: "未开始" };
    notify("停止屏幕扫码", "info");
    logEvent("点击停止屏幕扫码");
    return;
  }
  if (!screenAccountKey.value && Object.keys(config.value.default_accounts).length === 0) {
    screenStatus.value = { state: "failed", text: "未设默认" };
    notify("开启未设默认，请先在账号管理设置", "error");
    return;
  }
  screenStatus.value = { state: "running", text: "监控中" };
  notify("开始屏幕扫码", "info");
  logEvent("点击开启屏幕扫码");
  await invoke("start_screen_scan").catch((e) => {
    screenStatus.value = { state: "failed", text: "启动失败" };
    notify(`屏幕扫码开启失败：${e}`, "error");
  });
}

// ---------- 直播行 ----------
let rowSeq = 0;
const rows = ref<LiveRow[]>([]);
const deleteMode = ref(false);
const checkedRows = ref<Set<number>>(new Set());
const showDeleteConfirm = ref(false);
function newRow(cfg?: LiveRowCfg): LiveRow {
  return {
    id: ++rowSeq, url: cfg?.url ?? "", accountKey: cfg?.account_key ?? "",
    status: { state: "idle", text: "未开始" },
  };
}
function detectPlatform(url: string): "douyin" | "bilibili" | null {
  const m = url.match(/https?:\/\/[^\s"'<>，。；;]+/);
  const s = m ? m[0] : url.trim();
  if (/live\.douyin\.com\/\d+/.test(s) || /douyin\.com\/(?:[^/?#]+\/)*live\/\d+/.test(s)
      || /[?&](?:live_)?web_rid=\d+/.test(s)) return "douyin";
  if (/live\.bilibili\.com\/\d+/.test(s)) return "bilibili";
  return null;
}
const platformLabel = (url: string) => {
  const p = detectPlatform(url);
  return p === "douyin" ? "抖音" : p === "bilibili" ? "B站" : "—";
};
const rowTypeLabel = (row: LiveRow) => {
  const acc = accountByKey(row.accountKey);
  return acc ? acc.type : "—";
};
const rowNo = (row: LiveRow) => rows.value.indexOf(row) + 1;
function onRowUrlInput(row: LiveRow) {
  if (row.status.state !== "running") {
    if (row.url.trim() && !detectPlatform(row.url)) {
      row.status = { state: "failed", text: "地址错误" };
    } else if (row.status.text === "地址错误") {
      row.status = { state: "idle", text: "未开始" };
    }
  }
  saveRows();
}
async function toggleRow(row: LiveRow) {
  const no = rowNo(row);
  if (row.status.state === "running") {
    await invoke("stop_live_scan", { rowId: String(row.id) }).catch(() => {});
    row.status = { state: "idle", text: "未开始" };
    notify(`停止直播监控（第${no}行）`, "info");
    logEvent(`点击停止直播行${no}`);
    return;
  }
  const platform = detectPlatform(row.url);
  if (!platform) {
    row.status = { state: "failed", text: "地址错误" };
    notify(`第${no}行开启地址错误，请粘贴抖音/B站直播间地址`, "error");
    return;
  }
  if (!row.accountKey || !accountByKey(row.accountKey)) {
    row.status = { state: "failed", text: "未选账号" };
    notify(`第${no}行开启未选账号`, "error");
    return;
  }
  row.status = { state: "running", text: "监控中" };
  notify(`开始直播监控（第${no}行）`, "info");
  logEvent(`点击开启直播行${no} ${platform} ${row.url}`);
  try {
    await invoke("start_live_scan", {
      rowId: String(row.id), platform, roomId: row.url,
    });
  } catch (e) {
    row.status = { state: "failed", text: "启动失败" };
    notify(`第${no}行直播监控失败：${e}`, "error");
  }
}
function addRow() {
  rows.value.push(newRow());
  logEvent("添加直播行");
  saveRows();
}
function toggleChecked(row: LiveRow, on: boolean) {
  if (on) checkedRows.value.add(row.id); else checkedRows.value.delete(row.id);
}
const rowsToDelete = computed(() => rows.value.filter((r) => checkedRows.value.has(r.id)));
function clickDeleteRows() {
  if (!deleteMode.value) {
    deleteMode.value = true;
    checkedRows.value = new Set();
    logEvent("点击删行，进入选择模式");
    return;
  }
  if (rowsToDelete.value.length === 0) {
    notify("请先勾选要删除的行", "warning");
    return;
  }
  showDeleteConfirm.value = true;
}
async function confirmDeleteRows() {
  const del = rowsToDelete.value;
  for (const row of del) {
    if (row.status.state === "running") {
      await invoke("stop_live_scan", { rowId: String(row.id) }).catch(() => {});
    }
  }
  rows.value = rows.value.filter((r) => !checkedRows.value.has(r.id));
  if (rows.value.length === 0) rows.value.push(newRow());
  checkedRows.value = new Set();
  deleteMode.value = false;
  showDeleteConfirm.value = false;
  logEvent(`删除直播行 ${del.length} 行`);
  notify(`已删除 ${del.length} 行`, "success");
  saveRows();
}
function cancelDeleteMode() {
  deleteMode.value = false;
  checkedRows.value = new Set();
}
let saveTimer: ReturnType<typeof setTimeout> | null = null;
function saveRows() {
  if (saveTimer) clearTimeout(saveTimer);
  saveTimer = setTimeout(() => save(), 600);
}

// ---------- 识别命中与确认（每流程独立） ----------
const confirmQueue = ref<ConfirmItem[]>([]);
const kuroSmsState = ref<{ ticket: string; uid: string; flowLabel: string; row?: LiveRow } | null>(null);
const kuroSmsCode = ref("");

function setFlowStatus(flow: string, status: FlowStatus) {
  if (flow === "screen") { screenStatus.value = status; return; }
  const row = rows.value.find((r) => String(r.id) === flow);
  if (row) row.status = status;
}
function flowLabel(flow: string): string {
  if (flow === "screen") return "屏幕扫码";
  const row = rows.value.find((r) => String(r.id) === flow);
  return row ? `第${rowNo(row)}行` : "直播行";
}
function failFlow(flow: string, reason: string) {
  setFlowStatus(flow, { state: "failed", text: "扫码失败" });
  notify(`${flowLabel(flow)}扫码失败：${reason}`, "error");
  logEvent(`${flowLabel(flow)} 失败 ${reason}`);
}
async function onQrFound(p: QrFound) {
  logEvent(`${flowLabel(p.flow)} 识别到${p.game}二维码 occupied=${!!p.occupied}`);
  // 解析账号：直播行用行内账号；屏幕用所选或按游戏默认
  let acc: Account | null = null;
  if (p.flow === "screen") {
    acc = screenAccountKey.value
      ? accountByKey(screenAccountKey.value)
      : defaultAccountFor(p.game);
    if (!acc) {
      failFlow(p.flow, screenAccountKey.value
        ? "所选账号不存在" : `未设置${p.game}默认账号`);
      return;
    }
  } else {
    const row = rows.value.find((r) => String(r.id) === p.flow);
    acc = row ? accountByKey(row.accountKey) : null;
    if (!acc) { failFlow(p.flow, "未选择账号"); return; }
  }
  if (!compatible(acc, p.gameId)) {
    failFlow(p.flow, `类型不一致（扫到${p.game}，账号为${acc.type}）`);
    return;
  }
  if (p.occupyError) { failFlow(p.flow, p.occupyError.replace(/^二维码占用失败：?/, "")); return; }
  const item: ConfirmItem = { ...p, account: acc, flowLabel: flowLabel(p.flow) };
  setFlowStatus(p.flow, { state: "running", text: "确认中" });
  if (config.value.auto_login) await doConfirm(item);
  else confirmQueue.value.push(item);
}
async function doConfirm(item: ConfirmItem) {
  const acc = item.account;
  logEvent(`${item.flowLabel} 确认登录 ${item.game} 账号=${acc.name}(${acc.type})`);
  try {
    if (acc.type === "鸣潮官服" || item.gameId === 152) {
      const [code, msg] = await invoke<[number, string]>("confirm_kuro", {
        account: acc, ticket: item.ticket,
        autoLogin: config.value.auto_login, smsCode: "",
      });
      if (code === 200) {
        setFlowStatus(item.flow, { state: "success", text: "登录成功" });
        notify(`登录成功（${item.flowLabel}）：鸣潮 ${acc.name}`, "success");
      } else if (code === 2240) {
        await invoke("kuro_scan_sms", { account: acc }).catch(() => {});
        const row = rows.value.find((r) => String(r.id) === item.flow);
        kuroSmsState.value = { ticket: item.ticket, uid: acc.uid, flowLabel: item.flowLabel, row };
        setFlowStatus(item.flow, { state: "running", text: "需验证码" });
        notify(`${item.flowLabel}需验证码，已发送`, "warning");
      } else {
        failFlow(item.flow, msg || `鸣潮确认失败 code=${code}`);
      }
      return;
    }
    const ok = acc.type === "崩坏3B服"
      ? await invoke<boolean>("confirm_bh3_bili", { account: acc, ticket: item.ticket })
      : await invoke<boolean>("confirm_login", {
          account: acc, gameId: item.gameId, ticket: item.ticket,
        });
    if (ok) {
      setFlowStatus(item.flow, { state: "success", text: "登录成功" });
      notify(`登录成功（${item.flowLabel}）：${item.game} ${acc.name}`, "success");
    } else {
      failFlow(item.flow, "扫码二次确认失败");
    }
  } catch (e) {
    failFlow(item.flow, String(e));
  }
}
async function kuroSmsConfirm() {
  const st = kuroSmsState.value;
  const acc = config.value.account.find((a) => a.uid === st?.uid);
  if (!acc || !st) return;
  try {
    const [code, msg] = await invoke<[number, string]>("confirm_kuro", {
      account: acc, ticket: st.ticket,
      autoLogin: config.value.auto_login, smsCode: kuroSmsCode.value,
    });
    kuroSmsState.value = null;
    kuroSmsCode.value = "";
    if (code === 200) {
      if (st.row) st.row.status = { state: "success", text: "登录成功" };
      notify(`登录成功（${st.flowLabel}）：鸣潮 ${acc.name}`, "success");
    } else {
      if (st.row) st.row.status = { state: "failed", text: "扫码失败" };
      notify(`${st.flowLabel}确认失败：${msg || code}`, "error");
    }
  } catch (e) { notify(String(e), "error"); }
}
function cancelConfirm() {
  const item = confirmQueue.value.shift();
  if (item) setFlowStatus(item.flow, { state: "idle", text: "未开始" });
}
async function acceptConfirm() {
  const item = confirmQueue.value.shift();
  if (item) await doConfirm(item);
}

// ---------- 日志页 ----------
const logText = ref("");
async function refreshLog() {
  logText.value = await invoke<string>("read_log").catch(() => "");
}
async function clearLog() {
  await invoke("clear_log").catch(() => {});
  await refreshLog();
  notify("日志已清空", "info");
}

// ---------- 配置 ----------
function logEvent(msg: string) {
  invoke("log_event", { msg }).catch(() => {});
}
async function save() {
  config.value.num = config.value.account.length;
  config.value.live_rows = rows.value.map((r) => ({
    url: r.url, account_key: r.accountKey,
  }));
  await invoke("save_config", { cfg: config.value }).catch(() => {});
}
async function load() {
  const cfg = await invoke<AppConfig>("get_config");
  config.value = { ...config.value, ...cfg };
  rows.value = (config.value.live_rows.length
    ? config.value.live_rows.map((r) => newRow(r))
    : [newRow()]);
  if (config.value.pin_top) invoke("set_always_on_top", { on: true }).catch(() => {});
}
function onPinChange(on: boolean) {
  config.value.pin_top = on;
  invoke("set_always_on_top", { on }).catch(() => {});
  logEvent(`窗口置顶=${on}`);
  save();
}

onMounted(async () => {
  await load();
  await listen<QrFound>("qr-found", (event) => { onQrFound(event.payload); });
  await listen<{ flow: string }>("live-stopped", (event) => {
    const row = rows.value.find((r) => String(r.id) === event.payload.flow);
    if (row && row.status.state === "running") {
      row.status = { state: "failed", text: "拉流中断" };
      notify(`第${rowNo(row)}行直播流已中断`, "warning");
    }
  });
});
</script>

<template>
  <NConfigProvider :theme="theme">
    <NGlobalStyle />
    <div class="page">
      <!-- 抽屉菜单 -->
      <nav class="drawer" :class="{ open: drawerOpen }" :style="{ background: theme ? '#18181c' : '#fff' }">
        <div class="mi" :class="{ on: page === 'main' }" @click="go('main')">主界面</div>
        <div class="mi" :class="{ on: page === 'acct' }" @click="go('acct')">账号管理</div>
        <div class="mi" @click="settingsOpen = !settingsOpen">
          设置 <span>{{ settingsOpen ? "▾" : "▸" }}</span>
        </div>
        <template v-if="settingsOpen">
          <div class="mi sub" :class="{ on: page === 'general' }" @click="go('general')">通用</div>
          <div class="mi sub" :class="{ on: page === 'douyin' }" @click="go('douyin')">抖音</div>
          <div class="mi sub" :class="{ on: page === 'bili' }" @click="go('bili')">B站</div>
        </template>
      </nav>
      <div v-if="drawerOpen" class="scrim" @click="drawerOpen = false" />

      <header class="topbar">
        <span class="top-left">
          <button class="icon-btn" title="菜单" @click="drawerOpen = !drawerOpen">☰</button>
          <button class="icon-btn" title="回主界面" @click="go('main')">⌂</button>
        </span>
        <span class="top-right">
          <span>深色<NSwitch v-model:value="darkSwitch" size="small" class="sw" /></span>
          <span>置顶<NSwitch :value="config.pin_top" size="small" class="sw" @update:value="onPinChange" /></span>
          <a href="#" class="log-link" @click.prevent="toggleLog">日志</a>
        </span>
      </header>

      <!-- 主界面 -->
      <section v-if="page === 'main'">
        <NCard title="屏幕扫码" size="small" class="card">
          <div class="row">
            <NSelect v-model:value="screenAccountKey" :options="screenOptions"
              style="width: 240px" :disabled="screenStatus.state === 'running'" />
            <NButton :type="screenStatus.state === 'running' ? 'warning' : 'primary'"
              @click="toggleScreen">
              {{ screenStatus.state === "running" ? "停止屏幕扫码" : "开启屏幕扫码" }}
            </NButton>
            <span :class="'st-' + screenStatus.state" :title="screenStatus.text">
              {{ screenStatus.text }}
            </span>
          </div>
        </NCard>

        <NCard size="small" class="card">
          <template #header>直播识别</template>
          <template #header-extra>
            <NSpace>
              <NButton v-if="deleteMode" size="small" @click="cancelDeleteMode">取消</NButton>
              <NButton size="small" :type="deleteMode ? 'error' : 'default'" @click="clickDeleteRows">
                {{ deleteMode ? "删所选" : "删行" }}
              </NButton>
            </NSpace>
          </template>
          <table class="live-table">
            <colgroup>
              <col v-if="deleteMode" style="width: 30px" />
              <col style="width: 38px" /><col style="width: 66px" /><col />
              <col style="width: 132px" /><col style="width: 76px" />
              <col style="width: 132px" /><col style="width: 60px" />
            </colgroup>
            <thead>
              <tr>
                <th v-if="deleteMode"></th>
                <th title="行号">行号</th><th title="直播类型">直播类型</th>
                <th title="直播地址">直播地址</th><th title="账号">账号</th>
                <th title="类型">类型</th><th title="监控状态">监控状态</th>
                <th title="操作">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in rows" :key="row.id">
                <td v-if="deleteMode">
                  <NCheckbox :checked="checkedRows.has(row.id)"
                    @update:checked="(v: boolean) => toggleChecked(row, v)" />
                </td>
                <td :title="String(i + 1)">{{ i + 1 }}</td>
                <td :title="platformLabel(row.url)">{{ platformLabel(row.url) }}</td>
                <td :title="row.url">
                  <NInput v-model:value="row.url" size="small"
                    placeholder="粘贴直播间地址" clearable
                    :disabled="row.status.state === 'running'"
                    @update:value="onRowUrlInput(row)" />
                </td>
                <td :title="accountByKey(row.accountKey)?.name ?? '不选'">
                  <NSelect v-model:value="row.accountKey" size="small"
                    :options="accountOptions" placeholder="不选" clearable
                    :disabled="row.status.state === 'running'"
                    @update:value="saveRows" />
                </td>
                <td :title="rowTypeLabel(row)">{{ rowTypeLabel(row) }}</td>
                <td :class="'st-' + row.status.state" :title="row.status.text">
                  {{ row.status.text }}
                </td>
                <td>
                  <NButton size="small"
                    :type="row.status.state === 'running' ? 'warning' : 'primary'"
                    @click="toggleRow(row)">
                    {{ row.status.state === "running" ? "停止" : "开启" }}
                  </NButton>
                </td>
              </tr>
            </tbody>
          </table>
          <div style="margin-top: 11px">
            <NButton size="small" @click="addRow">+ 添加直播行</NButton>
          </div>
        </NCard>
      </section>

      <!-- 账号管理 -->
      <section v-else-if="page === 'acct'">
        <NCard title="账号管理" size="small" class="card">
          <template #header-extra>
            <NSpace>
              <NButton size="small" type="primary" @click="openAdd">添加账号</NButton>
              <NButton size="small" @click="showTransfer = true">导入 / 导出</NButton>
            </NSpace>
          </template>
          <table class="live-table">
            <colgroup>
              <col style="width: 38px" /><col /><col style="width: 92px" />
              <col style="width: 230px" /><col style="width: 130px" /><col style="width: 150px" />
            </colgroup>
            <thead>
              <tr><th>#</th><th>账号</th><th>类型</th><th>默认账号（按游戏）</th><th>备注</th><th>操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="(acc, i) in config.account" :key="accountKey(acc)">
                <td>{{ i + 1 }}</td>
                <td :title="`${acc.name} · UID ${acc.uid}`">{{ acc.name || acc.uid }}</td>
                <td :title="acc.type">
                  <NTag size="small" round
                    :type="acc.type === '崩坏3B服' ? 'warning' : 'success'">{{ acc.type }}</NTag>
                </td>
                <td>
                  <span class="default-chips">
                    <button v-for="g in gamesForAccount(acc)" :key="g.label"
                      class="chip" :class="{ on: isDefault(acc, g.label) }"
                      :title="`设为${g.label}默认账号`"
                      @click="toggleDefault(acc, g.label)">{{ g.label }}</button>
                  </span>
                </td>
                <td :title="acc.note">
                  <NInput v-model:value="acc.note" size="small" placeholder="备注" @change="save" />
                </td>
                <td>
                  <NSpace :size="4">
                    <NButton size="tiny" @click="copyCookie(acc)">复制Cookie</NButton>
                    <NButton size="tiny" type="error" ghost @click="deleteAccount(acc)">删除</NButton>
                  </NSpace>
                </td>
              </tr>
              <tr v-if="config.account.length === 0">
                <td colspan="6" class="hint">还没有账号，点击右上角添加</td>
              </tr>
            </tbody>
          </table>
          <div class="hint">默认账号按游戏分，每游戏只能选一个；点亮即为该游戏默认，再点取消。</div>
        </NCard>
      </section>

      <!-- 设置 · 通用 -->
      <section v-else-if="page === 'general'">
        <NCard title="设置 · 通用" size="small" class="card">
          <div class="fitem">
            <span>自动确认登录
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                识别后自动确认；屏幕上别人的码也会登录你的账号。</NPopover>
            </span>
            <NSwitch v-model:value="config.auto_login" @update:value="save" />
          </div>
          <div class="fitem">
            <span>屏幕识别间隔
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                最低 10ms。越小越快，CPU 占用越高；日常建议 100~500。</NPopover>
            </span>
            <span>
              <NInputNumber v-model:value="config.screen_scan_interval_ms"
                :min="10" :max="5000" :step="10" style="width: 110px"
                @update:value="save" /> 毫秒
            </span>
          </div>
          <div class="fitem">
            <span>直播识别帧率
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                最高 30fps。越高采样等待越短，CPU 占用近似线性升高；建议 5~10。</NPopover>
            </span>
            <span>
              <NInputNumber v-model:value="config.live_scan_fps"
                :min="1" :max="30" :step="1" style="width: 110px"
                @update:value="save" /> fps
            </span>
          </div>
          <div class="fitem">
            <span>记住窗口大小和位置
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                下次启动恢复上次调整的窗口大小和位置。</NPopover>
            </span>
            <NSwitch v-model:value="config.remember_window" @update:value="save" />
          </div>
          <div class="fitem">
            <span>日志开关
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                记录每个事件到 exe 同目录 mhy-scanner.log。</NPopover>
            </span>
            <NSwitch v-model:value="config.log_enabled" @update:value="save" />
          </div>
        </NCard>
      </section>

      <!-- 设置 · 抖音 -->
      <section v-else-if="page === 'douyin'">
        <NCard title="设置 · 抖音" size="small" class="card">
          <div class="fitem">
            <span>Cookie
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                可选。接口被风控时填自己的抖音 Cookie，仅存本地。</NPopover>
            </span>
            <NInput v-model:value="config.douyin_cookie" type="password"
              show-password-on="click" placeholder="可选" style="width: 280px"
              @change="save" />
          </div>
        </NCard>
      </section>

      <!-- 设置 · B站 -->
      <section v-else-if="page === 'bili'">
        <NCard title="设置 · B站" size="small" class="card">
          <div class="fitem">
            <span>B服 dispatch
              <NPopover trigger="hover" :width="220"><template #trigger><span class="q">?</span></template>
                自备 dispatch，填了就不请求 v6qbb。</NPopover>
            </span>
            <NInput v-model:value="config.bh3_dispatch" placeholder="可选"
              style="width: 280px" @change="save" />
          </div>
          <div class="fitem">
            <span>允许请求 v6qbb 获取 dispatch</span>
            <NSwitch v-model:value="config.allow_v6qbb_dispatch" @update:value="save" />
          </div>
        </NCard>
      </section>

      <!-- 日志 -->
      <section v-else-if="page === 'log'">
        <NCard title="日志" size="small" class="card">
          <template #header-extra>
            <NSpace>
              <NButton size="small" @click="refreshLog">刷新</NButton>
              <NButton size="small" @click="invoke('open_log')">打开日志文件</NButton>
              <NButton size="small" @click="clearLog">清空</NButton>
            </NSpace>
          </template>
          <pre class="logbox">{{ logText || "（暂无日志）" }}</pre>
        </NCard>
      </section>

      <!-- 添加账号 -->
      <NModal v-model:show="showAdd" preset="card" title="添加账号"
        style="width: 460px" :mask-closable="false">
        <div class="fitem">
          <span>类型</span>
          <NSelect v-model:value="addType" :options="addTypeOptions" style="width: 240px" />
        </div>
        <div class="fitem">
          <span>方式</span>
          <NSelect v-model:value="addMethod" :options="methodOptions"
            :disabled="methodOptions.length === 1" style="width: 240px" />
        </div>
        <div v-if="addMethod === 'qr'" class="qr-box">
          <img v-if="qrImage" :src="qrImage" alt="登录二维码" class="qr-img" />
          <NText v-else depth="3">正在生成二维码…</NText>
          <NText depth="3">打开米游社 APP，扫一扫登录</NText>
          <NButton size="small" @click="startQrLogin">刷新二维码</NButton>
        </div>
        <NSpace v-else-if="addMethod === 'cookie'" vertical style="margin-top: 12px">
          <NInput v-model:value="cookieText" type="textarea" :rows="4"
            placeholder="粘贴包含 stoken / mid / stuid 的 Cookie…" />
          <NButton type="primary" block @click="cookieLogin">登录</NButton>
        </NSpace>
        <NSpace v-else-if="addMethod === 'pwd'" vertical style="margin-top: 12px">
          <NInput v-model:value="biliAccount" placeholder="B站账号" />
          <NInput v-model:value="biliPwd" type="password" show-password-on="click"
            placeholder="B站密码（RSA 加密传输）" @keyup.enter="biliLogin()" />
          <NButton type="primary" block @click="biliLogin()">登录</NButton>
        </NSpace>
        <NSpace v-else-if="addMethod === 'kuro-sms'" vertical style="margin-top: 12px">
          <NInputGroup>
            <NInput v-model:value="kuroMobile" placeholder="库街区手机号" maxlength="11" />
            <NButton @click="kuroSmsSend">发送验证码</NButton>
          </NInputGroup>
          <NInput v-model:value="kuroCode" placeholder="收到的验证码" />
          <NButton type="primary" block @click="kuroLogin">登录</NButton>
        </NSpace>
        <NSpace v-else vertical style="margin-top: 12px">
          <NInputGroup>
            <NInput v-model:value="mobile" placeholder="+86 手机号码" maxlength="11" />
            <NButton @click="smsSend">发送验证码</NButton>
          </NInputGroup>
          <NInput v-model:value="smsCode" placeholder="收到的验证码" />
          <NAlert type="warning" :bordered="false">
            短信确认登录接口原版已损坏，待逆向后启用，目前只能发码。
          </NAlert>
        </NSpace>
      </NModal>

      <!-- 导入 / 导出 -->
      <NModal v-model:show="showTransfer" preset="card" title="跨端导入 / 导出账号"
        style="width: 500px" :mask-closable="false">
        <div class="row" style="margin-bottom: 12px">
          <NButton size="small" :type="transferTab === 'export' ? 'primary' : 'default'"
            @click="transferTab = 'export'">导出到手机</NButton>
          <NButton size="small" :type="transferTab === 'import' ? 'primary' : 'default'"
            @click="transferTab = 'import'">从手机 / PC 导入</NButton>
        </div>
        <NSpace v-if="transferTab === 'export'" vertical>
          <NAlert type="info" :bordered="false">
            导出文件使用密码加密（AES-256-GCM），可在安卓版直接导入。
          </NAlert>
          <NInput v-model:value="exportPassword" type="password" show-password-on="click"
            placeholder="设置导出密码（至少 8 位）" />
          <NInput v-model:value="exportPassword2" type="password" show-password-on="click"
            placeholder="再次输入导出密码" @keyup.enter="exportAccounts" />
          <NButton type="primary" block :loading="transferBusy" @click="exportAccounts">
            导出加密备份
          </NButton>
        </NSpace>
        <NSpace v-else vertical>
          <label class="file-picker">
            <input type="file" accept=".mhyscanner,.json,application/json" @change="chooseImportFile" />
            <span>{{ importFileName || "选择 .mhyscanner 备份或 userinfo.json" }}</span>
          </label>
          <NInput v-model:value="importPassword" type="password" show-password-on="click"
            placeholder="备份密码（旧版明文配置可留空）" />
          <div class="fitem"><span>替换现有账号</span><NSwitch v-model:value="importReplace" /></div>
          <div class="fitem"><span>同时导入设置</span><NSwitch v-model:value="importSettings" /></div>
          <NText depth="3">默认合并：同类型、同 UID 的账号会更新令牌，其他账号保留。</NText>
          <NButton type="primary" block :loading="transferBusy" @click="importAccounts">
            开始导入
          </NButton>
        </NSpace>
      </NModal>

      <!-- 删行确认 -->
      <NModal v-model:show="showDeleteConfirm" preset="dialog" title="确认删除"
        positive-text="确认删除" negative-text="取消"
        @positive-click="confirmDeleteRows" @negative-click="showDeleteConfirm = false">
        <div>将删除以下 {{ rowsToDelete.length }} 行：</div>
        <div v-for="row in rowsToDelete" :key="row.id" class="del-line">
          第{{ rowNo(row) }}行：{{ row.url || "（空地址）" }}
        </div>
      </NModal>

      <!-- 手动确认登录 -->
      <NModal :show="confirmQueue.length > 0" preset="dialog" title="确认登录"
        positive-text="确认登录" negative-text="取消"
        @positive-click="acceptConfirm" @negative-click="cancelConfirm" @close="cancelConfirm">
        {{ confirmQueue[0]?.flowLabel }}识别到
        <NText strong>{{ confirmQueue[0]?.game }}</NText> 二维码，使用账号
        <NText strong>{{ confirmQueue[0]?.account.name }}</NText> 登录，确认吗？
      </NModal>

      <!-- 鸣潮短信验证 -->
      <NModal :show="!!kuroSmsState" preset="dialog" title="鸣潮短信验证"
        positive-text="确认登录" negative-text="取消"
        @positive-click="kuroSmsConfirm" @negative-click="kuroSmsState = null"
        @close="kuroSmsState = null">
        <NSpace vertical>
          <NText>库街区要求短信验证，验证码已发送到账号手机。</NText>
          <NInput v-model:value="kuroSmsCode" placeholder="短信验证码" />
        </NSpace>
      </NModal>
    </div>
  </NConfigProvider>
</template>

<style scoped>
.page {
  position: relative;
  max-width: 920px;
  margin: 0 auto;
  padding: 14px 16px 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-height: 100vh;
  box-sizing: border-box;
  overflow-x: hidden;
}
.topbar {
  display: flex; justify-content: space-between; align-items: center;
  position: relative; z-index: 30;
}
.top-left, .top-right { display: flex; align-items: center; gap: 8px; }
.top-right { gap: 14px; font-size: 13px; }
.sw { margin-left: 5px; vertical-align: -3px; }
.log-link { color: inherit; text-decoration: none; }
.icon-btn {
  cursor: pointer; border: 1px solid rgba(128,128,128,.35); border-radius: 8px;
  padding: 4px 11px; background: transparent; color: inherit; font-size: 14px;
}
.drawer {
  position: fixed; left: 0; top: 0; bottom: 0; width: 168px; z-index: 40;
  padding: 56px 10px 10px; transform: translateX(-105%);
  transition: transform .22s ease;
  border-right: 1px solid rgba(128,128,128,.25);
  box-shadow: 4px 0 16px rgba(0,0,0,.14);
}
.drawer.open { transform: translateX(0); }
.scrim { position: fixed; inset: 0; z-index: 35; }
.mi { padding: 8px 10px; border-radius: 8px; cursor: pointer; opacity: .75; }
.mi.on { background: rgba(128,128,128,.16); opacity: 1; font-weight: 600; }
.mi.sub { padding-left: 26px; font-size: 13px; }
.card { border-radius: 12px; }
.row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.hint { font-size: 12px; opacity: .6; margin-top: 9px; }
.live-table { width: 100%; table-layout: fixed; border-collapse: collapse; font-size: 13px; }
.live-table th, .live-table td {
  text-align: left; padding: 7px 5px; vertical-align: middle;
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 0;
  border-bottom: 1px solid rgba(128,128,128,.18);
}
.live-table th { opacity: .65; font-weight: 500; }
.st-idle { opacity: .6; }
.st-running { color: #2080f0; }
.st-success { color: #18a058; }
.st-failed { color: #d03050; }
.fitem {
  display: flex; justify-content: space-between; align-items: center; gap: 12px;
  padding: 10px 0; border-bottom: 1px solid rgba(128,128,128,.18);
}
.fitem:last-child { border-bottom: 0; }
.q {
  display: inline-block; width: 15px; height: 15px; line-height: 15px;
  text-align: center; border: 1px solid rgba(128,128,128,.45); border-radius: 50%;
  font-size: 11px; cursor: help; opacity: .7; margin-left: 4px;
}
.default-chips { display: inline-flex; gap: 4px; }
.chip {
  cursor: pointer; border: 1px solid rgba(128,128,128,.4); border-radius: 999px;
  padding: 2px 9px; background: transparent; color: inherit; font-size: 12px; opacity: .65;
}
.chip.on { background: #18a058; border-color: #18a058; color: #fff; opacity: 1; }
.logbox {
  background: #111; color: #c8e6c9; border-radius: 8px; padding: 10px;
  font-size: 11.5px; white-space: pre-wrap; word-break: break-all;
  max-height: 520px; overflow: auto; margin: 0;
}
.qr-box { display: flex; flex-direction: column; align-items: center; gap: 10px; padding: 14px 0 4px; }
.qr-img { width: 240px; height: 240px; border-radius: 8px; background: #fff; padding: 8px; }
.file-picker {
  display: block; padding: 12px; border: 1px dashed rgba(128,128,128,.45);
  border-radius: 8px; cursor: pointer; text-align: center;
}
.file-picker input { display: none; }
.del-line { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; margin-top: 4px; }
</style>
