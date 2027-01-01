<p align="center">
  <img src="./assets/brand/lework-logo.svg" width="88" height="88" alt="Lework" />
</p>

<h1 align="center">Lework</h1>

<p align="center">
  跨平台多引擎 Coding Agent 控制台（支持 Claude Code、Codex、AGY、Pi、ACP）。<br/>
  <a href="./README.md">English</a> | <strong>简体中文</strong> | <a href="./CHANGELOG.zh-CN.md">更新日志</a>
</p>

---

## 简介

Lework 由运行在工作站或远端 Linux 开发机上的 **Host Hub** 守护进程（`hubd`，TypeScript / Node 22+）与原生 **macOS / iOS / Android** 客户端（Kotlin Multiplatform + Compose Multiplatform）组成。

- **多引擎接入**：支持 Claude Code、Codex、AGY、内置 Pi 引擎及通用 ACP CLI。Claude 适配要求主机上的 Claude Code **2.1.327 或更高版本**；Hub 不会代为安装或升级 CLI。
- **Claude 会话控制**：桌面右键一条历史提问（手机长按）→ **从这里开分支**。原问题会回填到草稿，发送时只继承这条提问之前的对话，原会话和文件不变。子任务可在详情里单独停止。[HTML 交互示例](docs/session-controls-demo.html)可下载后离线打开。
- **本机终端接管**：发现主机正在运行或历史 Shell 会话，支持远程代点 `tmux` / `iTerm2` 审批、排队发送指令及断线按 `seq` 续传。
- **零配置组网**：
  - **局域网**：Bonjour / mDNS / Android NSD（`_lework._tcp.local`）自动发现。
  - **跨网段**：双端内嵌用户态 Tailscale `tsnet`（同账号自动握手，免系统级 VPN/root 权限）、桌面端 SSH 一键配对、一次性二维码配对（`lework pair`）。
- **工作区能力**：独立 Git Worktree 会话隔离、行级与工作区 Diff、基于 `git stash create` 的无损快照与回退、`@文件` 引用及图片多模态输入。
- **用量与通知**：上下文窗口占用条、多引擎增量用量与额度看板、桌面优先的本机提醒、[iPhone 后台推送](app/iosApp/APNS.md) 与外部通道（Bark / Telegram / 飞书机器人 / 企业微信机器人 / Webhook）。

## 分享对话

在手机点会话标题旁的分享图标，或在桌面端点当前会话标题 → **分享对话**。预览并勾选要分享的问答，点 **创建并复制链接**。请检查正文里的敏感信息；附件、工具记录、思考过程和之后的新消息不会跟着分享。长对话以预览为准。

接收方需安装 Lework，并在 App 中连接同一台 Lework Hub 主机。点链接即可只读查看；如果聊天软件不支持 `lework://`，复制链接后打开 Lework 手机端即可自动识别有效分享链接并弹窗确认打开（可在手机「设置 → 客户端」中关闭），也可粘贴到 Lework 侧栏搜索框。转发给同一台主机上有权读取分享的其他人也能打开，但不会授予原会话的访问权。没有公开网页。

分享保存在对应主机上，链接 7 天后过期。创建者可重新打开链接，点 **撤销分享** 并确认。撤销不能收回别人已经看到或复制的内容。双方 App 和 Hub 均需更新到支持分享的版本。

## 架构全景

<p align="center">
  <img src="./assets/architecture/lework-architecture.zh-CN.png" alt="Lework 系统代码架构与能力全景图" width="100%" />
</p>

完整模块划分、支持场景、能力矩阵与安全红线详见 [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md)。

## 目录结构

```text
lework/
├─ hub/               # Host Hub 守护进程与 CLI（多引擎适配、终端桥接、Worktree、用量统计）
├─ app/               # KMP + Compose Multiplatform 客户端（shared / desktopApp / iosApp / androidApp）
├─ protocol-schema/   # 双端协议单一来源（Zod -> JSON Schema + Kotlin @Serializable 代码生成）
├─ tsnet-bridge/      # 内嵌 Go Tailscale tsnet 桥接（主机侧二进制 + iOS/Android 静态/动态库）
├─ assets/            # 品牌图标与系统架构图（assets/brand/、assets/architecture/）
├─ scripts/           # 初始化、tsnet 构建、iOS/Desktop 安装与发版脚本
└─ docs/              # 架构文档与设计记录（docs/ARCHITECTURE.md、docs/PLAN.md）
```

## 快速开始

### 1. 启动主机端 Host Hub（macOS / Linux）

依赖 **Node.js >= 22**、**pnpm**，可选 **Go >= 1.24**（用于编译内嵌 `tsnet`）。

```bash
# 安装依赖、生成协议代码、编译 tsnet-bridge、注册全局 `lework` / `hub` 命令
pnpm setup

# 查看本机已识别的 Agent 引擎
lework engines

# 启动 Host Hub（HTTPS/WSS 监听 :64450，自动广播 _lework._tcp.local）
lework serve

# 生成一次性配对二维码（5 分钟有效）
lework pair

# 可选：登录同账号 Tailscale / Headscale 组网
lework tsnet login
```

在内置 Pi 会话中，输入 `/skills` 可查看当前 Hub 主机 `~/.agents/skills` 下已安装的技能，输入 `/skill 技能名` 可阅读其 `SKILL.md`。每次查询都会重新扫描或读取，同一会话也能看到新安装的技能。结果显示在会话记录中，不会自动发给模型、运行脚本或授予业务权限；不是让模型执行技能的命令。

### 2. 客户端

可直接从 [GitHub Releases](https://github.com/letrahoo/lework/releases) 下载 **macOS Desktop (`.dmg`)** 与 **Android (`.apk`)** 安装包，或从源码构建（需 **JDK 17**）：

```bash
# macOS 桌面端：增量构建并安装到 /Applications/Lework.app
pnpm desktop:install

# Android APK
./app/gradlew -p app :androidApp:assembleDebug

# iOS（需 macOS、Xcode、xcodegen）
./scripts/ios-install.sh --simulator
APPLE_TEAM_ID=<YOUR_TEAM_ID> ./scripts/ios-install.sh --install [DEVICE_UDID]
```

### 3. 本地验证

```bash
pnpm verify
```

检查仓库元数据、协议产物零漂移、TypeScript、JVM 测试与桌面编译。仅改文档可用 `pnpm verify:meta`；平台构建见 [CI 范围](docs/CI.md)，PR 交付见[贡献指南](docs/CONTRIBUTING.md)。

## 安全模型

| 层级 | 机制 |
| --- | --- |
| 传输加密 | 仅开放 HTTPS / WSS（自签名证书存于 `~/.lework/tls/`），中继与隧道只转发密文。 |
| 主机身份 | 客户端钉扎证书 SHA-256 指纹（无需安装 CA）；首次连接强制校验 HMAC 令牌绑定证明，通过前不发送凭证。 |
| 凭证存储 | macOS / iOS Keychain（仅本机、不进 iCloud）；Android Keystore AES-256-GCM 硬件加密。 |
| 认证与吊销 | 一次性配对码、可随时吊销的独立设备令牌（`lework tokens list \| revoke \| revoke-all`）、可选插件化 RFC 8628 OAuth（`~/.lework/oauth.json`）。 |
| 边界防护 | 拒绝带 `Origin` 的浏览器请求；文件接口屏蔽 `~/.ssh`、`~/.lework`、`.env` 与私钥；终端审批校验屏幕哈希且仅放行白名单数字选项。 |

## 许可证

基于 [Apache License 2.0](./LICENSE) 开源。第三方组件声明见 [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md)。
