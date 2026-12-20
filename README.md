# MHY Scanner (Tauri 重写脚手架)

用 Tauri 2 + Rust + Vue 3 重写 DSVVA/MHY_Scanner 的起步工程。
当前状态（安全改进版，持续重写中）：
- `crates/mhy-core` 核心逻辑已在 Linux 上 `cargo test` 通过（7 个测试：二维码解析、MD5/HMAC/DS/RSA）。
- Vue 前端 `npm run build` 通过。
- Tauri 壳层面向 Windows，尚待 Windows 实机编译/运行验证（屏幕捕获、DPAPI、WebView2 极验）。

## 架构

- `src/` Vue 3 前端：账号表格、添加账号（扫码/Cookie/B服/短信页签）、监视屏幕/直播、自动化选项、登录确认弹窗。
- `src-tauri/src/mhy_api.rs` 米哈游接口：stoken 校验、扫码登录创建/轮询、Panda scan、passport scan/confirm、昵称、短信发码、崩坏3 B服 combo 登录/确认。
- `src-tauri/src/bili_sdk.rs` B站游戏 SDK 登录（RSA 加密密码、MD5 签名、极验参数）。
- `src-tauri/src/live.rs` B站/抖音直播间状态与流地址解析。
- `src-tauri/src/scanner.rs` 二维码文本解析（游戏判断 + ticket 提取）、屏幕帧识别循环骨架。
- `src-tauri/src/config.rs` 配置读写（与原版字段兼容的 JSON）。
- `src-tauri/src/crypto.rs` MD5 / HMAC-SHA256 / RSA PKCS#1 v1.5 / DS 签名。
- `docs/外部网址清单.md` 原源码全部外部网址及功能标注。

## 与原版的刻意差异（安全改进，待确认）

1. 不在启动时请求 `api.v6qbb.cloud`；B服 dispatch 改为按需获取且可关闭。
2. 不硬编码抖音 Cookie；抖音接口改为无 Cookie 请求（可能需要用户自备 Cookie 才能稳定）。
3. B服设备标识随机生成，不共用同一套模拟器指纹。
4. 令牌存储预留 DPAPI/系统凭据库接口，不再默认明文（`config.rs` 中标注 TODO）。

## 已实现（安全改进版）

- [x] 官服扫码/Cookie 添加账号、stoken 校验、Panda scan + passport 确认
- [x] B服账号密码登录（随机设备标识）+ 极验（主 WebView 加载官方 JS）
- [x] B站/抖音直播流地址解析 + FFmpeg sidecar 拉流逐帧识别
- [x] 屏幕捕获识别骨架（xcap + bardecoder）
- [x] 令牌 DPAPI 加密存储（Windows），兼容原版明文配置迁移
- [x] v6qbb dispatch 默认关闭，可自备 dispatch 或显式开启
- [x] 不硬编码抖音 Cookie

## 待完成

- [ ] Windows 上 `cargo tauri dev` 编译与实机验证（xcap/bardecoder/DPAPI/极验）
- [ ] 二维码解码性能对比（bardecoder vs rxing，抢码低延迟）
- [ ] 短信登录确认流程（原版已损坏，需重新逆向）
- [ ] 单实例、托盘、自动退出等细节；FFmpeg 打包锁定版本+哈希
- [ ] 抖音无 Cookie 接口实测（可能需用户自备 Cookie）

## 开发

```powershell
npm install
npm run tauri dev
```
