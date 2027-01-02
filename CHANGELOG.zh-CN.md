# 更新日志（Changelog）

[English](./CHANGELOG.md) | **简体中文**

本文件记录 **Lework** 自正式开源以来的所有重要版本变更。

格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [语义化版本（SemVer）](https://semver.org/lang/zh-CN/)。

---

## [未发布 / Unreleased]

---

## [v0.15.2] - 2027-01-02

### 新增
- **支持在未连接主机界面打开设置并注册全局 lework 命令**（[#247](https://github.com/letrahoo/lework/pull/247)）

---

## [v0.15.1] - 2027-01-02

### 变更
- **精简协作入口并只读校验协议产物**（[#245](https://github.com/letrahoo/lework/pull/245)）

### 修复
- **恢复被拒绝的 Claude 思考历史并补齐 0.15.0 稳定性修复**（[#246](https://github.com/letrahoo/lework/pull/246)）

---

## [v0.15.0] - 2027-01-02

### 新增
- **按引擎记住上次手选的模型**（[#242](https://github.com/letrahoo/lework/pull/242)）
- **在远程项目目录选择器中新建目录**（[#243](https://github.com/letrahoo/lework/pull/243)）
- **升级 ACP，支持按消息分支与单独停止子任务**（[#244](https://github.com/letrahoo/lework/pull/244)）

---

## [v0.14.30] - 2026-12-31

### 修复
- **preserve legacy evidence, blockers+waitingFor, and remove bulk clear switch**（[#241](https://github.com/letrahoo/lework/pull/241)）

---

## [v0.14.29] - 2026-12-30

### 变更
- **极简重构专题体系（Markdown 简报 + 控制面 MCP，净减 4,600+ 行，老数据零丢失）**（[#240](https://github.com/letrahoo/lework/pull/240)）

---

## [v0.14.28] - 2026-12-30

### 修复
- **修复自定义外部模型服务被主机 CLI 授权门禁误拦的问题**（[#239](https://github.com/letrahoo/lework/pull/239)）

---

## [v0.14.27] - 2026-12-30

### 修复
- **避免 Markdown 示例误改专题进度**（[#238](https://github.com/letrahoo/lework/pull/238)）

---

## [v0.14.26] - 2026-12-30

### 变更
- **移除专题新建会话手动目标选择并默认中性上下文**（[#237](https://github.com/letrahoo/lework/pull/237)）

---

## [v0.14.25] - 2026-12-30

### 新增
- **Control Plane MCP 支持读写专题结构化卡片并修复简报/轮次自动同步缺口**（[#236](https://github.com/letrahoo/lework/pull/236)）

---

## [v0.14.24] - 2026-12-29

### 新增
- **新增专题全自动实时进度同步与双端进度卡片**（[#235](https://github.com/letrahoo/lework/pull/235)）

---

## [v0.14.23] - 2026-12-29

### 新增
- **新增自闭环控制面 MCP（lework）并清理残留内部术语**（[#234](https://github.com/letrahoo/lework/pull/234)）

---

## [v0.14.22] - 2026-12-29

### 新增
- **补齐专题归属与依赖、进展和出处、会话增量同步**（[#233](https://github.com/letrahoo/lework/pull/233)）

---

## [v0.14.21] - 2026-12-29

### 新增
- **补齐专题角色自动推断、修复跳过注入并支持老会话一键同步上下文**（[#232](https://github.com/letrahoo/lework/pull/232)）

---

## [v0.14.20] - 2026-12-29

### 新增
- **新增专题（Work Topics）桌面与移动端完整交互（目录内与独立会话平权并列）**（[#231](https://github.com/letrahoo/lework/pull/231)）

---

## [v0.14.19] - 2026-12-29

### 新增
- **新增专题（Work Topics）P0 底座（协议、Hub 专题引擎与 KMP 分组模型）**（[#230](https://github.com/letrahoo/lework/pull/230)）

---

## [v0.14.18] - 2026-12-28

### 新增
- **优化冷启动开屏页无框沉浸布局与高对比度视觉层级**（[#229](https://github.com/letrahoo/lework/pull/229)）

---

## [v0.14.17] - 2026-12-26

### 新增
- **新增跨主机「待你处理」聚合直达条与连续处理返回流**（[#228](https://github.com/letrahoo/lework/pull/228)）

---

## [v0.14.16] - 2026-12-26

### 修复
- **加固 AGY 执行模式切换回退、避免失败偏好污染并向用户展示切换失败提示**（[#226](https://github.com/letrahoo/lework/pull/226)）
- **移除「远程中继」文案，按实际连接地址准确显示连接方式**（[#227](https://github.com/letrahoo/lework/pull/227)）

---

## [v0.14.15] - 2026-12-24

### 修复
- **将 Codex 子任务归回主会话，修复 Fork 后误入子任务无法续聊**（[#225](https://github.com/letrahoo/lework/pull/225)）

---

## [v0.14.14] - 2026-12-24

### 变更
- **规范真实引擎验证复用同目录并及时清理测试会话**（[#223](https://github.com/letrahoo/lework/pull/223)）

### 修复
- **自动过滤宿主机历史中的系统临时目录会话，避免干扰侧边栏**（[#224](https://github.com/letrahoo/lework/pull/224)）

---

## [v0.14.13] - 2026-12-24

### 新增
- **auto-approve built-in lework-browser MCP tools across engines**（[#222](https://github.com/letrahoo/lework/pull/222)）

---

## [v0.14.12] - 2026-12-24

### 新增
- **全端启用定稿的松绿底连笔 lw 图标**（[#221](https://github.com/letrahoo/lework/pull/221)）

---

## [v0.14.11] - 2026-12-24

### 修复
- **macOS 全屏时收回左上角窗口按钮占位**（[#220](https://github.com/letrahoo/lework/pull/220)）

---

## [v0.14.10] - 2026-12-24

### 新增
- **unlock jailed workspace ops, plugin artifacts, and per-subject push and automations**（[`aac837c`](https://github.com/letrahoo/lework/commit/aac837cb5de3a1305cdedf735dc563756cf15450)）

---

## [v0.14.9] - 2026-12-24

### 变更
- **smart native-first fork routing, parallel engine startup, and fast query-aware compression**（[#217](https://github.com/letrahoo/lework/pull/217)）

---

## [v0.14.8] - 2026-12-23

### 新增
- **优化会话 Fork 为延迟关联草稿，发消息时按需压缩父节点记忆**（[#216](https://github.com/letrahoo/lework/pull/216)）

---

## [v0.14.7] - 2026-12-23

### 修复
- **harden family/non-owner session pipeline and add full-lifecycle E2E tests**（[`e7a3cce`](https://github.com/letrahoo/lework/commit/e7a3cce8a96df6951872f7334de63f0f80e327ad)）

---

## [v0.14.6] - 2026-12-23

### 修复
- **persist plugin and non-owner sessions across restarts and fix scoped restore**（[#214](https://github.com/letrahoo/lework/pull/214)）

---

## [v0.14.5] - 2026-12-23

### 新增
- **手机端回到前台自动检测剪贴板中的有效对话分享链接**（[#213](https://github.com/letrahoo/lework/pull/213)）

---

## [v0.14.4] - 2026-12-23

### 新增
- **优化移动端消息选择（支持整条消息全选、跨块跨消息与平滑上滑自动滚动）**（[#212](https://github.com/letrahoo/lework/pull/212)）

---

## [v0.14.3] - 2026-12-23

### 新增
- **在外部打开菜单中支持 GoLand**（[#211](https://github.com/letrahoo/lework/pull/211)）

---

## [v0.14.2] - 2026-12-22

### 新增
- **支持压缩上下文记忆后分叉新会话（全引擎 & 跨引擎）**（[#210](https://github.com/letrahoo/lework/pull/210)）

---

## [v0.14.1] - 2026-12-22

### 修复
- **桌面端图片预览复用 AI 压缩主图，移除 220px 过度压缩**（[#208](https://github.com/letrahoo/lework/pull/208)）

---

## [v0.14.0] - 2026-12-22

### 新增
- **generic plugin engineFamily parity and scoped session fork**（[#205](https://github.com/letrahoo/lework/pull/205)）

---

## [v0.13.14] - 2026-12-22

### 修复
- **修复 iOS 选完文件弹窗关闭但附件丢失，并统一原生弹窗与 5 MiB Base64 上限**（[#207](https://github.com/letrahoo/lework/pull/207)）

---

## [v0.13.13] - 2026-12-22

### 修复
- **修复打开多图和长会话时反复断连**（[#206](https://github.com/letrahoo/lework/pull/206)）

---

## [v0.13.12] - 2026-12-22

### 新增
- **侧栏去重、补充 PortalItem.icon 协议并优化插件首页 UI**（[#204](https://github.com/letrahoo/lework/pull/204)）

---

## [v0.13.11] - 2026-12-22

### 新增
- **add plugin WorkspaceScopeProvider with strict realpath root jail for non-owner viewers**（[#203](https://github.com/letrahoo/lework/pull/203)）

---

## [v0.13.10] - 2026-12-22

### 新增
- **支持在同一 Hub 内通过链接分享只读对话快照**（[#202](https://github.com/letrahoo/lework/pull/202)）

---

## [v0.13.9] - 2026-12-21

### 修复
- **稳定宿主会话主目录归属，并为移动端抽屉补齐自动定位与全文搜索**（[#194](https://github.com/letrahoo/lework/pull/194)）
- **修复 iOS 切回前台后多台主机一直重连**（[#201](https://github.com/letrahoo/lework/pull/201)）

---

## [v0.13.8] - 2026-12-21

### 新增
- **手机设置支持 Tailscale 和飞书同时登录，恢复连接主机时的登录入口**（[#200](https://github.com/letrahoo/lework/pull/200)）

---

## [v0.13.7] - 2026-12-21

### 修复
- **在手机设置的主机栏补充「＋ 连接其他」入口**（[#199](https://github.com/letrahoo/lework/pull/199)）

---

## [v0.13.6] - 2026-12-21

### 修复
- **修复模式对齐问题并精简菜单为四档（自动 / 逐步确认 / 仅规划 / 免审批）**（[#198](https://github.com/letrahoo/lework/pull/198)）

---

## [v0.13.5] - 2026-12-21

### 修复
- **取消「通用 / 主目录」大兜底，按真实启动目录拆组并透出会话目录归属入口**（[#197](https://github.com/letrahoo/lework/pull/197)）

---

## [v0.13.4] - 2026-12-21

### 修复
- **修复后台热订阅排队切轮竞态导致用户消息漏显示**（[#196](https://github.com/letrahoo/lework/pull/196)）

---

## [v0.13.3] - 2026-12-21

### 修复
- **对齐官方三档权限模式（自动模式 / 请求确认 / Turbo 免审批）**（[#195](https://github.com/letrahoo/lework/pull/195)）

---

## [v0.13.2] - 2026-12-20

### 修复
- **恢复 iOS 退后台后的门户本地代理与内嵌 tsnet 通道**（[#193](https://github.com/letrahoo/lework/pull/193)）

---

## [v0.13.1] - 2026-12-20

### 新增
- **route app updates to App Store when listed or TestFlight app page otherwise**（[#191](https://github.com/letrahoo/lework/pull/191)）

### 修复
- **parse JSON and flow-array api-keys in CPA config auto-discovery**（[#192](https://github.com/letrahoo/lework/pull/192)）

---

## [v0.13.0] - 2026-12-20

### 变更
- 例行维护与构建发布。

---

## [v0.12.17] - 2026-12-20

### 新增
- **Tailscale allowlist discovery, subject session isolation & viewerSubject context**（[#190](https://github.com/letrahoo/lework/pull/190)）

---

## [v0.12.16] - 2026-12-20

### 修复
- **新建会话默认选择「由 Codex 审批」**（[#187](https://github.com/letrahoo/lework/pull/187)）

---

## [v0.12.15] - 2026-12-20

### 新增
- **通知中心支持本机提醒与多通道离线推送**（[#182](https://github.com/letrahoo/lework/pull/182)）

---

## [v0.12.14] - 2026-12-18

### 新增
- **实现 Pi 双模自动检测（pi --mode rpc + 内嵌基线修复）、树形历史与工具 diff 渲染**（[#189](https://github.com/letrahoo/lework/pull/189)）

---

## [v0.12.13] - 2026-12-18

### 新增
- **补齐跨引擎压缩/分支/插话/多工作区控制与按能力裁剪 UI**（[#188](https://github.com/letrahoo/lework/pull/188)）

---

## [v0.12.12] - 2026-12-18

### 新增
- **接入真实 dsh --profile acp 适配器，补齐缓存历史、用量统计与子任务归属**（[#185](https://github.com/letrahoo/lework/pull/185)）

---

## [v0.12.11] - 2026-12-18

### 新增
- **接入 AGY 1.6 官方额度、轮次用量元信息与 7 档推理等级解析**（[#186](https://github.com/letrahoo/lework/pull/186)）

---

## [v0.12.10] - 2026-12-18

### 新增
- **桌面端重回前台且无其他状态时自动聚焦输入框**（[#178](https://github.com/letrahoo/lework/pull/178)）
- **补齐 Codex app-server 实时工具项、用量、会话审批与动态模型/技能目录**（[#183](https://github.com/letrahoo/lework/pull/183)）
- **拉齐 Claude ACP 0.108 推理等级、AskUserQuestion 交互、模式同步与实时用量**（[#184](https://github.com/letrahoo/lework/pull/184)）

### 修复
- **适配 AGY ask_question 终端交互、结构化时间线卡片与多选提交**（[#179](https://github.com/letrahoo/lework/pull/179)）
- **支持异步提问选项和自填回答，保留当前任务与草稿**（[#180](https://github.com/letrahoo/lework/pull/180)）
- **使用 Xcode 26 恢复 TestFlight 自动上传并确认内部测试状态**（[#181](https://github.com/letrahoo/lework/pull/181)）

---

## [v0.12.9] - 2026-12-18

### 修复
- **优化桌面端全局搜索弹窗排版与筛选栏视觉层级**（[#177](https://github.com/letrahoo/lework/pull/177)）

---

## [v0.12.8] - 2026-12-18

### 修复
- **修复列表缩进代码块与围栏闭合导致的奇偶反转渲染**（[#176](https://github.com/letrahoo/lework/pull/176)）

---

## [v0.12.7] - 2026-12-18

### 新增
- **自动内联嵌入本地图片缩略图预览**（[#175](https://github.com/letrahoo/lework/pull/175)）

---

## [v0.12.6] - 2026-12-17

### 新增
- **抽离通用插件宿主与 HealthKit 能力契约，移除私有业务硬编码**（[#173](https://github.com/letrahoo/lework/pull/173)）

---

## [v0.12.5] - 2026-12-17

### 修复
- **按当前主机隔离 Levi 首页、快捷操作与单轮授权**（[#168](https://github.com/letrahoo/lework/pull/168)）

---

## [v0.12.4] - 2026-12-17

### 变更
- **明确宿主与插件分层边界及跨仓触发规则**（[#171](https://github.com/letrahoo/lework/pull/171)）

### 修复
- **持久化 Levi 首页置顶应用并按主机与角色隔离**（[#167](https://github.com/letrahoo/lework/pull/167)）
- **修复 macOS 微信输入法退格重复复制与 IME 组合态回写竞态**（[#170](https://github.com/letrahoo/lework/pull/170)）

---

## [v0.12.3] - 2026-12-17

### 修复
- **自动接续健康数据，回填后建议同步日期（LEV-80）**（[#165](https://github.com/letrahoo/lework/pull/165)）
- **从 Levi 首页打开应用后自动收起首页（LEV-78）**（[#164](https://github.com/letrahoo/lework/pull/164)）

---

## [v0.12.2] - 2026-12-17

### 修复
- **补充 Apple 健康数据的用途说明**（[#161](https://github.com/letrahoo/lework/pull/161)）
- **切后台保留 Hub 连接，修复切回后重连卡住**（[#166](https://github.com/letrahoo/lework/pull/166)）

---

## [v0.12.1] - 2026-12-15

### 新增
- **支持仅在应用内打开的独立登录窗口（LEV-72）**（[#160](https://github.com/letrahoo/lework/pull/160)）

---

## [v0.12.0] - 2026-12-15

### 新增
- **Levi 首页、单轮授权、家庭隔离与操作回执**（[#153](https://github.com/letrahoo/lework/pull/153)）
- **在健康门户原生同步 Apple 健康历史与增量**（[#157](https://github.com/letrahoo/lework/pull/157)）

### 变更
- **常规 PR 默认开启 auto-merge（merge 方式），高风险改动保留手动合并**（[#152](https://github.com/letrahoo/lework/pull/152)）
- **按端执行检查，大版本全量验证，独立 TestFlight 并保护发布**（[#158](https://github.com/letrahoo/lework/pull/158)）

### 修复
- **防止超长 Codex 命令把审批按钮顶出屏幕**（[#151](https://github.com/letrahoo/lework/pull/151)）
- **显示连接器确认，避免会话一直停在「思考中」**（[#154](https://github.com/letrahoo/lework/pull/154)）
- **修复 Codex 继续执行时状态消失、结束后仍显示思考中**（[#155](https://github.com/letrahoo/lework/pull/155)）
- **隐藏会话列表和历史回放中的 Guardian 内部审批记录**（[#156](https://github.com/letrahoo/lework/pull/156)）
- **让 Codex 进度逐条追加到正文，保留每条消息**（[#159](https://github.com/letrahoo/lework/pull/159)）

---

## [v0.11.11] - 2026-12-15

### 修复
- **avoid duplicate iOS Release framework link and skip brew auto-update**（[#150](https://github.com/letrahoo/lework/pull/150)）

---

## [v0.11.10] - 2026-12-14

### 修复
- **Mac 侧栏隐藏「应用与服务」，保留插件快捷操作**（[#148](https://github.com/letrahoo/lework/pull/148)）
- **对齐设置搜索框的图标、文字与光标**（[#149](https://github.com/letrahoo/lework/pull/149)）

---

## [v0.11.9] - 2026-12-14

### 新增
- **精简手机与桌面设置入口，支持双击顶栏切换全屏**（[#145](https://github.com/letrahoo/lework/pull/145)）

---

## [v0.11.8] - 2026-12-14

### 新增
- **按主机管理浏览器、模型服务和 Hub 更新**（[#146](https://github.com/letrahoo/lework/pull/146)）

### 变更
- **默认创建正式 PR，CI 全绿后自动合并**（[#144](https://github.com/letrahoo/lework/pull/144)）

### 修复
- **按模型显示推理等级，支持 GPT-6.3 Astra 七档选择**（[#143](https://github.com/letrahoo/lework/pull/143)）
- **对齐三档审批方式，支持会话完全访问**（[#147](https://github.com/letrahoo/lework/pull/147)）

---

## [v0.11.7] - 2026-12-14

### 变更
- **drop materialIconsExtended, move TestFlight CI to 14GB runner, and gate on App changes**（[#141](https://github.com/letrahoo/lework/pull/141)）

### 修复
- **在手机和桌面查看 Lework Hub 主机上的图片**（[#142](https://github.com/letrahoo/lework/pull/142)）

---

## [v0.11.6] - 2026-12-14

### 新增
- **新增「由 Codex 审批」，保留免审批的权限边界**（[#140](https://github.com/letrahoo/lework/pull/140)）

---

## [v0.11.5] - 2026-12-14

### 新增
- **全部主机侧边栏按主机分块隔离项目列表**（[#137](https://github.com/letrahoo/lework/pull/137)）
- **将设置改为可搜索的左侧分类导航**（[#139](https://github.com/letrahoo/lework/pull/139)）

### 修复
- **分开显示进度和最终答复，统一实时消息与历史回放**（[#138](https://github.com/letrahoo/lework/pull/138)）

---

## [v0.11.4] - 2026-12-14

### 修复
- **收紧主机切换面板与已配对主机列表的行高间距**（[#136](https://github.com/letrahoo/lework/pull/136)）

---

## [v0.11.3] - 2026-12-14

### 修复
- **明确模式生效时机，支持停止本轮后按新模式继续**（[#135](https://github.com/letrahoo/lework/pull/135)）

---

## [v0.11.2] - 2026-12-14

### 修复
- **give in-process Kotlin/Native iOS Release link a 5 GB Gradle heap**（[#134](https://github.com/letrahoo/lework/pull/134)）

---

## [v0.11.1] - 2026-12-12

### 新增
- **add mobile in-app portal WebView over embedded tsnet CONNECT proxy**（[#133](https://github.com/letrahoo/lework/pull/133)）

---

## [v0.11.0] - 2026-12-12

### 变更
- **bump unified version baseline to 0.11.0**（[#132](https://github.com/letrahoo/lework/pull/132)）

---

## [v0.10.22] - 2026-12-11

### 修复
- **sync IOS_APP_STORE provisioning profile via ASC API to avoid CI cert leaks**（[#128](https://github.com/letrahoo/lework/pull/128)）
- **keep hourly and daily usage time labels on a single line**（[#129](https://github.com/letrahoo/lework/pull/129)）
- **tune iOS TestFlight release memory/cache and decouple publish-release**（[#130](https://github.com/letrahoo/lework/pull/130)）
- **restore managed session token usage metrics and fix Ego Lite MCP screenshot/reuse**（[#131](https://github.com/letrahoo/lework/pull/131)）

---

## [v0.10.21] - 2026-12-11

### 新增
- **switch iOS/macOS Bundle IDs to com.letra.lework and add TestFlight CI support**（[#126](https://github.com/letrahoo/lework/pull/126)）

---

## [v0.10.20] - 2026-12-11

### 新增
- **parallel HTTP Range resumable updater, progress-aware retry & system proxy support**（[#125](https://github.com/letrahoo/lework/pull/125)）

---

## [v0.10.19] - 2026-12-11

### 新增
- **add pluggable browser providers and unified Hub Streamable HTTP MCP bridge**（[#121](https://github.com/letrahoo/lework/pull/121)）

---

## [v0.10.18] - 2026-12-10

### 新增
- **multi-host scheduled automations, target host routing & local-time timezone conversion**（[#124](https://github.com/letrahoo/lework/pull/124)）

---

## [v0.10.17] - 2026-12-10

### 新增
- **support moving sessions across project directories**（[#122](https://github.com/letrahoo/lework/pull/122)）

---

## [v0.10.16] - 2026-12-10

### 新增
- **Hub plugin architecture, role-bound pairing RBAC & capability-driven UI (LEV-54, LEV-55)**（[#120](https://github.com/letrahoo/lework/pull/120)）
- **semantic theme decoupling & WCAG AAA high-contrast dark/light themes (LEV-53)**（[#119](https://github.com/letrahoo/lework/pull/119)）

---

## [v0.10.15] - 2026-12-10

### 修复
- **skip empty Codex rollouts, auto-migrate legacy home workspaceRoots, and omit container parents**（[#118](https://github.com/letrahoo/lework/pull/118)）

---

## [v0.10.14] - 2026-12-10

### 修复
- **harden macOS launchd service install/cutover and local status probe**（[#116](https://github.com/letrahoo/lework/pull/116)）

---

## [v0.10.13] - 2026-12-10

### 修复
- **修复引擎交接期间取消和重启设置恢复**（[#115](https://github.com/letrahoo/lework/pull/115)）

---

## [v0.10.12] - 2026-12-10

### 新增
- **integrated bottom terminal dock with auto engine task resume**（[#108](https://github.com/letrahoo/lework/pull/108)）

---

## [v0.10.11] - 2026-12-10

### 新增
- **zero-source Hub runtime bundles & client-driven remote self-upgrade with auto-rollback**（[#102](https://github.com/letrahoo/lework/pull/102)）

---

## [v0.10.10] - 2026-12-10

### 新增
- **切换引擎时保留任务并自动交接上下文**（[#113](https://github.com/letrahoo/lework/pull/113)）

---

## [v0.10.9] - 2026-12-10

### 新增
- **support aggregated all-hosts and per-host usage dashboard**（[#111](https://github.com/letrahoo/lework/pull/111)）

---

## [v0.10.8] - 2026-12-10

### 修复
- **auto-restart AGY session worker and resume conversation on account switch**（[#110](https://github.com/letrahoo/lework/pull/110)）

---

## [v0.10.7] - 2026-12-10

### 修复
- **simplify multi-host sidebar header to single-line online ratio badge**（[#107](https://github.com/letrahoo/lework/pull/107)）

---

## [v0.10.6] - 2026-12-10

### 新增
- **integrate GitHub PR status, reviews, diff and CI checks**（[#105](https://github.com/letrahoo/lework/pull/105)）

---

## [v0.10.5] - 2026-12-10

### 修复
- **isolate top-level host workspace state during multi-host pairing**（[#103](https://github.com/letrahoo/lework/pull/103)）

---

## [v0.10.4] - 2026-12-10

### 修复
- **prevent sidebar scroll jump on reopen and group expand**（[#100](https://github.com/letrahoo/lework/pull/100)）

---

## [v0.10.3] - 2026-12-10

### 修复
- **probe AGY CLI auth readiness via agy models with shared catalog cache**（[#99](https://github.com/letrahoo/lework/pull/99)）

---

## [v0.10.2] - 2026-12-10

### 修复
- **show host badges and cross-host routing in mobile multi-host workspace**（[#97](https://github.com/letrahoo/lework/pull/97)）

---

## [v0.10.1] - 2026-12-10

### 新增
- **change global show/hide hotkey to Cmd+Shift+E (⇧⌘E)**（[#95](https://github.com/letrahoo/lework/pull/95)）

---

## [v0.10.0] - 2026-12-10

### 变更
- **add post-merge worktree cleanup rules and safety guardrails**（[#96](https://github.com/letrahoo/lework/pull/96)）
- **bump baseline to 0.10.0 and fix iOS Release Kotlin/Native heap OOM**（[#94](https://github.com/letrahoo/lework/pull/94)）

---

## [v0.9.23] - 2026-12-09

### 新增
- **Apple Developer signing & notarization, Dev/Beta preview (#37), and version governance (#66)**（[#92](https://github.com/letrahoo/lework/pull/92)）

---

## [v0.9.22] - 2026-12-09

### 修复
- **bundle embedded lework-tsnet in macOS app and harden desktop mesh lifecycle**（[#90](https://github.com/letrahoo/lework/pull/90)）

---

## [v0.9.21] - 2026-12-09

### 新增
- **add unread completion badges, filter bar, and Dock counter for finished sessions**（[#89](https://github.com/letrahoo/lework/pull/89)）

---

## [v0.9.20] - 2026-12-08

### 新增
- **add today token usage dimension, hourly breakdown, and yesterday comparison**（[#87](https://github.com/letrahoo/lework/pull/87)）

---

## [v0.9.19] - 2026-12-08

### 修复
- **clear host-scoped draft and attachments when sending prompts**（[#85](https://github.com/letrahoo/lework/pull/85)）
- **keep sidebar session order stable across clicks and live updates**（[#86](https://github.com/letrahoo/lework/pull/86)）

---

## [v0.9.18] - 2026-12-08

### 新增
- **support minimizing update progress dialog during download**（[#84](https://github.com/letrahoo/lework/pull/84)）

---

## [v0.9.17] - 2026-12-08

### 新增
- **多主机统一工作台：零毫秒路由与流隔离**（[#82](https://github.com/letrahoo/lework/pull/82)）：
  - 在 KMP 客户端引入多主机统一工作台架构，支持同时监控多台已连接的 Lework Hub 主机并零毫秒无缝切换，无需破坏性重建连接，同时严格隔离各主机的流式状态与资源开销。

---

## [v0.9.16] - 2026-12-08

### 新增
- **手动取消轮次的显式时间线留痕与提醒**（[#81](https://github.com/letrahoo/lework/pull/81)）：
  - 打通 Hub 宿主机历史解析器（`claude`、`codex`、`agy`、`dsh`）与全端 UI，在手动停止执行中的任务后在对话时间线与输入框保留显式取消标记，避免隔段时间误判为异常中断。

### 修复
- **隔离排队消息行内编辑器与桌面端对话选区快捷键**（[#80](https://github.com/letrahoo/lework/pull/80)）：
  - 修复在 `QueuedPromptInlineEditor` 内按下 `⌘A` / `Ctrl+A` 时被外层 `ConversationStreamView` 捕获触发全选整段对话的问题。

---

## [v0.9.15] - 2026-12-08

### 新增
- **本机 / 远程自适应项目目录选择器与精确子目录分组**（[#79](https://github.com/letrahoo/lework/pull/79)）：
  - 桌面端连接本机 Lework Hub 主机时直接呼出系统原生目录选择器（macOS `NSOpenPanel` / Swing 兜底），连接远程/云开发机及移动端时弹出应用内加密远程目录浏览器（支持 `~` 快捷跳转、路径直达、上级导航与 Git 标记），并按精确子目录归类项目分组。

---

## [v0.9.14] - 2026-12-04

### 新增
- **桌面端跨消息 Shift 范围选区、通用 Markdown 表格复制与 Everforest 右键菜单**（[#78](https://github.com/letrahoo/lework/pull/78)）：
  - 用基于逻辑文档坐标与 Draw 阶段零重组高亮的 `ConversationSelectionController` 替代消息级隔离选区，支持跨用户消息与 Agent 回复自由拖选、边缘自动滚动、双击选词/三击选段、结构化 Markdown 表格复制以及统一 Everforest Dark 右键菜单。

---

## [v0.9.13] - 2026-12-04

### 新增
- **定时任务（Scheduled Automations）、Worktree 隔离与智能待查看收件箱**（[#77](https://github.com/letrahoo/lework/pull/77)）：
  - 端到端交付跨 Protocol、Host Hub（`hubd`）、CLI 及桌面/移动端客户端的定时自动化任务与降噪收件箱（Smart Triage Inbox），后台执行自动启用 Git Worktree 隔离。

---

## [v0.9.12] - 2026-12-02

### 新增
- **将执行模式菜单从模型选择器迁移至输入框底栏**（[#76](https://github.com/letrahoo/lework/pull/76)）：
  - 将 Agent 执行模式（`自动模式` / `自动改码` / `仅规划` / `逐步确认` / `免审批`）下移为输入框底栏独立入口，让模型选择器专注服务于引擎、模型与推理等级切换。

---

## [v0.9.11] - 2026-12-02

### 新增
- **桌面端统一顶栏、零跳动抽屉折叠入口与会话切换导航**（[#75](https://github.com/letrahoo/lework/pull/75)）：
  - macOS 启用全窗口透明标题栏与可拖拽区域，移除三栏顶栏冗余分隔线，将侧边栏折叠入口（`⌘B`）固定在红绿灯右侧实现零跳动切换，并新增会话历史前进/后退导航。

---

## [v0.9.10] - 2026-12-02

### 新增
- **结构化 Diff 评审、行内评论、Git / Worktree 工作流与桌面外部打开**（[#70](https://github.com/letrahoo/lework/pull/70)）：
  - 交付 Lework Diff 评审与 Git / Worktree 研发闭环（第一阶段），覆盖 Protocol、Hub 及全端客户端，支持 Everforest Dark 单栏/双栏结构化 Diff 查看、行内评审评论与桌面端外部工具一键打开。
- **桌面端可自由拖宽左侧边栏与最小宽度自动收起**（[#73](https://github.com/letrahoo/lework/pull/73)）：
  - 支持在 `220dp`–`480dp` 间 1:1 拖动调宽（`10dp` 热区与原生水平缩放光标），动态保障中间工作区至少 `320dp`，低于最小宽度时带防误触滞回自动收起且可逆展开。
- **移动端抽屉轻量级会话置顶**（[#69](https://github.com/letrahoo/lework/pull/69)）：
  - 在移动端会话菜单新增「置顶会话 / 取消置顶」，并在 `SessionDrawer` 顶部按需展示紧凑置顶区，复用 `ConsoleState.pinnedSessionIds` 持久化。

### 修复
- **挂载式主目录（`/data00/home/<user>`）归入「通用 / 主目录」分组**（[#71](https://github.com/letrahoo/lework/pull/71)）：
  - 在路径前 3 段识别 `home`/`users` 挂载主目录并同步精简展示路径，避免侧边栏出现以用户名命名的项目分组。
- **保持侧边栏项目分组按名称稳定排序**（[#72](https://github.com/letrahoo/lework/pull/72)）：
  - 将侧边栏项目分组固定按项目名称排序（兜底分组置底），解决任务启动、结束或刷新时分组位置跳动的问题。
- **连接旧版 Hub 执行排队消息操作时给出友好升级提示**（[#74](https://github.com/letrahoo/lework/pull/74)）：
  - 当 `session.editQueued` / `session.sendQueuedNow` 命中旧版 Hub 返回 `METHOD_NOT_FOUND` 时，展示清晰的人话升级提示替代底层报错。

---

## [v0.9.9] - 2026-11-30

### 修复
- **移动端抽屉内联检查更新，不再强行收起抽屉**（[#68](https://github.com/letrahoo/lework/pull/68)）：
  - 点击移动端抽屉底部「检查更新」时在抽屉内完成加载与反馈，不再立即关闭抽屉或对「已是最新」/失败状态强弹模态框打断操作。

---

## [v0.9.8] - 2026-11-30

### 新增
- **自动会话标题升级为简洁无前缀的 Claude 风格 AI 命名**（[#67](https://github.com/letrahoo/lework/pull/67)）：
  - 在 Hub（`session-title.ts`）与客户端移除冗长的 `<Scope>-<Module>-<Feature>` 结构化前缀，改用更自然简洁的 AI 自动标题。

---

## [v0.9.7] - 2026-11-30

### 新增
- **支持排队消息行内编辑与立即发送**（[#65](https://github.com/letrahoo/lework/pull/65)）：
  - 新增 `session.editQueued` 与 `session.sendQueuedNow` RPC 及桌面/移动端交互入口，支持对待发队列消息二次编辑或立刻插队发送，同时严格保持只读宿主机历史会话边界。

---

## [v0.9.6] - 2026-11-29

### 修复
- **加固窄屏移动端更新弹窗布局与 Markdown 表格反引号解析**（[#64](https://github.com/letrahoo/lework/pull/64)）：
  - 通过 `BoxWithConstraints` 优化窄屏 Android 设备的 `AppUpdateDialog` 响应式排版，并修复表格单元格包含行内代码反引号时的解析错位。

---

## [v0.9.5] - 2026-11-29

### 变更
- **`ios-install.sh` 自动注入最新 Git 发布版本号**（[#63](https://github.com/letrahoo/lework/pull/63)）：
  - 本地编译安装 iOS 时自动写入最新 Git release tag 版本号，避免真机一直显示 `Info.plist` 旧基线版本导致误报更新提醒。

---

## [v0.9.4] - 2026-11-29

### 新增
- **Android 应用内一键自更新 APK**（[#62](https://github.com/letrahoo/lework/pull/62)）：
  - 新增 `AndroidReleaseUpdater.kt` 支持应用内下载、校验并直接调起系统安装器完成更新，无需跳转外部浏览器手动寻找 APK。

---

## [v0.9.3] - 2026-11-28

### 新增
- **全端支持选择并发送本地文件附件**（[#61](https://github.com/letrahoo/lework/pull/61)）：
  - 打通 Protocol、Hub 与 Desktop / Android / iOS 端到端文件附件能力（支持文档、PDF、源码、日志、压缩包等，单条消息最多 4 个 × 5 MB）。

---

## [v0.9.2] - 2026-11-27

### 新增
- **精简移动端输入框底栏图标与上下文感知占位提示**（[#60](https://github.com/letrahoo/lework/pull/60)）：
  - 对齐桌面端紧凑视觉层级，在竖屏手机上为输入框底栏回收约 `120dp` 横向空间并优化动态占位文案。

### 变更
- **固定 CI 与本地构建的 Android 正式版签名证书**（[#57](https://github.com/letrahoo/lework/pull/57)）：
  - 统一 GitHub Actions Release 与本地构建的正式签名流程，确保 Android 覆盖升级完整保留内嵌 `tsnet` 设备身份、已配对主机与凭证数据。

### 修复
- **对齐侧边栏控件排版并精简移动端抽屉冗余元素**（[#59](https://github.com/letrahoo/lework/pull/59)）：
  - 移除 `MobileProjectGroupHeader` / `DesktopProjectGroupHeader` 中冲突的双 `weight` 布局，修复右侧操作对齐问题并净化抽屉视觉。

---

## [v0.9.1] - 2026-11-27

### 新增
- **跨重装持久化 `tsnet` 设备身份与状态自愈**（[#58](https://github.com/letrahoo/lework/pull/58)）：
  - 通过 `TsnetIdentityVault.kt` 跨 iOS 重装与进程异常保留 `tsnet` 的 `MachineKey`/`NodeKey`，消除 Tailscale 节点反复漂移与冗余转发器。

---

## [v0.9.0] - 2026-11-27

### 新增
- **Lework Hub 主机切换器、无损配对与 8 条 UX 原则打磨**（[#55](https://github.com/letrahoo/lework/pull/55)）：
  - 统一桌面端侧边栏与移动端抽屉的主机列表布局（`Lework Hub 主机` + `＋ 连接其他`），实现无损接入新主机并沉淀 [docs/UX_PRINCIPLES.md](docs/UX_PRINCIPLES.md) 体验规范。
- **结构化自动标题、侧边栏旋转加载态与项目优先分组体验**（[#54](https://github.com/letrahoo/lework/pull/54)）：
  - 用动态旋转指示器替代静态运行圆点，在桌面端与移动端落地项目优先的侧边栏会话组织方式。
- **解除宿主机文件预览路径限制与多语言语法高亮**（[#53](https://github.com/letrahoo/lework/pull/53)）：
  - 允许 `workspace.readFile` 安全预览宿主机任意可读文本文件（保留软链、二进制与大小保护），并引入多语言代码语法高亮。
- **内嵌 Pi 会话支持只读 `/skills` 与 `/skill` 查看**（[#52](https://github.com/letrahoo/lework/pull/52)）：
  - 支持在 Pi 会话中实时发现并原文查看 `~/.agents/skills` 下已安装的共享技能。

### 变更
- **发布 `v0.9.0` 里程碑版本**（[#56](https://github.com/letrahoo/lework/pull/56)）：
  - 同步全平台基线版本元数据至 `0.9.0`。

---

## [v0.8.23] - 2026-11-27

### 新增
- **原生 AGY ACP 能力对齐、斜杠命令、8 项 UX 体验升级与严格会话隔离**（[#51](https://github.com/letrahoo/lework/pull/51)）：
  - 完善原生 AGY ACP 协议对齐与斜杠命令交互，落地全端体验升级并加固多库与跨会话隔离。

---

## [v0.8.22] - 2026-11-27

### 修复
- **隐藏当前正在编辑会话的 `[草稿]` 标签与预览**（[#50](https://github.com/letrahoo/lework/pull/50)）：
  - 当前聚焦的活跃会话（含新建会话界面）不再显示冗余 `[草稿]` 标记，仅在带着未发送内容切换至其他会话后才展示草稿提示。

---

## [v0.8.21] - 2026-11-27

### 修复
- **加固 AGY 跨会话严格隔离（Terminal Bridge、`stream-json` 与桌面预热订阅）**（[#49](https://github.com/letrahoo/lework/pull/49)）：
  - 修复同一工作目录下多个 AGY 会话之间步骤、实时进度、审批与消息串扰的问题。

---

## [v0.8.20] - 2026-11-27

### 新增
- **GitHub Releases 自动更新提醒与 macOS 桌面端一键 DMG 更新**（[#48](https://github.com/letrahoo/lework/pull/48)）：
  - 新增跨平台 `AppReleaseUpdate.kt` 版本比对（兼容 GitHub API 限流兜底）以及 macOS 桌面端一键下载安装 DMG 体验。

---

## [v0.8.19] - 2026-11-27

### 新增
- **会话独立草稿、应用内本地文件预览、输入框自动聚焦与会话快捷键**（[#47](https://github.com/letrahoo/lework/pull/47)）：
  - 按会话 ID 彻底隔离未发送草稿与待发图片并在侧边栏展示草稿标识，新增应用内文件预览、自动聚焦输入框与桌面快捷操作。

---

## [v0.8.18] - 2026-11-27

### 变更
- **新增双语系统架构图与完整架构说明文档**（[#46](https://github.com/letrahoo/lework/pull/46)）：
  - 新增可复现的 Everforest Dark 双语架构图源码（`docs/architecture/diagram.html`）与高清成品图，并嵌入中英文 README。

---

## [v0.8.17] - 2026-11-27

### 新增
- **Tailscale `tsnet` 多主机显式选择器**（[#45](https://github.com/letrahoo/lework/pull/45)）：
  - 当同一 Tailscale 账号下发现多台在线 Lework Hub 时，弹出显式主机选择列表供用户自由挑选，不再盲连首个响应节点。

---

## [v0.8.16] - 2026-11-27

### 新增
- **升级 `tailscale.com` 至 `v1.104.7` & 桌面端一键注册全局 `lework` CLI**（[#43](https://github.com/letrahoo/lework/pull/43)）：
  - 升级 `tsnet-bridge`（`tailscale.com` `v1.104.7` / Go `1.27.4`）修复自签 IP DERP 的 TLS 1.3 `MetaCert` 握手失败，并在桌面端提供全局 `lework` CLI 注册入口。

---

## [v0.8.15] - 2026-11-27

### 修复
- **完善执行步骤卡片生命周期、跨轮清理残余计划并串行化取消/发送**（[#44](https://github.com/letrahoo/lework/pull/44)）：
  - 修复会话中断或报错后 `ExecutionStepsCard` 仍伪装为运行态、残余计划跨轮滞留以及取消与重发并发竞态的问题。

---

## [v0.8.14] - 2026-11-27

### 修复
- **修复桌面端导入本机 Hub TLS 证书路径导致无法免配直连**（[#42](https://github.com/letrahoo/lework/pull/42)）：
  - 修正 `JvmDesktopRuntime.seedLocalMacHubIfAvailable()` 读取 `~/.lework/tls/hub-cert.pem`（原误写为 `cert.pem`），恢复 macOS 桌面端首次启动免配直连本机 Hub。

---

## [v0.8.13] - 2026-11-27

### 新增
- **重构内联审批确认条 `InlineApprovalBanner`（Everforest 自适应布局）**（[#41](https://github.com/letrahoo/lework/pull/41)）：
  - 采用与 `ExecutionStepsCard` 一致的克制 Everforest Dark 卡片容器与自适应多选项排布，解决长文本审批选项横向溢出裁切问题。

---

## [v0.8.12] - 2026-11-27

### 修复
- **按标准 `low → max` 顺序排列模型推理等级**（[#40](https://github.com/letrahoo/lework/pull/40)）：
  - 统一 Hub 与客户端对模型推理强度选项的规范排序，不再受各模型 CLI 原始输出顺序影响。

---

## [v0.8.11] - 2026-11-27

### 修复
- **支持多词组合搜索模型、剥离家族筹码命名空间前缀并自动刷新筛选弹窗**（[#39](https://github.com/letrahoo/lework/pull/39)）：
  - 优化 `⌘K` 与模型筛选器的多词/斜杠分段匹配（如 `gapi/neon` 命中 `gapi/gemini-4-neon`），按剥离前缀后的模型家族归类筹码，并在筛选变更后自动刷新列表。

---

## [v0.8.10] - 2026-11-26

### 修复
- **长流式回复跨分页完整保留 & AGY 完整历史日志按需回填**（[#36](https://github.com/letrahoo/lework/pull/36)）：
  - 将 Hub 单会话内存事件缓冲（`MAX_EVENTS_PER_SESSION`）从 `5,000` 扩容至 `20,000`，增强 `sliceSessionWindow`（`snapStartToIntactItems` / `snapEndToIntactItems`），确保首屏拉取、`beforeSeq` 逆向翻页与 `aroundSeq` 跳转窗口不会从流式 `message.assistant.delta` / `reasoning.delta` 或 `tool.call` / `tool.update` 中间切断。
  - 客户端 `ConsoleStore.loadOlderHistory` 用 `mergePrependedOlderItems` 替代原有按 ID 丢弃逻辑，跨页无损拼接被切分的回复/思考/工具项，并对重复重试保持幂等。
  - 当 AGY 宿主机紧凑日志 `transcript.jsonl` 命中 `truncated_fields` 或 `<truncated N bytes>` 截断标记时，按需懒加载同目录 `transcript_full.jsonl` 还原完整正文与思考过程，并将其 mtime/size 纳入历史缓存键。

---

## [v0.8.9] - 2026-11-26

### 修复
- **桌面端 `Shift + Enter` 换行、全局搜索全链路关键词高亮与重开自动全选**（[#35](https://github.com/letrahoo/lework/pull/35)）：
  - 修复桌面端输入框（`DesktopComposer` & `SessionComposer`）按下 `Shift + Enter`（及 `Option/Alt + Enter`）无法换行的问题，改为基于 `TextFieldValue` 选区显式插入 `\n`，兼容中文 IME 组合输入并保持普通 `Enter` 发送。
  - 新增共享高亮工具 `SearchHighlight.kt`（`LocalSearchHighlightQuery` / `LocalSearchHighlightPrimary`）：在 `DesktopSearchDialog` 中高亮命中片段、会话标题与工作区名称，并在点击跳转后的对话时间线（`ConversationTimeline` + `EverforestMarkdown` 标题、段落、列表、引用、表格、代码块及用户气泡）中以 Everforest 暖金主/副高对比度内联高亮关键词。
  - 再次触发全局搜索（`⇧⌘F`）或当前会话内查找（`⌘F`）时自动全选上一次的非空查询词，直接输入即可一键替换。

---

## [v0.8.8] - 2026-11-26

### 新增
- **AGY 风格实时执行步骤树（Live Steps）与时间线内联可点击 SubAgent 卡片**（[#33](https://github.com/letrahoo/lework/pull/33)）：
  - 协议与双端扩展 `PlanEntryStatus`（新增 `skipped` / `failed`）、`SubagentSummary`（`parentId`、`depth`、`stepsDone`、`stepsTotal`）以及 `stream.subscribe` 可选返回 `latestPlan`。
  - 新增 `hub/src/storage/host-history/plan-steps.ts`，统一解析 AGY `update_steps`、Claude `TodoWrite` / `TaskCreate` / `TaskUpdate` 与 Codex `update_plan` 为 `plan.updated` 事件；修复 `parseLiveSpinnerLine` 跳过多行步骤树并精准提取实时步数状态。
  - 新增底部锚定的 `ExecutionStepsCard`（修复原 `PlanCard` 在 `reverseLayout` 时间线中被倒置到最顶端的 Bug），展示动态 Spinner、微型进度条、树形缩进与全部完成后自动收起。
  - 将 `invoke_subagent` / `Task` / `Agent` / `swarm` / `run_workflow` 派发提升为时间线内联可点击卡片 `InlineSubagentDispatchCard`，一键直达 `SubagentInspectorDialog`；顶部 `SubagentStatusStrip` 与巡检弹窗同步展示步数进度、耗时与嵌套层级缩进。

---

## [v0.8.7] - 2026-11-26

### 新增
- **跨平台原生 LaTeX 行内与块级数学公式渲染**（[#34](https://github.com/letrahoo/lework/pull/34)）：
  - 新增纯 KMP `EverforestMath.kt` 并接入 `EverforestMarkdown.kt`，零 WebView 依赖，完整兼容 Desktop / Android / iOS 文本拖选复制与 Everforest Dark 视觉风格。
  - 行内公式（`$...$`、`\(...\)`、单行 `$$...$$`）全面覆盖正文、标题、列表、引用块与表格单元格，支持大小写希腊字母、运算/关系/箭头符号、黑板粗体、正体数学函数名、原生上下标、紧凑分式与根号，同时安全避开代码块、`\$` 转义及货币金额/环境变量（如 `$50`、`$200`）。
  - 块级公式（`$$...$$`、`\[...\]`）以 Everforest 暗色卡片居中展示，原生布局支持上下堆叠分式（`\frac`）、带上下限的大算子（`\sum` / `\prod` / `\int`）、带上横线的根号（`\sqrt`）、`cases` / `pmatrix` / `bmatrix` / `aligned` 多行矩阵环境、横向滚动与一键 **「复制 LaTeX」**。

---

## [v0.8.6] - 2026-11-26

### 新增
- **Android `tsnet` 本地转发器校验与原生拨号诊断**（[#30](https://github.com/letrahoo/lework/pull/30)）：
  - 在 Android client-only `tsnet` 转发器中按匿名本地端口关联 `preamble.accept/reject`、`dial.start` 与拨号结果，通过脱敏的 `LeworkTsDiag` logcat 白名单事件辅助排障，并将 Android 单测纳入 CI。

### 修复
- **远端宿主机工作区兜底、软链 `$HOME` 识别与 Claude 第 2 轮自锁误报**（[#31](https://github.com/letrahoo/lework/pull/31)）：
  - 过滤根目录 `/` 的误发现，兼容软链 `$HOME`（如 `/home/<user> -> /data00/home/<user>`），将无效根路径/通用家目录的 `host:*` 会话安全回退至允许的 `workspaceRoots`，同时对真实越界项目目录保留严格沙盒拦截与可执行 CLI 指引，并消除只读宿主机历史会话上的 `checkpoint.list` 报错。
  - 在 `TerminalBridge` 中忽略 Hub 自身派生的 `claude-agent-acp` / `claude-agent-sdk` 子进程（`ownedBySelf`、`sdk-*`、无 TTY），修复物化 `host:claude:*` 会话从第 2 轮起误报 `unreachable_terminal`（`-32003`）的问题。

---

## [v0.8.5] - 2026-11-26

### 新增
- **macOS 全局快捷键 `⌃⌘E` 唤起/隐藏窗口 & 全桌面弹层 `Esc` 关闭**（[#32](https://github.com/letrahoo/lework/pull/32)）：
  - 内置免辅助功能权限的 Carbon/AppKit JNI 桥接库（`libLeworkMacHotkey.dylib`），支持中英文输入法下按 `Ctrl + Cmd + E`（`⌃⌘E`）快速唤起、聚焦或隐藏主窗口，同时完善 Dock 点击恢复、`⌘W` 隐藏至后台、`⌘Q` 优雅退出、Deep Link 自动唤起与菜单栏入口。
  - 新增纯 KMP 后进先出（LIFO）`ModalEscapeDispatcher` 与 `Modifier.dialogEscapeDismiss`，接入桌面窗口顶层按键拦截及全部弹层（设置、工作区、用量、侧边巡检、模型选择器、全局搜索、SubAgent 巡检、模型服务编辑/筛选、图片灯箱、Mermaid 全屏、重命名、Deep Link 配对、会内查找条），即使输入框无焦点也可逐层按 `Esc` 关闭。

---

## [v0.8.4] - 2026-11-25

### 变更
- **Detekt / KMP 静态治理规则全面扩容与跨平台问题清零**（[#29](https://github.com/letrahoo/lework/pull/29)）：
  - 将 Detekt 静态检查（`maxIssues: 0`）扩展至 8 条 `lework:` 自定义 AST 规则（`IosUnsafeVariadicCall`、`IosMainThreadUiKit`、`KmpCommonPlatformApi`、`SuspendCatchSwallowsCancellation`、`SuspendBlockingSleep`、`UnsafeNonNullAssertion`、`ComposeNestedSelectionContainer`、`ComposeMutableCollectionState`）。
  - 系统修复 100+ 项 Lint 与跨平台隐患：iOS（`CFRelease` 判空、UIKit 主线程派发、Skia 资源确定性 `.close()`、`invokeOnCancellation`）、桌面 JVM（挂起重试替代 `Thread.sleep`、Skia 资源释放）、Android（`Bitmap` 回收）及 `commonMain`（消除生产代码 `!!`、正确重抛 `CancellationException`、统一 TLS 指纹大小写）。
  - 统一同步跨平台基线版本元数据至 `0.8.4`。

---

## [v0.8.3] - 2026-11-25

### 新增
- **对话消息自由划选与一键复制**（[#28](https://github.com/letrahoo/lework/pull/28)）：
  - 恢复 Assistant Markdown 回复（标题、段落、列表、引用、表格、代码块）及提示/报错/审批/计划/队列卡片的自由拖选复制，适配 Everforest Dark 选区配色（`LocalTextSelectionColors`），并用 `DisableSelection` 包裹代码块顶栏与 Mermaid 操作 chrome，防止复制结果掺入界面文字。
  - 提高 Markdown 虚拟化拆分阈值（桌面端 `16,000` 字符 / `32` 块、移动端 `3,200` 字符 / `10` 块），移除桌面端 `LazyColumn` 冗余点击拦截，保证跨段拖拽顺畅连续。
  - 为用户消息、AI 回复、超长虚拟化回复及网络恢复横幅增加时间戳旁的一键 **「复制 / 已复制」** 按钮。

---

## [v0.8.2] - 2026-11-25

### 修复
- **iOS 启动时原生可变参 `NSLog` 闪退修复 & Detekt AST 门禁**（[#27](https://github.com/letrahoo/lework/pull/27)）：
  - 用 Kotlin `println` 替换 iOS 运行日志中经由 cinterop 调用的 Foundation 可变参 `NSLog("%@", ...)`，保留原有脱敏与 `lework-runtime.log` 异步落盘。
  - 引入 Detekt（`detektAll`、`detektCommonMain` 及自定义 AST 规则 `lework:IosUnsafeVariadicCall`）接入 Gradle 与 CI，长期防回归并自动化保障 `commonMain` KMP 纯净性。

---

## [v0.8.1] - 2026-11-24

### 修复
- **AGY 第 2 轮起会话锁自锁误报**（[#26](https://github.com/letrahoo/lework/pull/26)）：
  - 当 Hub 已持有活跃的托管 AGY worker 时跳过外部终端锁拒绝，跟踪异步关闭中的 `pendingCloses` 防止重拉竞态，并新增 `inspectProcessAncestry()` 识别 Hub 自身直系/后代 `agy --input-format stream-json` 子进程，不再误判为外部 IDE 终端占用，同时保留对真实外部终端的锁保护。

---

## [v0.8.0] - 2026-11-24

### 新增
- **主机隔离的模型服务 Provider 架构、CPA 插件、模型筛选与同名区分**（[#25](https://github.com/letrahoo/lework/pull/25)）：
  - 引入可插拔 `ProviderAdapter` 架构（`hub/src/registry/provider-adapters.ts`），按每台主机独立存储 `<LEWORK_HOME>/providers.json`，新增 `provider.list` / `provider.upsert` / `provider.remove` / `provider.probe` RPC：
    - **CPA 插件（`cpa`）**：零配置自动发现本机 `:8317`、`cpa-config.yaml` 与 `LEWORK_CPA_KEY`，支持状态/延迟探测与 Usage 统计联动。
    - **通用标准服务适配器（`generic`）**：兼容 OpenAI / Anthropic / Ollama 标准接口（OpenRouter、LiteLLM、New-API、Ollama、自建网关），密钥仅落盘主机 `0600` 文件（RPC 仅返回 `hasApiKey`），支持 `apiKeyEnv` 与 `manualModels` 兜底。
  - 按协议兼容合并各引擎官方与外部对话模型（`claude`、`codex`、`pi`；`agy` 保持官方合规护栏），支持会话内跨 Provider 无缝切换与环境变量隔离清理。
  - 全链路按 `(engineId, providerId, modelId)` 三元组严格区分同名模型，提供来源徽标、自然排序、单服务模型勾选筛选，并在桌面端设置页新增 **「模型服务（当前主机）」** 管理面板（`DesktopProvidersSection.kt`）。

---

## [v0.7.15] - 2026-11-24

### 新增
- **跨引擎全文检索历史对话（`⇧⌘F`）与当前会话内查找（`⌘F`）**（[#22](https://github.com/letrahoo/lework/pull/22)）：
  - 新增 `session.search` RPC、`stream.subscribe` 的 `aroundSeq` / `hasMoreAfter` 历史窗口定位与 `feature.search.v1` 能力声明。
  - 基于 Node 22 内置 `node:sqlite` 构建零依赖 SQLite FTS5（`trigram`）增量索引（`~/.lework/search-index.db`），支持中文短词兜底检索与非正文噪点过滤。
  - 桌面端新增 `⇧⌘F` 全局搜索弹层（`DesktopSearchDialog`）、侧边栏全文检索桥接、`⌘F` 会话内查找条（`DesktopInSessionFindBar`）、命中消息跳转高亮及 **「回到最新消息 ↓」** 悬浮胶囊。
- **按当前连接主机的引擎入口与授权状态创建任务**（[#24](https://github.com/letrahoo/lework/pull/24)）：
  - 桌面端与移动端的新建任务引擎、搜索/收藏及草稿默认值直接取自当前连接 Hub 的实际 CLI 安装与限时非交互授权探测结果，拦截明确未授权路线并移除模拟成功兜底。

### 修复
- **聊天时间线垂直抖动与宿主机状态来回跳变**（[#23](https://github.com/letrahoo/lework/pull/23)）：
  - 将 `ClaudeLiveSpinnerRow` 固定为单行 `28.dp` 高度，并稳定 `LazyColumn(reverseLayout = true)` 中折叠态过程 trace 与 SubAgent 条高度。
  - 在 `host-history.ts` 引入 `3.5s` `terminalActiveUntil` 租约与 `3.2s` `liveStatusText` 迟滞保持，消除 `350ms / 1400ms / 2500ms` 多路轮询导致的状态乒乓。
  - 加固自动滚底与逆向翻页边界判断，收敛后台预热会话的冗余用量/产物刷新，并补充仅异常触发的 `[TIMELINE]` 诊断遥测。

---

## [v0.7.14] - 2026-11-24

### 修复
- **Tailscale 回环 WhoIs 严格 TCP 校验与后备主机继续探测**（[#20](https://github.com/letrahoo/lework/pull/20)）：
  - 回环 `WhoIs` 仅接受 TCP 端口映射，每次鉴权动态读取当前 Tailscale 账号 UID 防止切换账号后沿用旧身份；首批 Hub 无法完成同账号认证时继续探测后备节点，同时保留已有令牌的连接路径。

---

## [v0.7.13] - 2026-11-24

### 新增
- **全端无敏感信息滚动运行诊断日志**（[#21](https://github.com/letrahoo/lework/pull/21)）：
  - 统一实现自动脱敏的滚动运行日志（`RuntimeLog.kt`），覆盖桌面端（`~/.lework/desktop/runtime.log`、设置页一键复制路径与未捕获异常日志）、iOS（`Documents/lework-runtime.log`）、Android（`filesDir/lework-runtime.log`）以及 Hub 侧结构化 `[lework-ws]` 生命周期日志。

### 修复
- **重连与鉴权跳转死循环护栏**（[#21](https://github.com/letrahoo/lework/pull/21)）：
  - 隔离 RPC 解析异常避免误断健康 WebSocket，不再将桌面端「本机直连」（`127.0.0.1`）误判为内嵌 `tsnet`，新增 Bonjour 自动重试冷却与上限、桌面端窗口焦点短暂抖动防抖、OAuth 过期重启上限，并在 `tailscaleSameUser` 兜底前延迟切换 `NEEDS_AUTH`。

---

## [v0.7.12] - 2026-11-24

### 变更
- **SubAgent 默认优先展示进行中与未确认结束任务**（[#18](https://github.com/letrahoo/lework/pull/18)）：
  - 桌面端与移动端默认置顶展示运行中、等待审批及未确认结束的子任务，已结束记录收纳进可展开的历史入口；Hub 统一明确结束与静默超时判定，并在摘要条数受限时优先保留未结束任务。

---

## [v0.7.11] - 2026-11-24

### 修复
- **macOS `Tailscale.app` netstack 回环 WhoIs 握手与多节点 `tsnet` 并发探测饥饿**（[#19](https://github.com/letrahoo/lework/pull/19)）：
  - 为 `system-tailscale` 模式下的 `127.0.0.1` / `::1` 用户态 `netstack` 回环代理入站补齐 `tailscale whois --json` 身份核验（修复 macOS 主机返回 `tailscaleSameUser: false` / `403`），并修正 IPv6 ULA 参数格式。
  - 将 Android / JVM OkHttp `maxRequestsPerHost` 与 iOS `HTTPMaximumConnectionsPerHost` 提升至 `32` 以消除多节点 Tailnet 下的 `127.0.0.1:<port>` 槽位饥饿，新增 `prioritizeTsnetPeers` 优先探测已配对及桌面/服务器节点，并补齐沙盒目录与 `NetMon.InjectEvent()` 网络切换通知。

---

## [v0.7.10] - 2026-11-24

> 统一里程碑整合版本（[#16](https://github.com/letrahoo/lework/pull/16)）。

### 新增
- **官方引擎品牌图标**：在桌面端与移动端全面上线 Claude（官方放射星标）、OpenAI Codex（官方花结）、Google Antigravity（四色渐变拱门）、Pi（三色标）、DeepSeek、Cursor、Trae 与 ACP 的官方矢量图标。
- **统一 Artifacts 产物查看器**：新增 `artifact.list` / `artifact.read` RPC 与严格路径安全边界校验，统一聚合 AGY Brain、Claude Plan/Artifact 与 Codex Plan 产物，提供产物面板与一键「确认执行方案」。
- **粘贴图片全端展示 & 手机端触控粘贴**：
  - 解析 AGY 原生 `USER_INPUT.media`（`.user_uploaded/*`）用户上传图片，带会话目录边界校验并支持纯图片无文字消息。
  - 对超过 260KB 的 Claude / Codex 内联高清截图自动生成并缓存缩略图，桌面端与手机端对话气泡均可直接展示并点击放大查看。
  - 补齐 Codex 历史会话中的 `input_image` 与暂存图片头解析。
  - 手机端输入框「添加图片」菜单新增触控入口 **「粘贴剪贴板图片」**；桌面端优化含图用户气泡宽度与多图预览排版。
- **仓库 Agent 协作规范**：新增 `AGENTS.md`、`CLAUDE.md` 与 `.github/pull_request_template.md`，固化多会话冲突预检与 PR 交付规范。

### 修复
- **停止按钮「终端已停但 UI 未停」同步修复**：停止本机终端会话（`host:*`）后立即切换为 `idle` 并广播，引入取消水位线防止 75 秒内因文件 mtime 回弹回 `running`；正确识别 Claude `[Request interrupted by user]` 与 AGY 中断状态并收敛未完成工具；客户端 `cancelActiveTurn()` 增加即时停止反馈与失败报错提示。
- **Codex 审批回复与会话模式生效**：修复 Codex 审批响应处理，并确保会话模式（Mode）在每轮执行中正确生效。
- **Hub 启动自动迁移老配置序列号主机名**：当既有 `config.json` 中的主机名仍为默认生成的序列号形式且等于 `os.hostname()` 时，启动自动迁移为友好的 macOS `ComputerName`，且绝不覆盖用户手动改过的名称。

---

## [v0.7.9] - 2026-11-24

### 新增
- **队列消息取消按钮**（[#9](https://github.com/letrahoo/lework/pull/9)）：
  - 新增 `session.cancelQueued` 协议与双端实现，支持按 `index` 取消单条或 `all: true` 一键清空。
  - Hub 托管会话精确移除待执行队列项；本机终端会话（`host:*`）安全移除 Lework 侧排队展示并给出明确提示，不误发中断信号打断当前执行轮次。
  - `QueuedPromptsCard` 为每条队列消息增加右侧 `×` 取消按钮，多条时展示 **「全部取消」**，输入框队列提示条同步提供快捷取消，支持乐观更新与失败回滚。

---

## [v0.7.8] - 2026-11-23

### 新增
- **输入框剪贴板粘贴图片**（[#10](https://github.com/letrahoo/lework/pull/10)）：
  - 新增跨平台 `readImagesFromClipboard()` 能力（JVM / Android / iOS）。
  - 桌面端在输入框拦截 `⌘V` / `Ctrl+V`，支持截屏/内存位图（兼容 macOS Retina `MultiResolutionImage`）、Finder 复制的图片文件以及 `image/*` 原始数据流；纯文本剪贴板完全透传原生文本粘贴。
  - 复用 Skia 缩略图与渐进压缩管线，自动校验引擎图片能力与单条 4 张上限。

---

## [v0.7.7] - 2026-11-23

### 新增
- **SubAgents 实时状态条与钻取巡检**（[#7](https://github.com/letrahoo/lework/pull/7)）：
  - 协议 `SessionMeta` 新增 `SubagentSummary` 字段，支持发现并同步 AGY 与 Claude Code 的子智能体状态。
  - 桌面端与移动端父会话内展示实时 **SubAgents 状态条**，支持点击打开只读弹窗查看子智能体完整执行记录。

---

## [v0.7.6] - 2026-11-23

### 新增
- **断网 / 频繁网络报错提示与一键无缝重试**（[#6](https://github.com/letrahoo/lework/pull/6)）：
  - 识别主机断网、连接中断与上游频繁网络错误，在时间线折叠重复报错（`×N`）并弹出结构化恢复横幅。
  - 提供一键 **「重试继续 / 重连并继续」**，自动重连并无缝续跑上一轮中断任务，保留未发出的草稿与附带图片不丢失。

---

## [v0.7.5] - 2026-11-23

### 变更
- **全量开启 macOS / iOS 自动 CI 编译检查**（[#8](https://github.com/letrahoo/lework/pull/8)）：
  - 在开源公开仓库恢复每次 PR 与 `main` 推送自动运行 `iOS KMP Framework & Native Bridge Link (macOS)` 检查，与 Linux、Android、Desktop 组成完整必检闭环。

---

## [v0.7.4] - 2026-11-23

### 新增
- **跨平台原生 Mermaid 图表渲染**（[#4](https://github.com/letrahoo/lework/pull/4)）：
  - 基于 Compose Canvas 原生实现 Everforest Dark 风格 Mermaid 渲染器（支持流程图、时序图、状态图、类图、ER 图、饼图），支持 **图表 / 源码** 切换、全屏缩放查看与流式输出安全兜底。

### 变更
- **桌面端侧边栏 Pin 与操作按钮体验优化**（[#5](https://github.com/letrahoo/lework/pull/5)）：
  - Pin 图标改为实心图钉样式（`LeworkPinIcon`）。
  - 会话行操作按钮改为仅鼠标悬停显示，顺序调整为 `[重命名] [归档] [置顶]`。

### 修复
- **macOS `launchd` 下 `lsof` 路径解析与单文件锁探测**（[#2](https://github.com/letrahoo/lework/pull/2)）：
  - 为 Hub 搜索路径和 macOS LaunchAgent `PATH` 补齐 `/usr/sbin:/sbin`，新增 `resolveLsofBin()`，移除 macOS 单文件 `lsof` 探测中不兼容的 `-b` 参数。

---

## [v0.7.3] - 2026-11-23

### 新增
- **本机直连识别、主机自定义重命名与 macOS 友好默认主机名**（[#3](https://github.com/letrahoo/lework/pull/3)）：
  - 桌面端优先走 `127.0.0.1` 回环地址并展示 **「本机直连」** 通道标识。
  - 桌面端侧边栏、设置页及移动端抽屉均支持给已配对主机设置自定义备注名（`PairedHost.customName`）。
  - 全新初始化的 macOS Hub 自动将类似序列号的 MDM 主机名替换为 `scutil --get ComputerName` 或硬件型号名称。

---

## [v0.7.2] - 2026-11-23

### 修复
- **行内代码链接可点击 & 中文标点尾缀裁剪**（[#1](https://github.com/letrahoo/lework/pull/1)）：
  - 支持点击 Markdown 行内代码中的 URL，自动裁剪裸链接末尾粘连的中文标点与括号。
- **通用 Git 托管平台 SSH 主机过滤**（[#1](https://github.com/letrahoo/lework/pull/1)）：
  - 桌面端 SSH 配对列表通用过滤 `User git` 及 `git.*` / `code.*` 代码托管别名。
- **PR 必检 CI 触发对齐**（[#1](https://github.com/letrahoo/lework/pull/1)）：
  - 移除 `.github/workflows/ci.yml` 中的 `paths-ignore`，确保纯文档/配置类 PR 也能正常触发必检项。

---

## [v0.7.1] - 2026-11-23

### 新增
- **正式开源首个公开版本**：
  - 以 Apache-2.0 协议公开发布，完成全历史敏感信息脱敏、中英双语 `README.md` / `README.zh-CN.md` 以及跨平台自动化发版流水线（macOS DMG + Android APK + `SHA256SUMS.txt`）。
  - 全端重绘 Lework 品牌 Logo（macOS `.icns`、iOS、Android 及应用内矢量标）。
  - 新增本地一键增量构建安装脚本 `pnpm desktop:install`（`scripts/desktop-install.sh`）。

---

[未发布 / Unreleased]: https://github.com/letrahoo/lework/compare/v0.15.2...HEAD
[v0.15.2]: https://github.com/letrahoo/lework/compare/v0.15.1...v0.15.2
[v0.15.1]: https://github.com/letrahoo/lework/compare/v0.15.0...v0.15.1
[v0.15.0]: https://github.com/letrahoo/lework/compare/v0.14.30...v0.15.0
[v0.14.30]: https://github.com/letrahoo/lework/compare/v0.14.29...v0.14.30
[v0.14.29]: https://github.com/letrahoo/lework/compare/v0.14.28...v0.14.29
[v0.14.28]: https://github.com/letrahoo/lework/compare/v0.14.27...v0.14.28
[v0.14.27]: https://github.com/letrahoo/lework/compare/v0.14.26...v0.14.27
[v0.14.26]: https://github.com/letrahoo/lework/compare/v0.14.25...v0.14.26
[v0.14.25]: https://github.com/letrahoo/lework/compare/v0.14.24...v0.14.25
[v0.14.24]: https://github.com/letrahoo/lework/compare/v0.14.23...v0.14.24
[v0.14.23]: https://github.com/letrahoo/lework/compare/v0.14.22...v0.14.23
[v0.14.22]: https://github.com/letrahoo/lework/compare/v0.14.21...v0.14.22
[v0.14.21]: https://github.com/letrahoo/lework/compare/v0.14.20...v0.14.21
[v0.14.20]: https://github.com/letrahoo/lework/compare/v0.14.19...v0.14.20
[v0.14.19]: https://github.com/letrahoo/lework/compare/v0.14.18...v0.14.19
[v0.14.18]: https://github.com/letrahoo/lework/compare/v0.14.17...v0.14.18
[v0.14.17]: https://github.com/letrahoo/lework/compare/v0.14.16...v0.14.17
[v0.14.16]: https://github.com/letrahoo/lework/compare/v0.14.15...v0.14.16
[v0.14.15]: https://github.com/letrahoo/lework/compare/v0.14.14...v0.14.15
[v0.14.14]: https://github.com/letrahoo/lework/compare/v0.14.13...v0.14.14
[v0.14.13]: https://github.com/letrahoo/lework/compare/v0.14.12...v0.14.13
[v0.14.12]: https://github.com/letrahoo/lework/compare/v0.14.11...v0.14.12
[v0.14.11]: https://github.com/letrahoo/lework/compare/v0.14.10...v0.14.11
[v0.14.10]: https://github.com/letrahoo/lework/compare/v0.14.9...v0.14.10
[v0.14.9]: https://github.com/letrahoo/lework/compare/v0.14.8...v0.14.9
[v0.14.8]: https://github.com/letrahoo/lework/compare/v0.14.7...v0.14.8
[v0.14.7]: https://github.com/letrahoo/lework/compare/v0.14.6...v0.14.7
[v0.14.6]: https://github.com/letrahoo/lework/compare/v0.14.5...v0.14.6
[v0.14.5]: https://github.com/letrahoo/lework/compare/v0.14.4...v0.14.5
[v0.14.4]: https://github.com/letrahoo/lework/compare/v0.14.3...v0.14.4
[v0.14.3]: https://github.com/letrahoo/lework/compare/v0.14.2...v0.14.3
[v0.14.2]: https://github.com/letrahoo/lework/compare/v0.14.1...v0.14.2
[v0.14.1]: https://github.com/letrahoo/lework/compare/v0.14.0...v0.14.1
[v0.14.0]: https://github.com/letrahoo/lework/compare/v0.13.14...v0.14.0
[v0.13.14]: https://github.com/letrahoo/lework/compare/v0.13.13...v0.13.14
[v0.13.13]: https://github.com/letrahoo/lework/compare/v0.13.12...v0.13.13
[v0.13.12]: https://github.com/letrahoo/lework/compare/v0.13.11...v0.13.12
[v0.13.11]: https://github.com/letrahoo/lework/compare/v0.13.10...v0.13.11
[v0.13.10]: https://github.com/letrahoo/lework/compare/v0.13.9...v0.13.10
[v0.13.9]: https://github.com/letrahoo/lework/compare/v0.13.8...v0.13.9
[v0.13.8]: https://github.com/letrahoo/lework/compare/v0.13.7...v0.13.8
[v0.13.7]: https://github.com/letrahoo/lework/compare/v0.13.6...v0.13.7
[v0.13.6]: https://github.com/letrahoo/lework/compare/v0.13.5...v0.13.6
[v0.13.5]: https://github.com/letrahoo/lework/compare/v0.13.4...v0.13.5
[v0.13.4]: https://github.com/letrahoo/lework/compare/v0.13.3...v0.13.4
[v0.13.3]: https://github.com/letrahoo/lework/compare/v0.13.2...v0.13.3
[v0.13.2]: https://github.com/letrahoo/lework/compare/v0.13.1...v0.13.2
[v0.13.1]: https://github.com/letrahoo/lework/compare/v0.13.0...v0.13.1
[v0.13.0]: https://github.com/letrahoo/lework/compare/v0.12.17...v0.13.0
[v0.12.17]: https://github.com/letrahoo/lework/compare/v0.12.16...v0.12.17
[v0.12.16]: https://github.com/letrahoo/lework/compare/v0.12.15...v0.12.16
[v0.12.15]: https://github.com/letrahoo/lework/compare/v0.12.14...v0.12.15
[v0.12.14]: https://github.com/letrahoo/lework/compare/v0.12.13...v0.12.14
[v0.12.13]: https://github.com/letrahoo/lework/compare/v0.12.12...v0.12.13
[v0.12.12]: https://github.com/letrahoo/lework/compare/v0.12.11...v0.12.12
[v0.12.11]: https://github.com/letrahoo/lework/compare/v0.12.10...v0.12.11
[v0.12.10]: https://github.com/letrahoo/lework/compare/v0.12.9...v0.12.10
[v0.12.9]: https://github.com/letrahoo/lework/compare/v0.12.8...v0.12.9
[v0.12.8]: https://github.com/letrahoo/lework/compare/v0.12.7...v0.12.8
[v0.12.7]: https://github.com/letrahoo/lework/compare/v0.12.6...v0.12.7
[v0.12.6]: https://github.com/letrahoo/lework/compare/v0.12.5...v0.12.6
[v0.12.5]: https://github.com/letrahoo/lework/compare/v0.12.4...v0.12.5
[v0.12.4]: https://github.com/letrahoo/lework/compare/v0.12.3...v0.12.4
[v0.12.3]: https://github.com/letrahoo/lework/compare/v0.12.2...v0.12.3
[v0.12.2]: https://github.com/letrahoo/lework/compare/v0.12.1...v0.12.2
[v0.12.1]: https://github.com/letrahoo/lework/compare/v0.12.0...v0.12.1
[v0.12.0]: https://github.com/letrahoo/lework/compare/v0.11.11...v0.12.0
[v0.11.11]: https://github.com/letrahoo/lework/compare/v0.11.10...v0.11.11
[v0.11.10]: https://github.com/letrahoo/lework/compare/v0.11.9...v0.11.10
[v0.11.9]: https://github.com/letrahoo/lework/compare/v0.11.8...v0.11.9
[v0.11.8]: https://github.com/letrahoo/lework/compare/v0.11.7...v0.11.8
[v0.11.7]: https://github.com/letrahoo/lework/compare/v0.11.6...v0.11.7
[v0.11.6]: https://github.com/letrahoo/lework/compare/v0.11.5...v0.11.6
[v0.11.5]: https://github.com/letrahoo/lework/compare/v0.11.4...v0.11.5
[v0.11.4]: https://github.com/letrahoo/lework/compare/v0.11.3...v0.11.4
[v0.11.3]: https://github.com/letrahoo/lework/compare/v0.11.2...v0.11.3
[v0.11.2]: https://github.com/letrahoo/lework/compare/v0.11.1...v0.11.2
[v0.11.1]: https://github.com/letrahoo/lework/compare/v0.11.0...v0.11.1
[v0.11.0]: https://github.com/letrahoo/lework/compare/v0.10.22...v0.11.0
[v0.10.22]: https://github.com/letrahoo/lework/compare/v0.10.21...v0.10.22
[v0.10.21]: https://github.com/letrahoo/lework/compare/v0.10.20...v0.10.21
[v0.10.20]: https://github.com/letrahoo/lework/compare/v0.10.19...v0.10.20
[v0.10.19]: https://github.com/letrahoo/lework/compare/v0.10.18...v0.10.19
[v0.10.18]: https://github.com/letrahoo/lework/compare/v0.10.17...v0.10.18
[v0.10.17]: https://github.com/letrahoo/lework/compare/v0.10.16...v0.10.17
[v0.10.16]: https://github.com/letrahoo/lework/compare/v0.10.15...v0.10.16
[v0.10.15]: https://github.com/letrahoo/lework/compare/v0.10.14...v0.10.15
[v0.10.14]: https://github.com/letrahoo/lework/compare/v0.10.13...v0.10.14
[v0.10.13]: https://github.com/letrahoo/lework/compare/v0.10.12...v0.10.13
[v0.10.12]: https://github.com/letrahoo/lework/compare/v0.10.11...v0.10.12
[v0.10.11]: https://github.com/letrahoo/lework/compare/v0.10.10...v0.10.11
[v0.10.10]: https://github.com/letrahoo/lework/compare/v0.10.9...v0.10.10
[v0.10.9]: https://github.com/letrahoo/lework/compare/v0.10.8...v0.10.9
[v0.10.8]: https://github.com/letrahoo/lework/compare/v0.10.7...v0.10.8
[v0.10.7]: https://github.com/letrahoo/lework/compare/v0.10.6...v0.10.7
[v0.10.6]: https://github.com/letrahoo/lework/compare/v0.10.5...v0.10.6
[v0.10.5]: https://github.com/letrahoo/lework/compare/v0.10.4...v0.10.5
[v0.10.4]: https://github.com/letrahoo/lework/compare/v0.10.3...v0.10.4
[v0.10.3]: https://github.com/letrahoo/lework/compare/v0.10.2...v0.10.3
[v0.10.2]: https://github.com/letrahoo/lework/compare/v0.10.1...v0.10.2
[v0.10.1]: https://github.com/letrahoo/lework/compare/v0.10.0...v0.10.1
[v0.10.0]: https://github.com/letrahoo/lework/compare/v0.9.23...v0.10.0
[v0.9.23]: https://github.com/letrahoo/lework/compare/v0.9.22...v0.9.23
[v0.9.22]: https://github.com/letrahoo/lework/compare/v0.9.21...v0.9.22
[v0.9.21]: https://github.com/letrahoo/lework/compare/v0.9.20...v0.9.21
[v0.9.20]: https://github.com/letrahoo/lework/compare/v0.9.19...v0.9.20
[v0.9.19]: https://github.com/letrahoo/lework/compare/v0.9.18...v0.9.19
[v0.9.18]: https://github.com/letrahoo/lework/compare/v0.9.17...v0.9.18
[v0.9.17]: https://github.com/letrahoo/lework/compare/v0.9.16...v0.9.17
[v0.9.16]: https://github.com/letrahoo/lework/compare/v0.9.15...v0.9.16
[v0.9.15]: https://github.com/letrahoo/lework/compare/v0.9.14...v0.9.15
[v0.9.14]: https://github.com/letrahoo/lework/compare/v0.9.13...v0.9.14
[v0.9.13]: https://github.com/letrahoo/lework/compare/v0.9.12...v0.9.13
[v0.9.12]: https://github.com/letrahoo/lework/compare/v0.9.11...v0.9.12
[v0.9.11]: https://github.com/letrahoo/lework/compare/v0.9.10...v0.9.11
[v0.9.10]: https://github.com/letrahoo/lework/compare/v0.9.9...v0.9.10
[v0.9.9]: https://github.com/letrahoo/lework/compare/v0.9.8...v0.9.9
[v0.9.8]: https://github.com/letrahoo/lework/compare/v0.9.7...v0.9.8
[v0.9.7]: https://github.com/letrahoo/lework/compare/v0.9.6...v0.9.7
[v0.9.6]: https://github.com/letrahoo/lework/compare/v0.9.5...v0.9.6
[v0.9.5]: https://github.com/letrahoo/lework/compare/v0.9.4...v0.9.5
[v0.9.4]: https://github.com/letrahoo/lework/compare/v0.9.3...v0.9.4
[v0.9.3]: https://github.com/letrahoo/lework/compare/v0.9.2...v0.9.3
[v0.9.2]: https://github.com/letrahoo/lework/compare/v0.9.1...v0.9.2
[v0.9.1]: https://github.com/letrahoo/lework/compare/v0.9.0...v0.9.1
[v0.9.0]: https://github.com/letrahoo/lework/compare/v0.8.23...v0.9.0
[v0.8.23]: https://github.com/letrahoo/lework/compare/v0.8.22...v0.8.23
[v0.8.22]: https://github.com/letrahoo/lework/compare/v0.8.21...v0.8.22
[v0.8.21]: https://github.com/letrahoo/lework/compare/v0.8.20...v0.8.21
[v0.8.20]: https://github.com/letrahoo/lework/compare/v0.8.19...v0.8.20
[v0.8.19]: https://github.com/letrahoo/lework/compare/v0.8.18...v0.8.19
[v0.8.18]: https://github.com/letrahoo/lework/compare/v0.8.17...v0.8.18
[v0.8.17]: https://github.com/letrahoo/lework/compare/v0.8.16...v0.8.17
[v0.8.16]: https://github.com/letrahoo/lework/compare/v0.8.15...v0.8.16
[v0.8.15]: https://github.com/letrahoo/lework/compare/v0.8.14...v0.8.15
[v0.8.14]: https://github.com/letrahoo/lework/compare/v0.8.13...v0.8.14
[v0.8.13]: https://github.com/letrahoo/lework/compare/v0.8.12...v0.8.13
[v0.8.12]: https://github.com/letrahoo/lework/compare/v0.8.11...v0.8.12
[v0.8.11]: https://github.com/letrahoo/lework/compare/v0.8.10...v0.8.11
[v0.8.10]: https://github.com/letrahoo/lework/compare/v0.8.9...v0.8.10
[v0.8.9]: https://github.com/letrahoo/lework/compare/v0.8.8...v0.8.9
[v0.8.8]: https://github.com/letrahoo/lework/compare/v0.8.7...v0.8.8
[v0.8.7]: https://github.com/letrahoo/lework/compare/v0.8.6...v0.8.7
[v0.8.6]: https://github.com/letrahoo/lework/compare/v0.8.5...v0.8.6
[v0.8.5]: https://github.com/letrahoo/lework/compare/v0.8.4...v0.8.5
[v0.8.4]: https://github.com/letrahoo/lework/compare/v0.8.3...v0.8.4
[v0.8.3]: https://github.com/letrahoo/lework/compare/v0.8.2...v0.8.3
[v0.8.2]: https://github.com/letrahoo/lework/compare/v0.8.1...v0.8.2
[v0.8.1]: https://github.com/letrahoo/lework/compare/v0.8.0...v0.8.1
[v0.8.0]: https://github.com/letrahoo/lework/compare/v0.7.15...v0.8.0
[v0.7.15]: https://github.com/letrahoo/lework/compare/v0.7.14...v0.7.15
[v0.7.14]: https://github.com/letrahoo/lework/compare/v0.7.13...v0.7.14
[v0.7.13]: https://github.com/letrahoo/lework/compare/v0.7.12...v0.7.13
[v0.7.12]: https://github.com/letrahoo/lework/compare/v0.7.11...v0.7.12
[v0.7.11]: https://github.com/letrahoo/lework/compare/v0.7.10...v0.7.11
[v0.7.10]: https://github.com/letrahoo/lework/compare/v0.7.9...v0.7.10
[v0.7.9]: https://github.com/letrahoo/lework/compare/v0.7.8...v0.7.9
[v0.7.8]: https://github.com/letrahoo/lework/compare/v0.7.7...v0.7.8
[v0.7.7]: https://github.com/letrahoo/lework/compare/v0.7.6...v0.7.7
[v0.7.6]: https://github.com/letrahoo/lework/compare/v0.7.5...v0.7.6
[v0.7.5]: https://github.com/letrahoo/lework/compare/v0.7.4...v0.7.5
[v0.7.4]: https://github.com/letrahoo/lework/compare/v0.7.3...v0.7.4
[v0.7.3]: https://github.com/letrahoo/lework/compare/v0.7.2...v0.7.3
[v0.7.2]: https://github.com/letrahoo/lework/compare/v0.7.1...v0.7.2
[v0.7.1]: https://github.com/letrahoo/lework/releases/tag/v0.7.1
