# OpenCode Mobile Notify

一个最小的安卓应用：当 [OpenCode](https://opencode.ai) 的 AI 回答结束或 Shell 命令结束时，在手机上弹出通知；点通知直接打开 OpenCode 的网页端对话界面。

**在 GitHub Actions 里构建安装包**，本地只写代码、不编译。

## 功能

- 通过 SSE 监听 OpenCode 服务的 `/api/event` 事件流
- 回答结束时（`session.step.ended` 且 `finish == "stop"`，并确认会话不再运行）发通知
  - 通知**标题 = 对话标题**
  - 通知**正文 = 最终回答全文**（跳过思考过程与被折叠的工具调用，长文可下拉展开）
- **Shell 命令结束时**也发通知，标题为 `Shell已完成|对话标题`，正文含命令与退出码
- 点通知进入内置 WebView，自动带上 HTTP Basic 认证，直接打开该会话的网页端对话界面（App 在后台时也能直接拉起）
- 支持「气泡（Bubble）」提醒，以及一键跳转通知权限 / 电池白名单设置
- 支持只监听某个指定会话（留空则监听所有会话）

## 工作方式

```
OpenCode (Termux, http://127.0.0.1:49374)
        │  GET /api/event   (SSE, Basic 认证)
        ▼
App 前台的 ListenService
        │  回答结束 / shell.exited
        │  GET /api/session/<id>            → 对话标题
        │  GET /api/session/<id>/message    → 最终回答全文
        ▼
系统通知 ──点击──▶ WebActivity (WebView) ──▶ /server/<key>/session/<id>
```

不需要安装任何 OpenCode 插件，也不依赖公网回调。

OpenCode v2 网页端的会话路由是 `/server/<serverKey>/session/<id>`，其中 `serverKey` 是服务地址原文的 base64url 编码（UTF-8 字节、去掉 padding，`ServerKey.of`）。
例如 `http://127.0.0.1:49374` → `aHR0cDovLzEyNy4wLjAuMTo0OTM3NA`。若路由或网络异常，WebView 会自动退回首页。

## 配置

在 App 里填写：

| 项 | 说明 |
| --- | --- |
| 服务地址 | OpenCode 服务地址，默认 `http://127.0.0.1:49374`。可填局域网 IP，如 `http://192.168.1.10:49374` |
| 访问密码 | `~/.config/opencode/service.json` 里的 `password` |
| 会话 ID | 可选，留空 = 监听所有会话 |

服务端口可用 `opencode service status` 查看；若想让局域网内其它设备访问，可用 `opencode service set hostname 0.0.0.0`。

### 提醒与后台

App 首页底部提供四个开关/按钮：

- **回答以气泡提醒**：Android 11+ 走 `BubbleMetadata`（每个会话注册一个 dynamic shortcut）
- **把提醒升为横幅/气泡**：跳转系统通知设置，打开横幅、锁屏与「允许打扰」
- **关闭电池优化**：跳 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，避免后台 SSE 被系统杀掉（首次启动会主动询问一次）
- **打开通知类别设置**：直接跳到「回答完成通知」通道

> 若通知只出现在下拉栏而不是横幅，通常是系统记住了旧通道配置：在「通知类别设置」里把横幅、锁屏和气泡全部打开。

## 固定签名

Release APK 使用**固定密钥**签名，保证新版本能覆盖安装旧版本（否则 Android 会报 `package conflicts with existing signature`）。

密钥存放在仓库的 Variables 里（不是明文文件）：

| Variable | 内容 |
| --- | --- |
| `SIGNING_KEYSTORE_B64` | PKCS#12 keystore 的 base64 |
| `SIGNING_STORE_PASSWORD` | store 密码 |
| `SIGNING_KEY_ALIAS` | 别名 |
| `SIGNING_KEY_PASSWORD` | key 密码 |

CI 把它们还原成 `signing.properties` 交给 Gradle；没有这些变量时（fork / PR）自动退回 debug 签名，构建不会失败。

## 获取安装包

- 每次 push 到 `main`：在 Actions → Android CI → Artifacts 下载 `app-debug` / `app-release`。
- 打 tag（如 `v0.4.3`）：自动创建 GitHub Release 并附上 APK。

国内网络可加镜像前缀下载 Release，例如：
`https://gh-proxy.com/https://github.com/jason081112/opencode-mobile-notify/releases/download/v0.4.3/app-release.apk`

## 限制

- Android 13+ 需授予通知权限；App 会申请。
- 保持监听需要 App 的前台服务常驻，可能被系统电池优化杀掉；请使用上面的「关闭电池优化」。
- 通知横幅依赖「回答完成通知」通道的优先级（HIGH）。
- 气泡需要 Android 11+ 且系统设置里允许该应用显示气泡。
- 明文 HTTP 已在 manifest 中允许（本地/局域网部署）。

## 更新记录

- **v0.4.5**：为旧 WebView 内核（Chrome 114，如 com.huawei.webview）补充 `AbortSignal.any` / `Map.groupBy` / `Object.groupBy` / `Promise.withResolvers` / `URL.canParse` polyfill，修复打开 OpenCode 2.4.4 网页端报 `TypeError: AbortSignal.any is not a function` 导致会话打不开的问题。
- **v0.4.4**：WebActivity 恢复 WebChromeClient（支持 JS 对话框、相机扫码权限申请与 console 日志）；Basic auth 仅在访问配置主机时发送；loopback 配对链接留在 WebView 内打开；启动时写入 OpenCode 前端 server store（localStorage `opencode.global.dat:server`），跳过 "Connect to a server" 页面直达聊天；主界面新增「导出调试信息」按钮（复制版本/配置/设备/WebView/崩溃与 console 日志到剪贴板，自动脱敏密码）。
- **v0.4.3**：修复点击通知打开会话时报 `host-apis` 错误：会话深链 `serverKey` 改为 OpenCode 2.4.4 前端使用的 base64url(URL)（之前 FNV-1a base36 会导致 `Invalid server route`）。
- **v0.4.2**：WebView 外链改为交由系统浏览器打开，同源链接正常由 WebView 处理；错误回退仅在必要时触发，避免整页重载/路由重置引起的 `host-apis` 报错。
- **v0.4.1**：请求 `/api/session/{id}/message` 显式带 `?order=desc` 确保最新消息在前；移除 v2 不存在的 `session.changed` 事件（保留 `session.updated` 兼容旧版）；`.gitignore` 补充忽略 `__pycache__`/keystore 等。
- **v0.4.0**：通知读取最新 assistant 消息（倒序数组从头部扫描，修正通知错位）；按 execution 事件判断会话结束（兼容旧 step.ended/idle）；按消息 ID 去重（替代 3 秒节流）；对话标题缓存失效后重新获取；PARTIAL_WAKE_LOCK 保活 + SSE 读超时主动重连 + 定时兜底轮询 `/api/session/active`；启动时检查通知权限/渠道并提示；前台通知显示连接状态。
- **v0.3.0**：通知标题改为对话标题；正文改为最终回答全文；新增 Shell 完成通知；新增气泡提醒与电池白名单入口；修复网页端 `host-apis` opener 报错；Release APK 改为固定密钥签名。
- **v0.2.1**：修复网页路由，改用 `/server/<serverKey>/session/<id>` 深链。
- **v0.2.0**：修复 App 在后台时点击通知无法打开网页端的问题；通知正文改为回答摘要。
- **v0.1.0**：首个版本。

## 许可证

MIT
