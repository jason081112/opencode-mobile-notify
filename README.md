# OpenCode Mobile Notify

一个最小的安卓应用：当 [OpenCode](https://opencode.ai) 的 AI 回答结束时，在手机上弹出通知；点通知直接打开 OpenCode 的网页端对话界面。

**在 GitHub Actions 里构建安装包**，本地只写代码、不编译。

## 功能

- 通过 SSE 监听 OpenCode 服务的 `/api/event` 事件流
- 当某轮回答真正结束（`session.step.ended` 且 `finish == "stop"`，并确认会话不再运行）时，发送本地通知
- 通知正文显示**回答内容摘要**（取该会话最后一条 AI 消息，最多 160 字，可下拉展开）
- 点通知进入内置 WebView，自动带上 HTTP Basic 认证，直接打开该会话的网页端对话界面（App 在后台时也能直接拉起）
- 支持只监听某个指定会话（留空则监听所有会话）

## 工作方式

```
OpenCode (Termux, http://127.0.0.1:49374)
        │  GET /api/event   (SSE, Basic 认证)
        ▼
App 前台的 ListenService
        │  session.step.ended (finish=stop) + 会话已空闲
        │  GET /api/session/<id>/message → 回答摘要
        ▼
系统通知 ──点击──▶ WebActivity (WebView) ──▶ /session/<id>
```

不需要安装任何 OpenCode 插件，也不依赖公网回调。

## 配置

在 App 里填写：

| 项 | 说明 |
| --- | --- |
| 服务地址 | OpenCode 服务地址，默认 `http://127.0.0.1:49374`。可填局域网 IP，如 `http://192.168.1.10:49374` |
| 访问密码 | `~/.config/opencode/service.json` 里的 `password` |
| 会话 ID | 可选，留空 = 监听所有会话 |

服务端口可用 `opencode service status` 查看；若想让局域网内其它设备访问，可用 `opencode service set hostname 0.0.0.0`。

## 获取安装包

- 每次 push 到 `main`：在 Actions → Android CI → Artifacts 下载 `app-debug` / `app-release`。
- 打 tag（如 `v0.1.0`）：自动创建 GitHub Release 并附上 APK。

## 自行构建（不要求在本地）

```
git tag v0.2.0 && git push origin v0.2.0
```

## 限制

- Android 13+ 需授予通知权限；App 会申请。
- 保持监听需要 App 的前台服务常驻，可能被系统电池优化杀掉；可在系统设置里允许后台运行。
- 通知横幅依赖「回答完成通知」通道的优先级（HIGH）。若系统记住了旧通道配置，请到系统设置 → 应用 → OpenCode Notify → 通知 手动确认横幅与声音已开启。
- 明文 HTTP 已在 manifest 中允许（本地/局域网部署）。

## 更新记录

- **v0.2.0**：修复 App 在后台时点击通知无法打开网页端的问题（PendingIntent 补 `FLAG_ACTIVITY_CLEAR_TASK`）；通知正文改为回答内容摘要。
- **v0.1.0**：首个版本。

## 许可证

MIT
