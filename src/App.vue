<script setup lang="ts">
import { computed, h, onMounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import QRCode from "qrcode";
import {
  NAlert, NButton, NCard, NCollapse, NCollapseItem, NConfigProvider,
  NDataTable, NDivider, NForm, NFormItem, NGrid, NGridItem, NInput, NInputNumber,
  NGlobalStyle, NInputGroup, NModal, NPopover, NSelect, NSpace, NSwitch, NTabPane,
  NTabs, NTag, NText, darkTheme, useOsTheme, type DataTableColumns,
} from "naive-ui";
import { runGeetest, runGeetest4 } from "./geetest";

interface Account {
  uid: string; name: string; type: string; note: string;
  access_key: string; mid: string;
}
interface AppConfig {
  auto_exit: boolean; auto_login: boolean; auto_start: boolean;
  account: Account[]; last_account: number; num: number;
  allow_v6qbb_dispatch: boolean; bh3_dispatch: string; douyin_cookie: string; screen_scan_interval_ms: number; live_scan_fps: number;
}

const osTheme = useOsTheme();
const themeMode = ref<"system" | "dark" | "light">("system");
const theme = computed(() =>
  themeMode.value === "dark" || (themeMode.value === "system" && osTheme.value === "dark")
    ? darkTheme
    : null);
const themeOptions = [
  { label: "跟随系统", value: "system" },
  { label: "深色", value: "dark" },
  { label: "浅色", value: "light" },
];

const config = ref<AppConfig>({
  auto_exit: false, auto_login: true, auto_start: false,
  account: [], last_account: 0, num: 0,
  allow_v6qbb_dispatch: false, bh3_dispatch: "", douyin_cookie: "", screen_scan_interval_ms: 200, live_scan_fps: 5,
});
const platform = ref<"douyin" | "bilibili">("douyin");
const platformOptions = [
  { label: "抖音直播", value: "douyin" },
  { label: "Bilibili 直播", value: "bilibili" },
];
const roomId = ref("");
const biliAccount = ref("");
const biliPwd = ref("");
const mobile = ref("");
const kuroMobile = ref("");
const kuroCode = ref("");
const kuroSmsState = ref<{ ticket: string; uid: string } | null>(null);
const kuroSmsCode = ref("");
const smsCode = ref("");
const selected = ref(-1);
const screenScanning = ref(false);
const liveScanning = ref(false);
const scanning = computed(() => screenScanning.value || liveScanning.value);
const showAdd = ref(false);
const addTab = ref<"qr" | "cookie" | "bili" | "sms">("qr");
const cookieText = ref("");
const qrImage = ref("");
const status = ref("");
const statusType = ref<"info" | "success" | "warning" | "error">("info");
const confirmState = ref<{ game: string; gameId: number; ticket: string; occupied?: boolean; occupyError?: string } | null>(null);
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

const selectedAccount = computed(() =>
  selected.value >= 0 ? config.value.account[selected.value] : null);

function setStatus(msg: string, type: typeof statusType.value = "info") {
  status.value = msg;
  statusType.value = type;
}

const columns: DataTableColumns<Account> = [
  { title: "#", key: "index", width: 44, render: (_row, i) => i + 1 },
  { title: "UID", key: "uid", width: 120 },
  { title: "用户名", key: "name" },
  {
    title: "类型", key: "type", width: 110,
    render: (row) => h(NTag, {
      size: "small", round: true,
      type: row.type === "崩坏3B服" ? "warning" : "success",
    }, { default: () => row.type }),
  },
  {
    title: "备注", key: "note", width: 150,
    render: (row) => h(NInput, {
      value: row.note, size: "small", placeholder: "备注",
      "onUpdate:value": (v: string) => { row.note = v; },
      onChange: () => save(),
    }),
  },
];

function rowProps(_row: Account, index: number) {
  return {
    style: "cursor: pointer;",
    class: index === selected.value ? "row-selected" : "",
    onClick: () => { selected.value = index; },
  };
}

async function load() {
  config.value = await invoke<AppConfig>("get_config");
  if (config.value.auto_start && config.value.last_account > 0) {
    selected.value = config.value.last_account - 1;
    startScan();
  }
}
function logEvent(msg: string) {
  invoke("log_event", { msg }).catch(() => {});
}

async function save() {
  config.value.num = config.value.account.length;
  await invoke("save_config", { cfg: config.value });
}
function addAccount(acc: Account) {
  if (config.value.account.some((a) => a.uid === acc.uid && a.type === acc.type)) {
    setStatus("该账号已添加", "warning");
    return;
  }
  config.value.account.push(acc);
  selected.value = config.value.account.length - 1;
  save();
  showAdd.value = false;
  setStatus("添加成功", "success");
}
async function exportAccounts() {
  if (exportPassword.value.length < 8) {
    setStatus("导出密码至少需要 8 个字符", "warning");
    return;
  }
  if (exportPassword.value !== exportPassword2.value) {
    setStatus("两次输入的导出密码不一致", "warning");
    return;
  }
  transferBusy.value = true;
  try {
    const content = await invoke<string>("export_accounts", {
      password: exportPassword.value,
    });
    const blob = new Blob([content], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    const date = new Date().toISOString().slice(0, 10);
    a.href = url;
    a.download = `mhy-scanner-accounts-${date}.mhyscanner`;
    a.click();
    URL.revokeObjectURL(url);
    exportPassword.value = "";
    exportPassword2.value = "";
    showTransfer.value = false;
    setStatus("账号已导出，请妥善保管文件和密码", "success");
    logEvent("导出跨端账号备份");
  } catch (e) {
    setStatus(String(e), "error");
  } finally {
    transferBusy.value = false;
  }
}
async function chooseImportFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  importFileName.value = file.name;
  importContent.value = await file.text();
}
async function importAccounts() {
  if (!importContent.value) {
    setStatus("请先选择备份或 PC 配置文件", "warning");
    return;
  }
  transferBusy.value = true;
  try {
    const [added, updated, cfg] = await invoke<[number, number, AppConfig]>(
      "import_accounts",
      {
        content: importContent.value,
        password: importPassword.value,
        replace: importReplace.value,
        importSettings: importSettings.value,
      },
    );
    config.value = cfg;
    selected.value = cfg.last_account > 0 ? cfg.last_account - 1 : -1;
    importPassword.value = "";
    importContent.value = "";
    importFileName.value = "";
    showTransfer.value = false;
    setStatus(`导入完成：新增 ${added} 个，更新 ${updated} 个`, "success");
    logEvent(`导入跨端账号备份 added=${added} updated=${updated}`);
  } catch (e) {
    setStatus(String(e), "error");
  } finally {
    transferBusy.value = false;
  }
}

async function startQrLogin() {
  qrImage.value = "";
  const [ticket, url] = await invoke<[string, string]>("create_qr_login");
  qrImage.value = await QRCode.toDataURL(url, { width: 240, margin: 1 });
  const timer = setInterval(async () => {
    if (!showAdd.value) { clearInterval(timer); return; }
    const acc = await invoke<Account | null>("poll_qr_login", { ticket });
    if (acc) {
      clearInterval(timer);
      addAccount(acc);
    }
  }, 1000);
}
async function cookieLogin() {
  try {
    addAccount(await invoke<Account>("cookie_login", { cookie: cookieText.value }));
  } catch (e) {
    setStatus(String(e), "error");
  }
}
async function startScan() {
  if (selected.value < 0) { setStatus("没有选择任何账号", "warning"); return; }
  screenScanning.value = true;
  setStatus("正在监视屏幕，等待游戏二维码出现…");
  await invoke("start_screen_scan");
}
async function stopScreen() {
  screenScanning.value = false;
  setStatus("已停止屏幕监视");
  await invoke("stop_screen_scan");
}
async function stopLive() {
  liveScanning.value = false;
  setStatus("已停止直播监视");
  await invoke("stop_live_scan");
}
async function startLive() {
  if (selected.value < 0) { setStatus("没有选择任何账号", "warning"); return; }
  if (!roomId.value.trim()) { setStatus("请输入直播间链接或 ID", "warning"); return; }
  liveScanning.value = true;
  setStatus("正在解析直播流…");
  try {
    await invoke("start_live_scan", { platform: platform.value, roomId: roomId.value });
    setStatus("正在监视直播间，等待游戏二维码出现…");
  } catch (e) {
    liveScanning.value = false;
    setStatus(String(e), "error");
  }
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
    setStatus(r.message || `B服登录失败 code=${r.code}`, "error");
  } catch (e) {
    setStatus(String(e), "error");
  }
}
async function smsSend() {
  const r = await invoke<any>("sms_send_code", { mobile: mobile.value, aigis: null });
  if (r.geetest) {
    const validate = await runGeetest(r.geetest.gt, r.geetest.challenge);
    const aigis = `${r.geetest.session_id};${btoa(JSON.stringify(validate))}`;
    await invoke("sms_send_code", { mobile: mobile.value, aigis });
  }
  setStatus("验证码已发送（确认登录接口待逆向，暂不可用）", "warning");
}
async function copyCookie() {
  const acc = selectedAccount.value;
  if (!acc || acc.type === "崩坏3B服") { setStatus("暂时不支持B服Cookie", "warning"); return; }
  await navigator.clipboard.writeText(
    `stoken=${acc.access_key}; stuid=${acc.uid}; mid=${acc.mid}`);
  setStatus("Cookie 已复制（注意剪贴板泄露风险）", "success");
}
function deleteSelected() {
  if (selected.value < 0) return;
  config.value.account.splice(selected.value, 1);
  selected.value = -1;
  save();
}
function setDefault() {
  if (selected.value < 0) return;
  config.value.last_account = selected.value + 1;
  save();
  setStatus("已设为默认账号", "success");
}

async function kuroSmsSend() {
  try {
    const validate = await runGeetest4("3f7e2d848ce0cb7e7d019d621e556ce2");
    await invoke("kuro_sms_send", {
      phone: kuroMobile.value,
      geetest: JSON.stringify(validate),
    });
    setStatus("验证码已发送", "success");
  } catch (e) {
    setStatus(String(e), "error");
  }
}
async function kuroLogin() {
  try {
    addAccount(await invoke<Account>("kuro_login", {
      phone: kuroMobile.value, code: kuroCode.value,
    }));
  } catch (e) {
    setStatus(String(e), "error");
  }
}

function accountForGame(gameId: number): Account | null {
  const types =
    gameId === 152 ? ["鸣潮官服"]
    : gameId === 1 ? ["官服", "崩坏3B服"]
    : ["官服"];
  const sel = selectedAccount.value;
  if (sel && types.includes(sel.type)) return sel;
  return config.value.account.find((a) => types.includes(a.type)) ?? null;
}

async function doConfirm() {
  const state = confirmState.value;
  confirmState.value = null;
  if (!state) return;
  const acc = accountForGame(state.gameId);
  if (!acc) {
    setStatus(`识别到${state.game}二维码，但没有对应的账号，请先添加`, "warning");
    return;
  }
  logEvent(`自动匹配账号 ${acc.name}（${acc.type}）登录${state.game}`);
  try {
    if (acc.type === "鸣潮官服" || state.gameId === 152) {
      const [code, msg] = await invoke<[number, string]>("confirm_kuro", {
        account: acc, ticket: state.ticket,
        autoLogin: config.value.auto_login, smsCode: "",
      });
      if (code === 200) {
        setStatus("鸣潮扫码成功!", "success");
        if (config.value.auto_exit) window.close();
      } else if (code === 2240) {
        await invoke("kuro_scan_sms", { account: acc }).catch(() => {});
        kuroSmsState.value = { ticket: state.ticket, uid: acc.uid };
        setStatus("需要短信验证码，已发送", "warning");
      } else {
        setStatus(`鸣潮扫码确认失败：${msg || code}`, "error");
      }
      return;
    }
    const ok = acc.type === "崩坏3B服"
      ? await invoke<boolean>("confirm_bh3_bili", { account: acc, ticket: state.ticket })
      : await invoke<boolean>("confirm_login", {
          account: acc, gameId: state.gameId, ticket: state.ticket,
        });
    setStatus(ok ? "扫码成功!" : "扫码二次确认失败!", ok ? "success" : "error");
    if (ok && config.value.auto_exit) window.close();
  } catch (e) {
    setStatus(String(e), "error");
  }
}

async function kuroSmsConfirm() {
  const acc = config.value.account.find(
    (a) => a.uid === kuroSmsState.value?.uid,
  );
  if (!acc || !kuroSmsState.value) return;
  try {
    const [code, msg] = await invoke<[number, string]>("confirm_kuro", {
      account: acc, ticket: kuroSmsState.value.ticket,
      autoLogin: config.value.auto_login, smsCode: kuroSmsCode.value,
    });
    kuroSmsState.value = null;
    setStatus(code === 200 ? "鸣潮扫码成功!" : `确认失败：${msg || code}`,
      code === 200 ? "success" : "error");
    if (code === 200 && config.value.auto_exit) window.close();
  } catch (e) {
    setStatus(String(e), "error");
  }
}

onMounted(async () => {
  await load();
  await listen<{ game: string; gameId: number; ticket: string; occupied?: boolean; occupyError?: string }>(
    "qr-found",
    async (event) => {
      screenScanning.value = false;
      liveScanning.value = false;
      invoke("stop_scan").catch(() => {});
      confirmState.value = event.payload;
      if (event.payload.occupyError) {
        setStatus(event.payload.occupyError, "error");
      } else if (event.payload.occupied) {
        setStatus(`已占用${event.payload.game}二维码，正在确认…`, "info");
      }
      if (config.value.auto_login) await doConfirm();
    },
  );
  await listen("live-stopped", () => {
    liveScanning.value = false;
    setStatus("直播流已中断或直播间未开播", "warning");
  });
});
</script>

<template>
  <NConfigProvider :theme="theme">
    <NGlobalStyle />
    <div class="page">
      <header class="header">
        <div>
          <h1>MHY 扫码器</h1>
          <NText depth="3">Tauri 安全改进版 · 令牌加密存储 · 无硬编码 Cookie</NText>
        </div>
        <NSpace align="center">
          <NSelect
            v-model:value="themeMode"
            :options="themeOptions"
            size="small"
            style="width: 110px"
          />
          <NButton size="small" @click="invoke('open_log')">日志</NButton>
          <NTag v-if="scanning" type="success" round>监视中</NTag>
          <NTag v-else round>待机</NTag>
        </NSpace>
      </header>

      <NAlert v-if="status" :type="statusType" :bordered="false" class="status">
        {{ status }}
      </NAlert>

      <NCard title="账号" size="small" class="card">
        <template #header-extra>
          <NSpace>
            <NButton size="small" type="primary" @click="logEvent('点击添加账号'); showAdd = true; startQrLogin()">
              添加账号
            </NButton>
            <NButton size="small" :disabled="selected < 0" @click="logEvent('点击设为默认'); setDefault()">
              设为默认
            </NButton>
            <NButton size="small" :disabled="selected < 0" @click="logEvent('点击复制Cookie'); copyCookie()">
              复制 Cookie
            </NButton>
            <NButton size="small" type="error" ghost :disabled="selected < 0" @click="logEvent('点击删除账号'); deleteSelected()">
              删除
            </NButton>
            <NButton size="small" @click="logEvent('点击导入导出账号'); showTransfer = true">
              导入 / 导出
            </NButton>
          </NSpace>
        </template>
        <NDataTable
          :columns="columns"
          :data="config.account"
          :row-props="rowProps"
          :bordered="false"
          size="small"
          :max-height="220"
        >
          <template #empty>还没有账号，点击右上角添加</template>
        </NDataTable>
        <div class="selected-line">
          当前选中：
          <NText strong>{{ selectedAccount ? selectedAccount.name : "未选中" }}</NText>
          <NText v-if="selectedAccount" depth="3">
            （{{ selectedAccount.type }} · UID {{ selectedAccount.uid }}）
          </NText>
        </div>
      </NCard>

      <NCard title="扫码监视" size="small" class="card">
        <NSpace vertical size="medium">
          <NSpace align="center">
            <NButton
              :type="screenScanning ? 'warning' : 'primary'"
              @click="logEvent(screenScanning ? '点击停止屏幕监视' : '点击监视屏幕'); screenScanning ? stopScreen() : startScan()"
            >
              {{ screenScanning ? "监视屏幕中，点击停止" : "监视屏幕" }}
            </NButton>
            <NText depth="3">识别主显示器上的游戏登录二维码</NText>
          </NSpace>
          <NDivider style="margin: 0" />
          <NInputGroup>
            <NSelect v-model:value="platform" :options="platformOptions" style="width: 150px" />
            <NInput v-model:value="roomId" placeholder="直播间链接或 ID" clearable />
            <NButton
              :type="liveScanning ? 'warning' : 'primary'"
              @click="logEvent(liveScanning ? '点击停止直播监视' : '点击监视直播间'); liveScanning ? stopLive() : startLive()"
            >
              {{ liveScanning ? "监视直播中，点击停止" : "监视直播间" }}
            </NButton>
          </NInputGroup>
        </NSpace>
      </NCard>

      <NCollapse>
        <NCollapseItem title="选项与安全设置" name="settings">
          <NSpace vertical size="medium">
            <NGrid :cols="2" :x-gap="56" :y-gap="16">
              <NGridItem>
                <NSpace align="center" justify="space-between" class="setting-item">
                  <span>自动确认
                    <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                      识别到二维码后自动确认登录，不再弹窗询问。开启后注意：屏幕上出现别人的二维码也会登录你的账号。</NPopover>
                  </span>
                  <NSwitch v-model:value="config.auto_login" @update:value="save" />
                </NSpace>
              </NGridItem>
              <NGridItem>
                <NSpace align="center" justify="space-between" class="setting-item">
                  <span>启动监视
                    <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                      程序启动时自动用默认账号开始监视屏幕。</NPopover>
                  </span>
                  <NSwitch v-model:value="config.auto_start" @update:value="save" />
                </NSpace>
              </NGridItem>
              <NGridItem>
                <NSpace align="center" justify="space-between" class="setting-item">
                  <span>成功退出
                    <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                      扫码登录成功后自动关闭程序。</NPopover>
                  </span>
                  <NSwitch v-model:value="config.auto_exit" @update:value="save" />
                </NSpace>
              </NGridItem>
              <NGridItem>
                <NSpace align="center" justify="space-between" class="setting-item">
                  <span>v6qbb 接口
                    <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                      允许请求 api.v6qbb.cloud 获取崩坏3 B服 dispatch。默认关闭；不填自备 dispatch 时，B服确认登录需要开启。</NPopover>
                  </span>
                  <NSwitch v-model:value="config.allow_v6qbb_dispatch" @update:value="save" />
                </NSpace>
              </NGridItem>
            </NGrid>
            <NForm label-placement="left" label-width="110" size="small">
              <NFormItem :show-feedback="false">
                <template #label>
                  抖音 Cookie
                  <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                    抖音监视失败（被风控）时，填浏览器里 live.douyin.com 的 Cookie。仅保存在本地配置中。</NPopover>
                </template>
                <NInput
                  v-model:value="config.douyin_cookie"
                  type="password"
                  show-password-on="click"
                  placeholder="可选"
                  @change="save"
                />
              </NFormItem>
              <NFormItem :show-feedback="false" style="margin-top: 12px">
                <template #label>
                  屏幕识别间隔
                  <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                    两次屏幕识别之间的间隔（毫秒），最低 10。越小采样等待越短，但截图+解码更频繁，CPU 占用明显升高；10~50 仅建议抢码时短时使用，日常建议 100~500。</NPopover>
                </template>
                <NInputNumber
                  v-model:value="config.screen_scan_interval_ms"
                  :min="10"
                  :max="5000"
                  :step="10"
                  @update:value="save"
                />
                <span style="margin-left: 8px">毫秒</span>
              </NFormItem>
              <NFormItem :show-feedback="false" style="margin-top: 12px">
                <template #label>
                  直播识别帧率
                  <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                    直播拉流后每秒抽取并识别的帧数，最高 30。越高采样等待越短（5fps 平均等 100ms，30fps 平均等 17ms），但每帧都要解码识别，CPU 占用随帧率近似线性升高；建议 5~10，抢热门直播间可短时开到 30。</NPopover>
                </template>
                <NInputNumber
                  v-model:value="config.live_scan_fps"
                  :min="1"
                  :max="30"
                  :step="1"
                  @update:value="save"
                />
                <span style="margin-left: 8px">fps</span>
              </NFormItem>
              <NFormItem :show-feedback="false" style="margin-top: 12px">
                <template #label>
                  B服 dispatch
                  <NPopover trigger="click"><template #trigger><NButton text size="tiny">?</NButton></template>
                    自备的崩坏3 B服 dispatch 字符串。填了就不会请求 v6qbb 接口。</NPopover>
                </template>
                <NInput
                  v-model:value="config.bh3_dispatch"
                  placeholder="可选"
                  @change="save"
                />
              </NFormItem>
            </NForm>
          </NSpace>
        </NCollapseItem>
      </NCollapse>

      <NModal
        v-model:show="showAdd"
        preset="card"
        title="添加账号"
        style="width: 520px"
        :mask-closable="false"
      >
        <NTabs v-model:value="addTab" type="line" animated>
          <NTabPane name="qr" tab="扫码登录">
            <div class="qr-box">
              <img v-if="qrImage" :src="qrImage" alt="登录二维码" class="qr-img" />
              <NText v-else depth="3">正在生成二维码…</NText>
              <NText depth="3">打开米游社 APP，扫一扫登录</NText>
              <NButton size="small" @click="logEvent('点击刷新二维码'); startQrLogin()">刷新二维码</NButton>
            </div>
          </NTabPane>
          <NTabPane name="cookie" tab="Cookie 登录">
            <NSpace vertical>
              <NInput
                v-model:value="cookieText"
                type="textarea"
                :rows="4"
                placeholder="在这里粘贴包含 stoken / mid / stuid 的 Cookie…"
              />
              <NButton type="primary" block @click="logEvent('点击Cookie登录'); cookieLogin()">登录</NButton>
            </NSpace>
          </NTabPane>
          <NTabPane name="bili" tab="Bilibili 崩坏3">
            <NSpace vertical>
              <NInput v-model:value="biliAccount" placeholder="B站账号" />
              <NInput
                v-model:value="biliPwd"
                type="password"
                show-password-on="click"
                placeholder="B站密码（RSA 加密传输）"
                @keyup.enter="biliLogin()"
              />
              <NButton type="primary" block @click="logEvent('点击B服登录'); biliLogin()">登录</NButton>
            </NSpace>
          </NTabPane>
          <NTabPane name="kuro" tab="鸣潮">
            <NSpace vertical>
              <NInputGroup>
                <NInput v-model:value="kuroMobile" placeholder="库街区手机号" maxlength="11" />
                <NButton @click="logEvent('点击鸣潮发送验证码'); kuroSmsSend()">发送验证码</NButton>
              </NInputGroup>
              <NInput v-model:value="kuroCode" placeholder="收到的验证码" />
              <NButton type="primary" block @click="logEvent('点击鸣潮登录'); kuroLogin()">登录</NButton>
            </NSpace>
          </NTabPane>
          <NTabPane name="sms" tab="短信登录">
            <NSpace vertical>
              <NInputGroup>
                <NInput v-model:value="mobile" placeholder="+86 手机号码" maxlength="11" />
                <NButton @click="logEvent('点击发送验证码'); smsSend()">发送验证码</NButton>
              </NInputGroup>
              <NInput v-model:value="smsCode" placeholder="收到的验证码" />
              <NAlert type="warning" :bordered="false">
                短信确认登录接口原版已损坏，待逆向后启用，目前只能发码。
              </NAlert>
            </NSpace>
          </NTabPane>
        </NTabs>
      </NModal>

      <NModal
        v-model:show="showTransfer"
        preset="card"
        title="跨端导入 / 导出账号"
        style="width: 540px"
        :mask-closable="false"
      >
        <NTabs v-model:value="transferTab" type="line" animated>
          <NTabPane name="export" tab="导出到手机">
            <NSpace vertical>
              <NAlert type="info" :bordered="false">
                导出文件使用密码加密（AES-256-GCM），可在安卓版直接导入。社区账号在新设备登录可能使旧设备失效，共享同一份登录信息可避免反复登录。
              </NAlert>
              <NInput
                v-model:value="exportPassword"
                type="password"
                show-password-on="click"
                placeholder="设置导出密码（至少 8 位）"
              />
              <NInput
                v-model:value="exportPassword2"
                type="password"
                show-password-on="click"
                placeholder="再次输入导出密码"
                @keyup.enter="exportAccounts"
              />
              <NButton type="primary" block :loading="transferBusy" @click="exportAccounts">
                导出加密备份
              </NButton>
            </NSpace>
          </NTabPane>
          <NTabPane name="import" tab="从手机 / PC 导入">
            <NSpace vertical>
              <label class="file-picker">
                <input type="file" accept=".mhyscanner,.json,application/json" @change="chooseImportFile" />
                <span>{{ importFileName || "选择 .mhyscanner 备份或 userinfo.json" }}</span>
              </label>
              <NInput
                v-model:value="importPassword"
                type="password"
                show-password-on="click"
                placeholder="备份密码（旧版明文配置可留空）"
              />
              <NSpace align="center" justify="space-between" class="setting-item">
                <span>替换现有账号</span>
                <NSwitch v-model:value="importReplace" />
              </NSpace>
              <NSpace align="center" justify="space-between" class="setting-item">
                <span>同时导入设置</span>
                <NSwitch v-model:value="importSettings" />
              </NSpace>
              <NText depth="3">
                默认合并：同类型、同 UID 的账号会更新令牌，其他账号保留。
              </NText>
              <NButton type="primary" block :loading="transferBusy" @click="importAccounts">
                开始导入
              </NButton>
            </NSpace>
          </NTabPane>
        </NTabs>
      </NModal>

      <NModal
        :show="!!kuroSmsState"
        preset="dialog"
        title="鸣潮短信验证"
        positive-text="确认登录"
        negative-text="取消"
        @positive-click="kuroSmsConfirm"
        @negative-click="kuroSmsState = null"
        @close="kuroSmsState = null"
      >
        <NSpace vertical>
          <NText>库街区要求短信验证，验证码已发送到账号手机。</NText>
          <NInput v-model:value="kuroSmsCode" placeholder="短信验证码" />
        </NSpace>
      </NModal>

      <NModal
        :show="!!confirmState && !config.auto_login"
        preset="dialog"
        title="确认登录"
        positive-text="确认登录"
        negative-text="取消"
        @positive-click="doConfirm"
        @negative-click="confirmState = null"
        @close="confirmState = null"
      >
        正在使用账号 <NText strong>{{ selectedAccount?.name }}</NText>
        登录 <NText strong>{{ confirmState?.game }}</NText>，确认吗？
      </NModal>
    </div>
  </NConfigProvider>
</template>

<style scoped>
.page {
  max-width: 860px;
  margin: 0 auto;
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-height: 100vh;
  box-sizing: border-box;
}
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.header h1 {
  margin: 0;
  font-size: 22px;
}
.card {
  border-radius: 12px;
}
.status {
  border-radius: 8px;
}
.setting-item {
  padding: 8px 12px;
  border: 1px solid rgba(128, 128, 128, 0.25);
  border-radius: 8px;
}
.file-picker {
  display: block;
  padding: 12px;
  border: 1px dashed rgba(128, 128, 128, 0.45);
  border-radius: 8px;
  cursor: pointer;
  text-align: center;
}
.file-picker input { display: none; }
.selected-line {
  margin-top: 10px;
}
.qr-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 12px 0;
}
.qr-img {
  width: 240px;
  height: 240px;
  border-radius: 8px;
  background: #fff;
  padding: 8px;
}
:deep(.row-selected td) {
  background: rgba(99, 226, 183, 0.14) !important;
}
</style>
