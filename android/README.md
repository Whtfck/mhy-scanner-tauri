# MHY Scanner Android

基于 PC 版同一套账号与确认逻辑的原生安卓版（Kotlin），支持 Android 12（API 31）及以上。

## 功能

- **悬浮窗屏幕识别**：通过系统 `MediaProjection` 授权采集屏幕，前台服务持续识别游戏登录二维码；悬浮窗显示监视状态，点击可停止屏幕/直播监视，长按停止全部。
- **直播识别**：支持抖音、Bilibili 直播链接/ID，也可从抖音/B站分享到本 App。分享文本会自动解析并开始监视。拉流使用内置 FLV 解析 + `MediaCodec` 硬解，不依赖 FFmpeg。
- **账号自动匹配**：鸣潮二维码使用鸣潮官服账号；崩坏3可使用官服或 B服；原神/星穹铁道/绝区零使用官服。默认账号类型匹配时优先使用默认账号。
- **确认逻辑**：官服 Panda scan + passport scan/confirm；崩坏3 B服 combo 登录/confirm；鸣潮 roleInfos + scanLogin，返回 2240 时发送短信并弹窗输入验证码。
- **添加账号**：米游社扫码、Cookie、崩坏3 B服账号密码、鸣潮库街区短信。注意在新设备重新登录社区账号可能使旧设备登录失效，共享登录信息优先使用导入。
- **跨端导入/导出**：与 PC 版共用 `.mhyscanner` 加密备份格式，也可导入旧版 PC `Config/userinfo.json`（明文令牌版本）。

## 权限说明

| 权限 | 用途 |
|---|---|
| 悬浮窗 `SYSTEM_ALERT_WINDOW` | 在游戏/直播 App 上显示监视状态和停止入口 |
| 屏幕采集 `MediaProjection` | 识别屏幕上的二维码；Android 要求每次启动监视时由系统弹窗授权，不能永久授权 |
| 通知 `POST_NOTIFICATIONS` | 前台服务状态、识别结果、确认提醒 |
| 前台服务 | 后台持续屏幕/直播识别 |
| 忽略电池优化（可选） | 降低直播监视被厂商系统杀掉的概率 |
| 网络 | 登录确认、直播分享解析与拉流 |

屏幕帧只在本机内存中识别，不上传。账号令牌使用 Android Keystore 的 AES-GCM 密钥加密后保存在 App 私有存储中；App 已关闭云备份和设备迁移备份。

## PC 与手机共享登录信息

社区账号在一处登录后，在另一处重新登录可能使旧登录失效。因此推荐：

1. 只在 PC 或手机一端完成社区登录。
2. 在已登录端点击“导入 / 导出”，设置至少 8 位导出密码，生成 `.mhyscanner` 文件。
3. 把文件传到另一端，导入并输入同一密码。
4. 默认合并导入：同类型、同 UID 的账号更新令牌，其他账号保留；也可以选择替换现有账号、是否同时导入设置。

备份格式：JSON 信封 + PBKDF2-HMAC-SHA256 派生密钥 + AES-256-GCM 加密。PC 端实现位于 `crates/mhy-core/src/backup.rs`，安卓端位于 `BackupCrypto.kt`。

旧版 PC `Config/userinfo.json` 如果是明文令牌，可直接导入安卓版；如果是新版 PC 的 `dpapi:` 令牌，只能在原 Windows 用户下解密，必须先在 PC 端导出 `.mhyscanner` 加密备份。

## 抖音分享

在抖音直播间点分享，选择“MHY 扫码器”即可。也可以复制分享文本后粘贴到 App 的直播输入框。解析顺序：

1. 提取分享文本中的短链接并跟随重定向。
2. 从最终 URL/页面中提取 `live_web_rid`、`web_rid`、`room_id` 等直播间标识。
3. 抓取直播页 HTML 提取 FLV 拉流地址；失败时再尝试抖音 enter 接口。
4. 内置 FLV 解析器把 AVC/HEVC 样本送入 `MediaCodec`，输出 YUV 帧后用 ZXing 识别。

如果抖音风控导致解析失败，可在“选项与安全设置 → 编辑抖音 Cookie / B服 dispatch”中填写自己浏览器里的抖音 Cookie。Cookie 只保存在本机加密设置中。

## 构建

需要 JDK 17、Android SDK 35、Gradle 8.9：

```bash
cd android
gradle :app:assembleDebug
```

Debug APK 输出：

```text
app/build/outputs/apk/debug/app-debug.apk
```

Release 构建需要配置自己的签名密钥；当前工程未内置签名信息。

## 已知限制

- 屏幕采集每次启动都要系统授权，这是 Android 12+ 的平台规则。
- 抖音/B站直播拉流延迟主要来自平台 CDN，识别速度无法消除源站延迟。
- 部分厂商系统会限制后台前台服务和悬浮窗，建议允许通知、悬浮窗并忽略电池优化。
- 米哈游短信登录确认接口在 PC 版仍未实现，安卓版未提供该入口；请使用扫码/Cookie 或跨端导入。
