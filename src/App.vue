<script setup lang="ts">
import { onMounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import QRCode from "qrcode";
import { runGeetest } from "./geetest";

interface Account {
  uid: string; name: string; type: string; note: string;
  access_key: string; mid: string;
}
interface AppConfig {
  auto_exit: boolean; auto_login: boolean; auto_start: boolean;
  account: Account[]; last_account: number; num: number;
  allow_v6qbb_dispatch: boolean; bh3_dispatch: string; douyin_cookie: string;
}

const config = ref<AppConfig>({
  auto_exit: false, auto_login: false, auto_start: false,
  account: [], last_account: 0, num: 0,
  allow_v6qbb_dispatch: false, bh3_dispatch: "", douyin_cookie: "",
});
const platform = ref<"douyin" | "bilibili">("douyin");
const roomId = ref("");
const biliAccount = ref("");
const biliPwd = ref("");
const showPwd = ref(false);
const mobile = ref("");
const smsCode = ref("");
const selected = ref(-1);
const scanning = ref(false);
const showAdd = ref(false);
const addTab = ref<"qr" | "cookie" | "bili" | "sms">("qr");
const cookieText = ref("");
const qrImage = ref("");
const status = ref("");

async function load() {
  config.value = await invoke<AppConfig>("get_config");
  if (config.value.auto_start && config.value.last_account > 0) {
    selected.value = config.value.last_account - 1;
    startScan();
  }
}
async function save() {
  config.value.num = config.value.account.length;
  await invoke("save_config", { cfg: config.value });
}
function addAccount(acc: Account) {
  if (config.value.account.some((a) => a.uid === acc.uid)) {
    status.value = "该账号已添加";
    return;
  }
  config.value.account.push(acc);
  save();
  showAdd.value = false;
  status.value = "添加成功";
}
async function startQrLogin() {
  const [ticket, url] = await invoke<[string, string]>("create_qr_login");
  qrImage.value = await QRCode.toDataURL(url, { width: 240 });
  const timer = setInterval(async () => {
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
    status.value = String(e);
  }
}
async function startScan() {
  if (selected.value < 0) { status.value = "没有选择任何账号"; return; }
  scanning.value = true;
  await invoke("start_screen_scan");
}
async function stopScan() {
  scanning.value = false;
  await invoke("stop_scan");
}

async function startLive() {
  if (selected.value < 0) { status.value = "没有选择任何账号"; return; }
  scanning.value = true;
  try {
    await invoke("start_live_scan", { platform: platform.value, roomId: roomId.value });
  } catch (e) {
    scanning.value = false;
    status.value = String(e);
  }
}
async function biliLogin(geetest?: [string, string, string]) {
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
  status.value = r.message || `B服登录失败 code=${r.code}`;
}
async function smsSend() {
  const r = await invoke<any>("sms_send_code", { mobile: mobile.value, aigis: null });
  if (r.geetest) {
    const validate = await runGeetest(r.geetest.gt, r.geetest.challenge);
    const aigis = `${r.geetest.session_id};${btoa(JSON.stringify(validate))}`;
    await invoke("sms_send_code", { mobile: mobile.value, aigis });
  }
  status.value = "验证码已发送（确认登录接口待逆向，暂不可用）";
}
async function copyCookie() {
  const acc = config.value.account[selected.value];
  if (!acc || acc.type === "崩坏3B服") { status.value = "暂时不支持B服Cookie"; return; }
  await navigator.clipboard.writeText(
    `stoken=${acc.access_key}; stuid=${acc.uid}; mid=${acc.mid}`);
  status.value = "Cookie 已复制（注意剪贴板泄露风险）";
}

onMounted(async () => {
  await load();
  await listen<{ game: string; gameId: number; ticket: string }>(
    "qr-found",
    async (event) => {
      scanning.value = false;
      const acc = config.value.account[selected.value];
      const { game, gameId, ticket } = event.payload;
      if (!config.value.auto_login &&
          !confirm(`正在使用账号 ${acc.name}\n登录${game}\n确认登录？`)) return;
      try {
        const ok = acc.type === "崩坏3B服"
          ? await invoke<boolean>("confirm_bh3_bili", { account: acc, ticket })
          : await invoke<boolean>("confirm_login", { account: acc, gameId, ticket });
        status.value = ok ? "扫码成功!" : "扫码二次确认失败!";
        if (ok && config.value.auto_exit) window.close();
      } catch (e) {
        status.value = String(e);
      }
    },
  );
});
</script>

<template>
  <h3>MHY扫码器 (Tauri)</h3>
  <div>
    <button @click="showAdd = true">添加账号</button>
    <button @click="selected >= 0 && (config.last_account = selected + 1, save())">
      设为默认账号
    </button>
    <button v-if="selected >= 0"
      @click="config.account.splice(selected, 1); selected = -1; save()">
      删除账号
    </button>
  </div>

  <table>
    <thead>
      <tr><th>序号</th><th>UID</th><th>用户名</th><th>类型</th><th>备注</th></tr>
    </thead>
    <tbody>
      <tr v-for="(acc, i) in config.account" :key="acc.uid"
          :class="{ selected: i === selected }" @click="selected = i">
        <td>{{ i + 1 }}</td><td>{{ acc.uid }}</td><td>{{ acc.name }}</td>
        <td>{{ acc.type }}</td>
        <td><input v-model="acc.note" @change="save" /></td>
      </tr>
    </tbody>
  </table>

  <p>当前选中：{{ selected >= 0 ? config.account[selected].name : "未选中" }}</p>
  <button :class="{ active: scanning }" @click="scanning ? stopScan() : startScan()">
    {{ scanning ? "监视屏幕中" : "监视屏幕" }}
  </button>
  <select v-model="platform">
    <option value="douyin">抖音</option>
    <option value="bilibili">BiliBili</option>
  </select>
  <input v-model="roomId" placeholder="直播间链接或ID" inputmode="numeric" />
  <button :class="{ active: scanning }" @click="scanning ? stopScan() : startLive()">
    监视直播间
  </button>
  <button @click="copyCookie">复制Cookie</button>

  <div>
    <label><input type="checkbox" v-model="config.auto_login" @change="save" /> 自动二次确认</label>
    <label><input type="checkbox" v-model="config.auto_start" @change="save" /> 启动时自动监视屏幕</label>
    <label><input type="checkbox" v-model="config.auto_exit" @change="save" /> 扫码成功后自动退出</label>
  </div>
  <fieldset>
    <legend>安全设置</legend>
    <label>
      <input type="checkbox" v-model="config.allow_v6qbb_dispatch" @change="save" />
      允许请求 api.v6qbb.cloud 获取B服 dispatch（默认关）
    </label>
    <div>
      抖音 Cookie（抖音监视失败时填浏览器里 live.douyin.com 的 Cookie）：
      <input v-model="config.douyin_cookie" @change="save" size="40" />
    </div>
    <div>
      自备B服 dispatch：
      <input v-model="config.bh3_dispatch" @change="save" size="40" />
    </div>
  </fieldset>
  <p>{{ status }}</p>

  <div v-if="showAdd" class="dialog">
    <div>
      <button @click="addTab = 'sms'">短信登录</button>
      <button @click="addTab = 'qr'; startQrLogin()">扫码登录</button>
      <button @click="addTab = 'cookie'">Cookie登录</button>
      <button @click="addTab = 'bili'">Bilibili崩坏3登录</button>
      <button @click="showAdd = false">关闭</button>
    </div>
    <div v-if="addTab === 'qr'">
      <p>打开米游社APP，扫一扫登录</p>
      <img v-if="qrImage" :src="qrImage" alt="登录二维码" />
    </div>
    <div v-else-if="addTab === 'cookie'">
      <input v-model="cookieText" placeholder="在这里粘贴包含SToken的Cookie..." size="50" />
      <button @click="cookieLogin">登录</button>
    </div>
    <div v-else-if="addTab === 'bili'">
      <input v-model="biliAccount" placeholder="请输入账号..." />
      <input v-model="biliPwd" :type="showPwd ? 'text' : 'password'" placeholder="请输入密码..." />
      <label><input type="checkbox" v-model="showPwd" /> 显示密码</label>
      <button @click="biliLogin()">登录</button>
    </div>
    <div v-else>
      <span>+86</span>
      <input v-model="mobile" placeholder="请输入手机号码" maxlength="11" />
      <button @click="smsSend">发送</button>
      <input v-model="smsCode" placeholder="请输入收到的验证码" />
      <p>短信确认登录接口原版已损坏，待逆向后启用。</p>
    </div>
  </div>
</template>

<style scoped>
.dialog { border: 1px solid #888; padding: 12px; margin-top: 12px; }
</style>
