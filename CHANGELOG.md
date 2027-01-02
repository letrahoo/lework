# Changelog

**English** | [简体中文](./CHANGELOG.zh-CN.md)

All notable changes to **Lework** since its public open-source launch are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

---

## [v0.15.2] - 2027-01-02

### Added
- **支持在未连接主机界面打开设置并注册全局 lework 命令** ([#247](https://github.com/letrahoo/lework/pull/247))

---

## [v0.15.1] - 2027-01-02

### Changed
- **精简协作入口并只读校验协议产物** ([#245](https://github.com/letrahoo/lework/pull/245))

### Fixed
- **恢复被拒绝的 Claude 思考历史并补齐 0.15.0 稳定性修复** ([#246](https://github.com/letrahoo/lework/pull/246))

---

## [v0.15.0] - 2027-01-02

### Added
- **按引擎记住上次手选的模型** ([#242](https://github.com/letrahoo/lework/pull/242))
- **在远程项目目录选择器中新建目录** ([#243](https://github.com/letrahoo/lework/pull/243))
- **升级 ACP，支持按消息分支与单独停止子任务** ([#244](https://github.com/letrahoo/lework/pull/244))

---

## [v0.14.30] - 2026-12-31

### Fixed
- **preserve legacy evidence, blockers+waitingFor, and remove bulk clear switch** ([#241](https://github.com/letrahoo/lework/pull/241))

---

## [v0.14.29] - 2026-12-30

### Changed
- **极简重构专题体系（Markdown 简报 + 控制面 MCP，净减 4,600+ 行，老数据零丢失）** ([#240](https://github.com/letrahoo/lework/pull/240))

---

## [v0.14.28] - 2026-12-30

### Fixed
- **修复自定义外部模型服务被主机 CLI 授权门禁误拦的问题** ([#239](https://github.com/letrahoo/lework/pull/239))

---

## [v0.14.27] - 2026-12-30

### Fixed
- **避免 Markdown 示例误改专题进度** ([#238](https://github.com/letrahoo/lework/pull/238))

---

## [v0.14.26] - 2026-12-30

### Changed
- **移除专题新建会话手动目标选择并默认中性上下文** ([#237](https://github.com/letrahoo/lework/pull/237))

---

## [v0.14.25] - 2026-12-30

### Added
- **Control Plane MCP 支持读写专题结构化卡片并修复简报/轮次自动同步缺口** ([#236](https://github.com/letrahoo/lework/pull/236))

---

## [v0.14.24] - 2026-12-29

### Added
- **新增专题全自动实时进度同步与双端进度卡片** ([#235](https://github.com/letrahoo/lework/pull/235))

---

## [v0.14.23] - 2026-12-29

### Added
- **新增自闭环控制面 MCP（lework）并清理残留内部术语** ([#234](https://github.com/letrahoo/lework/pull/234))

---

## [v0.14.22] - 2026-12-29

### Added
- **补齐专题归属与依赖、进展和出处、会话增量同步** ([#233](https://github.com/letrahoo/lework/pull/233))

---

## [v0.14.21] - 2026-12-29

### Added
- **补齐专题角色自动推断、修复跳过注入并支持老会话一键同步上下文** ([#232](https://github.com/letrahoo/lework/pull/232))

---

## [v0.14.20] - 2026-12-29

### Added
- **新增专题（Work Topics）桌面与移动端完整交互（目录内与独立会话平权并列）** ([#231](https://github.com/letrahoo/lework/pull/231))

---

## [v0.14.19] - 2026-12-29

### Added
- **新增专题（Work Topics）P0 底座（协议、Hub 专题引擎与 KMP 分组模型）** ([#230](https://github.com/letrahoo/lework/pull/230))

---

## [v0.14.18] - 2026-12-28

### Added
- **优化冷启动开屏页无框沉浸布局与高对比度视觉层级** ([#229](https://github.com/letrahoo/lework/pull/229))

---

## [v0.14.17] - 2026-12-26

### Added
- **新增跨主机「待你处理」聚合直达条与连续处理返回流** ([#228](https://github.com/letrahoo/lework/pull/228))

---

## [v0.14.16] - 2026-12-26

### Fixed
- **加固 AGY 执行模式切换回退、避免失败偏好污染并向用户展示切换失败提示** ([#226](https://github.com/letrahoo/lework/pull/226))
- **移除「远程中继」文案，按实际连接地址准确显示连接方式** ([#227](https://github.com/letrahoo/lework/pull/227))

---

## [v0.14.15] - 2026-12-24

### Fixed
- **将 Codex 子任务归回主会话，修复 Fork 后误入子任务无法续聊** ([#225](https://github.com/letrahoo/lework/pull/225))

---

## [v0.14.14] - 2026-12-24

### Changed
- **规范真实引擎验证复用同目录并及时清理测试会话** ([#223](https://github.com/letrahoo/lework/pull/223))

### Fixed
- **自动过滤宿主机历史中的系统临时目录会话，避免干扰侧边栏** ([#224](https://github.com/letrahoo/lework/pull/224))

---

## [v0.14.13] - 2026-12-24

### Added
- **auto-approve built-in lework-browser MCP tools across engines** ([#222](https://github.com/letrahoo/lework/pull/222))

---

## [v0.14.12] - 2026-12-24

### Added
- **全端启用定稿的松绿底连笔 lw 图标** ([#221](https://github.com/letrahoo/lework/pull/221))

---

## [v0.14.11] - 2026-12-24

### Fixed
- **macOS 全屏时收回左上角窗口按钮占位** ([#220](https://github.com/letrahoo/lework/pull/220))

---

## [v0.14.10] - 2026-12-24

### Added
- **unlock jailed workspace ops, plugin artifacts, and per-subject push and automations** ([`aac837c`](https://github.com/letrahoo/lework/commit/aac837cb5de3a1305cdedf735dc563756cf15450))

---

## [v0.14.9] - 2026-12-24

### Changed
- **smart native-first fork routing, parallel engine startup, and fast query-aware compression** ([#217](https://github.com/letrahoo/lework/pull/217))

---

## [v0.14.8] - 2026-12-23

### Added
- **优化会话 Fork 为延迟关联草稿，发消息时按需压缩父节点记忆** ([#216](https://github.com/letrahoo/lework/pull/216))

---

## [v0.14.7] - 2026-12-23

### Fixed
- **harden family/non-owner session pipeline and add full-lifecycle E2E tests** ([`e7a3cce`](https://github.com/letrahoo/lework/commit/e7a3cce8a96df6951872f7334de63f0f80e327ad))

---

## [v0.14.6] - 2026-12-23

### Fixed
- **persist plugin and non-owner sessions across restarts and fix scoped restore** ([#214](https://github.com/letrahoo/lework/pull/214))

---

## [v0.14.5] - 2026-12-23

### Added
- **手机端回到前台自动检测剪贴板中的有效对话分享链接** ([#213](https://github.com/letrahoo/lework/pull/213))

---

## [v0.14.4] - 2026-12-23

### Added
- **优化移动端消息选择（支持整条消息全选、跨块跨消息与平滑上滑自动滚动）** ([#212](https://github.com/letrahoo/lework/pull/212))

---

## [v0.14.3] - 2026-12-23

### Added
- **在外部打开菜单中支持 GoLand** ([#211](https://github.com/letrahoo/lework/pull/211))

---

## [v0.14.2] - 2026-12-22

### Added
- **支持压缩上下文记忆后分叉新会话（全引擎 & 跨引擎）** ([#210](https://github.com/letrahoo/lework/pull/210))

---

## [v0.14.1] - 2026-12-22

### Fixed
- **桌面端图片预览复用 AI 压缩主图，移除 220px 过度压缩** ([#208](https://github.com/letrahoo/lework/pull/208))

---

## [v0.14.0] - 2026-12-22

### Added
- **generic plugin engineFamily parity and scoped session fork** ([#205](https://github.com/letrahoo/lework/pull/205))

---

## [v0.13.14] - 2026-12-22

### Fixed
- **修复 iOS 选完文件弹窗关闭但附件丢失，并统一原生弹窗与 5 MiB Base64 上限** ([#207](https://github.com/letrahoo/lework/pull/207))

---

## [v0.13.13] - 2026-12-22

### Fixed
- **修复打开多图和长会话时反复断连** ([#206](https://github.com/letrahoo/lework/pull/206))

---

## [v0.13.12] - 2026-12-22

### Added
- **侧栏去重、补充 PortalItem.icon 协议并优化插件首页 UI** ([#204](https://github.com/letrahoo/lework/pull/204))

---

## [v0.13.11] - 2026-12-22

### Added
- **add plugin WorkspaceScopeProvider with strict realpath root jail for non-owner viewers** ([#203](https://github.com/letrahoo/lework/pull/203))

---

## [v0.13.10] - 2026-12-22

### Added
- **支持在同一 Hub 内通过链接分享只读对话快照** ([#202](https://github.com/letrahoo/lework/pull/202))

---

## [v0.13.9] - 2026-12-21

### Fixed
- **稳定宿主会话主目录归属，并为移动端抽屉补齐自动定位与全文搜索** ([#194](https://github.com/letrahoo/lework/pull/194))
- **修复 iOS 切回前台后多台主机一直重连** ([#201](https://github.com/letrahoo/lework/pull/201))

---

## [v0.13.8] - 2026-12-21

### Added
- **手机设置支持 Tailscale 和飞书同时登录，恢复连接主机时的登录入口** ([#200](https://github.com/letrahoo/lework/pull/200))

---

## [v0.13.7] - 2026-12-21

### Fixed
- **在手机设置的主机栏补充「＋ 连接其他」入口** ([#199](https://github.com/letrahoo/lework/pull/199))

---

## [v0.13.6] - 2026-12-21

### Fixed
- **修复模式对齐问题并精简菜单为四档（自动 / 逐步确认 / 仅规划 / 免审批）** ([#198](https://github.com/letrahoo/lework/pull/198))

---

## [v0.13.5] - 2026-12-21

### Fixed
- **取消「通用 / 主目录」大兜底，按真实启动目录拆组并透出会话目录归属入口** ([#197](https://github.com/letrahoo/lework/pull/197))

---

## [v0.13.4] - 2026-12-21

### Fixed
- **修复后台热订阅排队切轮竞态导致用户消息漏显示** ([#196](https://github.com/letrahoo/lework/pull/196))

---

## [v0.13.3] - 2026-12-21

### Fixed
- **对齐官方三档权限模式（自动模式 / 请求确认 / Turbo 免审批）** ([#195](https://github.com/letrahoo/lework/pull/195))

---

## [v0.13.2] - 2026-12-20

### Fixed
- **恢复 iOS 退后台后的门户本地代理与内嵌 tsnet 通道** ([#193](https://github.com/letrahoo/lework/pull/193))

---

## [v0.13.1] - 2026-12-20

### Added
- **route app updates to App Store when listed or TestFlight app page otherwise** ([#191](https://github.com/letrahoo/lework/pull/191))

### Fixed
- **parse JSON and flow-array api-keys in CPA config auto-discovery** ([#192](https://github.com/letrahoo/lework/pull/192))

---

## [v0.13.0] - 2026-12-20

### Changed
- Maintenance and release updates.

---

## [v0.12.17] - 2026-12-20

### Added
- **Tailscale allowlist discovery, subject session isolation & viewerSubject context** ([#190](https://github.com/letrahoo/lework/pull/190))

---

## [v0.12.16] - 2026-12-20

### Fixed
- **新建会话默认选择「由 Codex 审批」** ([#187](https://github.com/letrahoo/lework/pull/187))

---

## [v0.12.15] - 2026-12-20

### Added
- **通知中心支持本机提醒与多通道离线推送** ([#182](https://github.com/letrahoo/lework/pull/182))

---

## [v0.12.14] - 2026-12-18

### Added
- **实现 Pi 双模自动检测（pi --mode rpc + 内嵌基线修复）、树形历史与工具 diff 渲染** ([#189](https://github.com/letrahoo/lework/pull/189))

---

## [v0.12.13] - 2026-12-18

### Added
- **补齐跨引擎压缩/分支/插话/多工作区控制与按能力裁剪 UI** ([#188](https://github.com/letrahoo/lework/pull/188))

---

## [v0.12.12] - 2026-12-18

### Added
- **接入真实 dsh --profile acp 适配器，补齐缓存历史、用量统计与子任务归属** ([#185](https://github.com/letrahoo/lework/pull/185))

---

## [v0.12.11] - 2026-12-18

### Added
- **接入 AGY 1.6 官方额度、轮次用量元信息与 7 档推理等级解析** ([#186](https://github.com/letrahoo/lework/pull/186))

---

## [v0.12.10] - 2026-12-18

### Added
- **桌面端重回前台且无其他状态时自动聚焦输入框** ([#178](https://github.com/letrahoo/lework/pull/178))
- **补齐 Codex app-server 实时工具项、用量、会话审批与动态模型/技能目录** ([#183](https://github.com/letrahoo/lework/pull/183))
- **拉齐 Claude ACP 0.108 推理等级、AskUserQuestion 交互、模式同步与实时用量** ([#184](https://github.com/letrahoo/lework/pull/184))

### Fixed
- **适配 AGY ask_question 终端交互、结构化时间线卡片与多选提交** ([#179](https://github.com/letrahoo/lework/pull/179))
- **支持异步提问选项和自填回答，保留当前任务与草稿** ([#180](https://github.com/letrahoo/lework/pull/180))
- **使用 Xcode 26 恢复 TestFlight 自动上传并确认内部测试状态** ([#181](https://github.com/letrahoo/lework/pull/181))

---

## [v0.12.9] - 2026-12-18

### Fixed
- **优化桌面端全局搜索弹窗排版与筛选栏视觉层级** ([#177](https://github.com/letrahoo/lework/pull/177))

---

## [v0.12.8] - 2026-12-18

### Fixed
- **修复列表缩进代码块与围栏闭合导致的奇偶反转渲染** ([#176](https://github.com/letrahoo/lework/pull/176))

---

## [v0.12.7] - 2026-12-18

### Added
- **自动内联嵌入本地图片缩略图预览** ([#175](https://github.com/letrahoo/lework/pull/175))

---

## [v0.12.6] - 2026-12-17

### Added
- **抽离通用插件宿主与 HealthKit 能力契约，移除私有业务硬编码** ([#173](https://github.com/letrahoo/lework/pull/173))

---

## [v0.12.5] - 2026-12-17

### Fixed
- **按当前主机隔离 Levi 首页、快捷操作与单轮授权** ([#168](https://github.com/letrahoo/lework/pull/168))

---

## [v0.12.4] - 2026-12-17

### Changed
- **明确宿主与插件分层边界及跨仓触发规则** ([#171](https://github.com/letrahoo/lework/pull/171))

### Fixed
- **持久化 Levi 首页置顶应用并按主机与角色隔离** ([#167](https://github.com/letrahoo/lework/pull/167))
- **修复 macOS 微信输入法退格重复复制与 IME 组合态回写竞态** ([#170](https://github.com/letrahoo/lework/pull/170))

---

## [v0.12.3] - 2026-12-17

### Fixed
- **自动接续健康数据，回填后建议同步日期（LEV-80）** ([#165](https://github.com/letrahoo/lework/pull/165))
- **从 Levi 首页打开应用后自动收起首页（LEV-78）** ([#164](https://github.com/letrahoo/lework/pull/164))

---

## [v0.12.2] - 2026-12-17

### Fixed
- **补充 Apple 健康数据的用途说明** ([#161](https://github.com/letrahoo/lework/pull/161))
- **切后台保留 Hub 连接，修复切回后重连卡住** ([#166](https://github.com/letrahoo/lework/pull/166))

---

## [v0.12.1] - 2026-12-15

### Added
- **支持仅在应用内打开的独立登录窗口（LEV-72）** ([#160](https://github.com/letrahoo/lework/pull/160))

---

## [v0.12.0] - 2026-12-15

### Added
- **Levi 首页、单轮授权、家庭隔离与操作回执** ([#153](https://github.com/letrahoo/lework/pull/153))
- **在健康门户原生同步 Apple 健康历史与增量** ([#157](https://github.com/letrahoo/lework/pull/157))

### Changed
- **常规 PR 默认开启 auto-merge（merge 方式），高风险改动保留手动合并** ([#152](https://github.com/letrahoo/lework/pull/152))
- **按端执行检查，大版本全量验证，独立 TestFlight 并保护发布** ([#158](https://github.com/letrahoo/lework/pull/158))

### Fixed
- **防止超长 Codex 命令把审批按钮顶出屏幕** ([#151](https://github.com/letrahoo/lework/pull/151))
- **显示连接器确认，避免会话一直停在「思考中」** ([#154](https://github.com/letrahoo/lework/pull/154))
- **修复 Codex 继续执行时状态消失、结束后仍显示思考中** ([#155](https://github.com/letrahoo/lework/pull/155))
- **隐藏会话列表和历史回放中的 Guardian 内部审批记录** ([#156](https://github.com/letrahoo/lework/pull/156))
- **让 Codex 进度逐条追加到正文，保留每条消息** ([#159](https://github.com/letrahoo/lework/pull/159))

---

## [v0.11.11] - 2026-12-15

### Fixed
- **avoid duplicate iOS Release framework link and skip brew auto-update** ([#150](https://github.com/letrahoo/lework/pull/150))

---

## [v0.11.10] - 2026-12-14

### Fixed
- **Mac 侧栏隐藏「应用与服务」，保留插件快捷操作** ([#148](https://github.com/letrahoo/lework/pull/148))
- **对齐设置搜索框的图标、文字与光标** ([#149](https://github.com/letrahoo/lework/pull/149))

---

## [v0.11.9] - 2026-12-14

### Added
- **精简手机与桌面设置入口，支持双击顶栏切换全屏** ([#145](https://github.com/letrahoo/lework/pull/145))

---

## [v0.11.8] - 2026-12-14

### Added
- **按主机管理浏览器、模型服务和 Hub 更新** ([#146](https://github.com/letrahoo/lework/pull/146))

### Changed
- **默认创建正式 PR，CI 全绿后自动合并** ([#144](https://github.com/letrahoo/lework/pull/144))

### Fixed
- **按模型显示推理等级，支持 GPT-6.3 Astra 七档选择** ([#143](https://github.com/letrahoo/lework/pull/143))
- **对齐三档审批方式，支持会话完全访问** ([#147](https://github.com/letrahoo/lework/pull/147))

---

## [v0.11.7] - 2026-12-14

### Changed
- **drop materialIconsExtended, move TestFlight CI to 14GB runner, and gate on App changes** ([#141](https://github.com/letrahoo/lework/pull/141))

### Fixed
- **在手机和桌面查看 Lework Hub 主机上的图片** ([#142](https://github.com/letrahoo/lework/pull/142))

---

## [v0.11.6] - 2026-12-14

### Added
- **新增「由 Codex 审批」，保留免审批的权限边界** ([#140](https://github.com/letrahoo/lework/pull/140))

---

## [v0.11.5] - 2026-12-14

### Added
- **全部主机侧边栏按主机分块隔离项目列表** ([#137](https://github.com/letrahoo/lework/pull/137))
- **将设置改为可搜索的左侧分类导航** ([#139](https://github.com/letrahoo/lework/pull/139))

### Fixed
- **分开显示进度和最终答复，统一实时消息与历史回放** ([#138](https://github.com/letrahoo/lework/pull/138))

---

## [v0.11.4] - 2026-12-14

### Fixed
- **收紧主机切换面板与已配对主机列表的行高间距** ([#136](https://github.com/letrahoo/lework/pull/136))

---

## [v0.11.3] - 2026-12-14

### Fixed
- **明确模式生效时机，支持停止本轮后按新模式继续** ([#135](https://github.com/letrahoo/lework/pull/135))

---

## [v0.11.2] - 2026-12-14

### Fixed
- **give in-process Kotlin/Native iOS Release link a 5 GB Gradle heap** ([#134](https://github.com/letrahoo/lework/pull/134))

---

## [v0.11.1] - 2026-12-12

### Added
- **add mobile in-app portal WebView over embedded tsnet CONNECT proxy** ([#133](https://github.com/letrahoo/lework/pull/133))

---

## [v0.11.0] - 2026-12-12

### Changed
- **bump unified version baseline to 0.11.0** ([#132](https://github.com/letrahoo/lework/pull/132))

---

## [v0.10.22] - 2026-12-11

### Fixed
- **sync IOS_APP_STORE provisioning profile via ASC API to avoid CI cert leaks** ([#128](https://github.com/letrahoo/lework/pull/128))
- **keep hourly and daily usage time labels on a single line** ([#129](https://github.com/letrahoo/lework/pull/129))
- **tune iOS TestFlight release memory/cache and decouple publish-release** ([#130](https://github.com/letrahoo/lework/pull/130))
- **restore managed session token usage metrics and fix Ego Lite MCP screenshot/reuse** ([#131](https://github.com/letrahoo/lework/pull/131))

---

## [v0.10.21] - 2026-12-11

### Added
- **switch iOS/macOS Bundle IDs to com.letra.lework and add TestFlight CI support** ([#126](https://github.com/letrahoo/lework/pull/126))

---

## [v0.10.20] - 2026-12-11

### Added
- **parallel HTTP Range resumable updater, progress-aware retry & system proxy support** ([#125](https://github.com/letrahoo/lework/pull/125))

---

## [v0.10.19] - 2026-12-11

### Added
- **add pluggable browser providers and unified Hub Streamable HTTP MCP bridge** ([#121](https://github.com/letrahoo/lework/pull/121))

---

## [v0.10.18] - 2026-12-10

### Added
- **multi-host scheduled automations, target host routing & local-time timezone conversion** ([#124](https://github.com/letrahoo/lework/pull/124))

---

## [v0.10.17] - 2026-12-10

### Added
- **support moving sessions across project directories** ([#122](https://github.com/letrahoo/lework/pull/122))

---

## [v0.10.16] - 2026-12-10

### Added
- **Hub plugin architecture, role-bound pairing RBAC & capability-driven UI (LEV-54, LEV-55)** ([#120](https://github.com/letrahoo/lework/pull/120))
- **semantic theme decoupling & WCAG AAA high-contrast dark/light themes (LEV-53)** ([#119](https://github.com/letrahoo/lework/pull/119))

---

## [v0.10.15] - 2026-12-10

### Fixed
- **skip empty Codex rollouts, auto-migrate legacy home workspaceRoots, and omit container parents** ([#118](https://github.com/letrahoo/lework/pull/118))

---

## [v0.10.14] - 2026-12-10

### Fixed
- **harden macOS launchd service install/cutover and local status probe** ([#116](https://github.com/letrahoo/lework/pull/116))

---

## [v0.10.13] - 2026-12-10

### Fixed
- **修复引擎交接期间取消和重启设置恢复** ([#115](https://github.com/letrahoo/lework/pull/115))

---

## [v0.10.12] - 2026-12-10

### Added
- **integrated bottom terminal dock with auto engine task resume** ([#108](https://github.com/letrahoo/lework/pull/108))

---

## [v0.10.11] - 2026-12-10

### Added
- **zero-source Hub runtime bundles & client-driven remote self-upgrade with auto-rollback** ([#102](https://github.com/letrahoo/lework/pull/102))

---

## [v0.10.10] - 2026-12-10

### Added
- **切换引擎时保留任务并自动交接上下文** ([#113](https://github.com/letrahoo/lework/pull/113))

---

## [v0.10.9] - 2026-12-10

### Added
- **support aggregated all-hosts and per-host usage dashboard** ([#111](https://github.com/letrahoo/lework/pull/111))

---

## [v0.10.8] - 2026-12-10

### Fixed
- **auto-restart AGY session worker and resume conversation on account switch** ([#110](https://github.com/letrahoo/lework/pull/110))

---

## [v0.10.7] - 2026-12-10

### Fixed
- **simplify multi-host sidebar header to single-line online ratio badge** ([#107](https://github.com/letrahoo/lework/pull/107))

---

## [v0.10.6] - 2026-12-10

### Added
- **integrate GitHub PR status, reviews, diff and CI checks** ([#105](https://github.com/letrahoo/lework/pull/105))

---

## [v0.10.5] - 2026-12-10

### Fixed
- **isolate top-level host workspace state during multi-host pairing** ([#103](https://github.com/letrahoo/lework/pull/103))

---

## [v0.10.4] - 2026-12-10

### Fixed
- **prevent sidebar scroll jump on reopen and group expand** ([#100](https://github.com/letrahoo/lework/pull/100))

---

## [v0.10.3] - 2026-12-10

### Fixed
- **probe AGY CLI auth readiness via agy models with shared catalog cache** ([#99](https://github.com/letrahoo/lework/pull/99))

---

## [v0.10.2] - 2026-12-10

### Fixed
- **show host badges and cross-host routing in mobile multi-host workspace** ([#97](https://github.com/letrahoo/lework/pull/97))

---

## [v0.10.1] - 2026-12-10

### Added
- **change global show/hide hotkey to Cmd+Shift+E (⇧⌘E)** ([#95](https://github.com/letrahoo/lework/pull/95))

---

## [v0.10.0] - 2026-12-10

### Changed
- **add post-merge worktree cleanup rules and safety guardrails** ([#96](https://github.com/letrahoo/lework/pull/96))
- **bump baseline to 0.10.0 and fix iOS Release Kotlin/Native heap OOM** ([#94](https://github.com/letrahoo/lework/pull/94))

---

## [v0.9.23] - 2026-12-09

### Added
- **Apple Developer signing & notarization, Dev/Beta preview (#37), and version governance (#66)** ([#92](https://github.com/letrahoo/lework/pull/92))

---

## [v0.9.22] - 2026-12-09

### Fixed
- **bundle embedded lework-tsnet in macOS app and harden desktop mesh lifecycle** ([#90](https://github.com/letrahoo/lework/pull/90))

---

## [v0.9.21] - 2026-12-09

### Added
- **add unread completion badges, filter bar, and Dock counter for finished sessions** ([#89](https://github.com/letrahoo/lework/pull/89))

---

## [v0.9.20] - 2026-12-08

### Added
- **add today token usage dimension, hourly breakdown, and yesterday comparison** ([#87](https://github.com/letrahoo/lework/pull/87))

---

## [v0.9.19] - 2026-12-08

### Fixed
- **clear host-scoped draft and attachments when sending prompts** ([#85](https://github.com/letrahoo/lework/pull/85))
- **keep sidebar session order stable across clicks and live updates** ([#86](https://github.com/letrahoo/lework/pull/86))

---

## [v0.9.18] - 2026-12-08

### Added
- **support minimizing update progress dialog during download** ([#84](https://github.com/letrahoo/lework/pull/84))

---

## [v0.9.17] - 2026-12-08

### Added
- **Unified Multi-Host Workspace with Zero-ms Routing & Stream Isolation** ([#82](https://github.com/letrahoo/lework/pull/82)):
  - Introduced a unified multi-host workspace architecture in the KMP client, enabling seamless cross-host monitoring and zero-ms switching across connected Lework Hub hosts without tearing down active streams or mixing host state.

---

## [v0.9.16] - 2026-12-08

### Added
- **Explicit UI Markers for Manually Cancelled Turns** ([#81](https://github.com/letrahoo/lework/pull/81)):
  - Surfaced persistent timeline markers and composer notices across Hub host-history parsers (`claude`, `codex`, `agy`, `dsh`) and all clients whenever a running turn is manually cancelled, preventing accidental resumes of intentionally stopped work.

### Fixed
- **Isolate Queued Prompt Inline Editor from Desktop Selection Shortcuts** ([#80](https://github.com/letrahoo/lework/pull/80)):
  - Prevented Desktop's outer `ConversationStreamView` preview key handler (`⌘A` / `Ctrl+A`) from hijacking text selection inside `QueuedPromptInlineEditor`.

---

## [v0.9.15] - 2026-12-08

### Added
- **Local/Remote Project Directory Picker & Exact Subdirectory Grouping** ([#79](https://github.com/letrahoo/lework/pull/79)):
  - Added native macOS `NSOpenPanel` (with Swing fallback) directory picking for local Desktop Hubs and an in-app encrypted remote directory browser (`~` shortcuts, path jump, parent navigation, Git badges) for remote/cloud Hubs and Mobile, paired with exact subdirectory project grouping.

---

## [v0.9.14] - 2026-12-04

### Added
- **Desktop Cross-Message Shift Selection, Universal Markdown Table Copy & Everforest Context Menu** ([#78](https://github.com/letrahoo/lework/pull/78)):
  - Replaced isolated per-message `SelectionContainer`s with a draw-phase `ConversationSelectionController` supporting cross-message drag/Shift range selection, edge auto-scroll, double/triple-click selection, structured Markdown table copy, and an Everforest Dark context menu.

---

## [v0.9.13] - 2026-12-04

### Added
- **Scheduled Automations with Worktree Isolation & Smart Triage Inbox** ([#77](https://github.com/letrahoo/lework/pull/77)):
  - Delivered end-to-end Scheduled Automations and a Smart Triage Inbox across Protocol, Hub (`hubd`), CLI, and Compose Multiplatform Desktop/Mobile clients with Git worktree isolation for background runs.

---

## [v0.9.12] - 2026-12-02

### Added
- **Move Execution Mode Menu from Model Picker to Composer Bar** ([#76](https://github.com/letrahoo/lework/pull/76)):
  - Moved the Agent execution mode selector (`Auto`, `Auto-edit`, `Plan-only`, `Step-by-step`, `No-approval`) from `DesktopModelPickerDialog` into a dedicated composer bar chip so the model picker stays focused on engine, model, and reasoning effort.

---

## [v0.9.11] - 2026-12-02

### Added
- **Unified Desktop Top Chrome, Zero-Jump Drawer Toggles & Session Switcher** ([#75](https://github.com/letrahoo/lework/pull/75)):
  - Enabled seamless macOS full-window transparent titlebar drag areas, removed redundant top chrome dividers across all three panes, anchored the `⌘B` sidebar toggle in a zero-jump position next to the traffic lights, and added session history navigation.

---

## [v0.9.10] - 2026-12-02

### Added
- **Structured Diff Review, Inline Comments, Git/Worktree Workflow & Desktop External Opener** ([#70](https://github.com/letrahoo/lework/pull/70)):
  - Shipped Phase 1 of Lework's structured diff review and Git/Worktree workflow across Protocol, Hub, and Desktop/Android/iOS clients, featuring unified and side-by-side Everforest Dark diff views, inline review comments, and Desktop external editor/tool opening.
- **Desktop Resizable Left Sidebar with Minimum-Width Auto-Collapse** ([#73](https://github.com/letrahoo/lework/pull/73)):
  - Added 1:1 drag-resizing (`220dp`–`480dp`) with a `10dp` hit zone, native horizontal resize cursor, guaranteed `320dp` workspace room, and reversible hysteresis auto-collapse below minimum width.
- **Lightweight Session Pinning in Mobile Drawer** ([#69](https://github.com/letrahoo/lework/pull/69)):
  - Added pin/unpin controls to the mobile session context menu and a compact pinned section at the top of `SessionDrawer`, reusing `ConsoleState.pinnedSessionIds` persistence.

### Fixed
- **Group Mounted Home Directories (`/data00/home/<user>`) into General / Home** ([#71](https://github.com/letrahoo/lework/pull/71)):
  - Detected `home`/`users` segments within the first 3 path levels so mounted devbox home directories no longer appear as spurious username project groups.
- **Keep Sidebar Project Groups in Stable Name Order** ([#72](https://github.com/letrahoo/lework/pull/72)):
  - Fixed sidebar project group ordering by project name (with the fallback group last) so groups stop jumping whenever sessions start, finish, or update.
- **Friendly Hub Upgrade Hint for Queued Prompt Actions on Older Hubs** ([#74](https://github.com/letrahoo/lework/pull/74)):
  - Surfaced a clear upgrade prompt instead of raw `METHOD_NOT_FOUND` errors when triggering `session.editQueued` or `session.sendQueuedNow` against an older Hub.

---

## [v0.9.9] - 2026-11-30

### Fixed
- **Inline Update Checks Inside Mobile Drawer Without Closing It** ([#68](https://github.com/letrahoo/lework/pull/68)):
  - Kept the mobile navigation drawer open while checking for updates inline instead of forcefully collapsing the drawer and interrupting with modal dialogs for up-to-date or error states.

---

## [v0.9.8] - 2026-11-30

### Added
- **Concise Prefix-Free Claude-Style AI Session Naming** ([#67](https://github.com/letrahoo/lework/pull/67)):
  - Replaced verbose `<Scope>-<Module>-<Feature>` auto-title prefixes with concise, prefix-free Claude-style AI session titles across Hub (`session-title.ts`) and clients.

---

## [v0.9.7] - 2026-11-30

### Added
- **Edit & Send Immediately for Queued Prompts** ([#65](https://github.com/letrahoo/lework/pull/65)):
  - Added `session.editQueued` and `session.sendQueuedNow` RPCs and full Desktop/Mobile UI controls so queued prompts can be edited inline or dispatched immediately while respecting read-only `host:*` session boundaries.

---

## [v0.9.6] - 2026-11-29

### Fixed
- **Narrow Mobile Update Dialog Layout & Markdown Table Backtick Parsing** ([#64](https://github.com/letrahoo/lework/pull/64)):
  - Made `AppUpdateDialog` responsive on narrow Android screens via `BoxWithConstraints` and fixed Markdown table parsing when cells contain inline code backticks.

---

## [v0.9.5] - 2026-11-29

### Changed
- **Stamp Latest Git Release Version in `ios-install.sh`** ([#63](https://github.com/letrahoo/lework/pull/63)):
  - Automatically stamped the latest Git release version into local iOS builds so sideloaded devices report the actual patch version instead of stale `Info.plist` baselines.

---

## [v0.9.4] - 2026-11-29

### Added
- **Android In-App APK Self-Update** ([#62](https://github.com/letrahoo/lework/pull/62)):
  - Added one-click in-app APK downloading, checksum verification, and native package installer handoff on Android (`AndroidReleaseUpdater.kt`).

---

## [v0.9.3] - 2026-11-28

### Added
- **Local File Attachments Across Desktop, Android & iOS** ([#61](https://github.com/letrahoo/lework/pull/61)):
  - Added end-to-end picking and sending of local file attachments (documents, PDFs, source files, logs, archives; up to 4 files × 5 MB per message) across Protocol, Hub, and all client platforms.

---

## [v0.9.2] - 2026-11-27

### Added
- **Simplified Mobile Composer Action Icons & Context-Aware Placeholder** ([#60](https://github.com/letrahoo/lework/pull/60)):
  - Streamlined the mobile composer bottom action bar to match Desktop's compact hierarchy and reclaim ~120dp of horizontal space on portrait phones.

### Changed
- **Pinned Android Release Signing Across CI & Local Builds** ([#57](https://github.com/letrahoo/lework/pull/57)):
  - Standardized signed Android Release APK builds in GitHub Actions and local Gradle runs so in-place upgrades preserve embedded `tsnet` identity, paired hosts, and keystore credentials.

### Fixed
- **Sidebar Control Alignment & Mobile Drawer Chrome Cleanup** ([#59](https://github.com/letrahoo/lework/pull/59)):
  - Fixed project group header right-alignment across Mobile and Desktop by removing conflicting double-weight modifiers and decluttering drawer controls.

---

## [v0.9.1] - 2026-11-27

### Added
- **Persist `tsnet` Device Identity Across Reinstalls & Self-Heal State** ([#58](https://github.com/letrahoo/lework/pull/58)):
  - Persisted embedded `tsnet` Tailscale `MachineKey`/`NodeKey` across iOS reinstalls and crashes (`TsnetIdentityVault.kt`), eliminating node churn and stale mobile peer forwarders.

---

## [v0.9.0] - 2026-11-27

### Added
- **Lework Hub Host Switcher, Non-Destructive Pairing & 8-Principle UX Polish** ([#55](https://github.com/letrahoo/lework/pull/55)):
  - Unified Desktop and Mobile host switchers around the `Lework Hub 主机` + `＋ 连接其他` layout with non-destructive pairing flows and documented [docs/UX_PRINCIPLES.md](docs/UX_PRINCIPLES.md).
- **Structured Auto Titles, Spinning Loading Indicators & Project-First Sidebar UX** ([#54](https://github.com/letrahoo/lework/pull/54)):
  - Replaced static running dots with spinning sidebar activity indicators and rolled out project-first session grouping across Desktop and Mobile.
- **Unrestricted Host File Preview & Multi-Language Syntax Highlighting** ([#53](https://github.com/letrahoo/lework/pull/53)):
  - Lifted workspace-root restrictions for safe read-only host file previews (`workspace.readFile`) while preserving symlink, binary, and size safeguards, and added multi-language syntax highlighting.
- **Read-Only `/skills` & `/skill` Inspection in Embedded Pi Sessions** ([#52](https://github.com/letrahoo/lework/pull/52)):
  - Added live discovery and verbatim inspection of `~/.agents/skills` inside embedded Pi sessions via `/skills` and `/skill <name>`.

### Changed
- **Milestone Release `v0.9.0`** ([#56](https://github.com/letrahoo/lework/pull/56)):
  - Synced unified cross-platform milestone version metadata to `0.9.0`.

---

## [v0.8.23] - 2026-11-27

### Added
- **Native AGY ACP Parity, Slash Commands, 8-Principle UX Overhaul & Strict Session Isolation** ([#51](https://github.com/letrahoo/lework/pull/51)):
  - Delivered native AGY ACP parity, interactive slash command support, comprehensive 8-principle UX refinements, and multi-DB/cross-session isolation hardening.

---

## [v0.8.22] - 2026-11-27

### Fixed
- **Hide Draft Badge & Preview for Currently Active Session** ([#50](https://github.com/letrahoo/lework/pull/50)):
  - Suppressed `[Draft]` badges and draft previews on the currently focused session (and the active new-session composer) so draft indicators only appear after switching away.

---

## [v0.8.21] - 2026-11-27

### Fixed
- **Strict AGY Session Isolation Across Terminal Bridge, `stream-json` & Desktop Warm Subscriptions** ([#49](https://github.com/letrahoo/lework/pull/49)):
  - Eliminated cross-session leakage of task steps, live progress, approvals, and messages between AGY sessions sharing the same workspace directory.

---

## [v0.8.20] - 2026-11-27

### Added
- **GitHub Release Update Notifier & Desktop One-Click DMG Updater** ([#48](https://github.com/letrahoo/lework/pull/48)):
  - Added cross-platform SemVer update checking (`AppReleaseUpdate.kt`) with GitHub API rate-limit resilience and one-click DMG download and installation on macOS Desktop.

---

## [v0.8.19] - 2026-11-27

### Added
- **Per-Session Drafts, In-App Local File Preview, Auto-Focus Composer & Session Shortcuts** ([#47](https://github.com/letrahoo/lework/pull/47)):
  - Isolated unsent text drafts and pending image attachments per session (with sidebar/drawer draft indicators), added in-app file preview, composer auto-focus, and Desktop session shortcuts.

---

## [v0.8.18] - 2026-11-27

### Changed
- **Bilingual System Architecture Diagrams & Overview** ([#46](https://github.com/letrahoo/lework/pull/46)):
  - Added reproducible Everforest Dark bilingual architecture diagrams (`docs/architecture/diagram.html`) and updated both English and Chinese READMEs with comprehensive architecture documentation.

---

## [v0.8.17] - 2026-11-27

### Added
- **Explicit Multi-Host Picker for Tailscale `tsnet` Discovery** ([#45](https://github.com/letrahoo/lework/pull/45)):
  - Replaced blind first-responder auto-connect in `searchAndConnectViaTsnet()` with an explicit picker listing all discovered online Lework Hubs on the Tailscale tailnet.

---

## [v0.8.16] - 2026-11-27

### Added
- **Upgrade `tailscale.com` to `v1.104.7` & Desktop Global `lework` CLI Registration** ([#43](https://github.com/letrahoo/lework/pull/43)):
  - Upgraded `tsnet-bridge` (`tailscale.com` `v1.104.7`, Go `1.27.4`) to fix TLS 1.3 `MetaCert` custom IP DERP handshakes and added one-click global `lework` CLI registration from Desktop.

---

## [v0.8.15] - 2026-11-27

### Fixed
- **Execution Steps Card Lifecycle, Stale Plan Cleanup & Serialized Cancel/Prompt** ([#44](https://github.com/letrahoo/lework/pull/44)):
  - Properly transitioned `ExecutionStepsCard` out of active styling when sessions stop or fail, cleared stale plans across turns, and serialized cancel-then-prompt sequences.

---

## [v0.8.14] - 2026-11-27

### Fixed
- **Desktop Local Hub TLS Certificate Path for Zero-Config Direct Connect** ([#42](https://github.com/letrahoo/lework/pull/42)):
  - Aligned `JvmDesktopRuntime.seedLocalMacHubIfAvailable()` to read `~/.lework/tls/hub-cert.pem` instead of `~/.lework/tls/cert.pem`, restoring automatic local Hub credential discovery on first launch.

---

## [v0.8.13] - 2026-11-27

### Added
- **Redesigned `InlineApprovalBanner` with Refined Everforest Adaptive Options** ([#41](https://github.com/letrahoo/lework/pull/41)):
  - Redesigned the shared Desktop/Mobile inline approval bar with a clean Everforest Dark card container and adaptive option layout that prevents horizontal clipping on long multi-option prompts.

---

## [v0.8.12] - 2026-11-27

### Fixed
- **Canonical Low-to-Max Reasoning Effort Ordering** ([#40](https://github.com/letrahoo/lework/pull/40)):
  - Sorted model reasoning effort options (`low` → `medium` → `high` → `xhigh` / `max`) consistently across Hub and Client instead of inheriting arbitrary CLI recommendation orders.

---

## [v0.8.11] - 2026-11-27

### Fixed
- **Multi-Term Model Search, Namespace-Stripped Family Chips & Filter Dialog Auto-Refresh** ([#39](https://github.com/letrahoo/lework/pull/39)):
  - Supported space/slash-delimited multi-term matching in `⌘K` and model filter search, stripped provider namespace prefixes when grouping model family chips, and auto-refreshed the filter dialog.

---

## [v0.8.10] - 2026-11-26

### Fixed
- **Preserve Split Streaming Replies Across Pagination & Hydrate AGY Full Transcript** ([#36](https://github.com/letrahoo/lework/pull/36)):
  - Expanded Hub's per-session in-memory event buffer (`MAX_EVENTS_PER_SESSION`) from `5,000` to `20,000` and updated `sliceSessionWindow` (`snapStartToIntactItems` / `snapEndToIntactItems`) so initial loads, reverse pagination (`beforeSeq`), and search-jump slices (`aroundSeq`) never cut through the middle of a streaming `message.assistant.delta` / `reasoning.delta` or `tool.call` / `tool.update` sequence.
  - Replaced drop-by-ID deduplication in `ConsoleStore.loadOlderHistory` with `mergePrependedOlderItems`, losslessly stitching split Assistant/Reasoning/Tool items across page boundaries while remaining idempotent on retries.
  - Added lazy hydration from AGY's companion `transcript_full.jsonl` whenever `transcript.jsonl` contains `truncated_fields` or `<truncated N bytes>` placeholders, and included full-transcript mtime/size in host-history cache keys.

---

## [v0.8.9] - 2026-11-26

### Fixed
- **Desktop Composer `Shift + Enter` Newline, Search Term Highlighting & Auto-Select on Reopen** ([#35](https://github.com/letrahoo/lework/pull/35)):
  - Fixed `Shift + Enter` (and `Option/Alt + Enter`) failing to insert newlines in Compose Desktop (`DesktopComposer` & `SessionComposer`) via `TextFieldValue` selection insertion while respecting active IME composition and keeping plain `Enter` for submission.
  - Added shared `SearchHighlight.kt` (`LocalSearchHighlightQuery` / `LocalSearchHighlightPrimary`) to highlight matched search terms in `DesktopSearchDialog` (snippets, session titles, workspace names) and inline across jumped timeline messages (`ConversationTimeline` + `EverforestMarkdown` headings, paragraphs, lists, quotes, tables, code fences, and user bubbles) using Everforest gold primary/secondary contrast.
  - Reopening Global Search (`⇧⌘F`) or In-Session Find (`⌘F`) now auto-selects the previous non-empty query so typing immediately replaces it.

---

## [v0.8.8] - 2026-11-26

### Added
- **AGY-Style Live Execution Steps Tree & Inline Clickable SubAgent Cards** ([#33](https://github.com/letrahoo/lework/pull/33)):
  - Extended `PlanEntryStatus` (`skipped`, `failed`), `SubagentSummary` (`parentId`, `depth`, `stepsDone`, `stepsTotal`), and `stream.subscribe` (`latestPlan`) across `protocol-schema`, `hub`, and KMP clients.
  - Added unified `hub/src/storage/host-history/plan-steps.ts` mapping AGY `update_steps`, Claude `TodoWrite` / `TaskCreate` / `TaskUpdate`, and Codex `update_plan` to `plan.updated` events, and fixed `parseLiveSpinnerLine` to skip multiline tree glyphs and accurately capture live step counters.
  - Added bottom-anchored `ExecutionStepsCard` (fixing inverted `PlanCard` placement in `LazyColumn(reverseLayout = true)`) with live spinner, step progress bar, tree indentation, and automatic collapse upon completion.
  - Promoted `invoke_subagent` / `Task` / `Agent` / `swarm` / `run_workflow` calls into inline clickable `InlineSubagentDispatchCard` timeline entries linked directly to `SubagentInspectorDialog`, and surfaced step progress, elapsed duration, and nesting depth in `SubagentStatusStrip` and inspector views.

---

## [v0.8.7] - 2026-11-26

### Added
- **Native Cross-Platform LaTeX Inline & Block Math Rendering** ([#34](https://github.com/letrahoo/lework/pull/34)):
  - Added pure KMP `EverforestMath.kt` integrated into `EverforestMarkdown.kt` with zero WebView overhead and full drag-selection compatibility across Desktop, Android, and iOS.
  - Renders inline math (`$...$`, `\(...\)`, single-line `$$...$$`) in paragraphs, headings, lists, quotes, and table cells — supporting Greek letters, operators/arrows, blackboard-bold symbols, upright math functions, native super/subscripts, compact fractions, and roots while protecting code spans, escaped `\$`, and currency/environment tokens (`$50`, `$200`).
  - Renders block math (`$$...$$`, `\[...\]`) in Everforest Dark cards with stacked fractions (`\frac`), big operators with centered limits (`\sum` / `\prod` / `\int`), overline roots (`\sqrt`), `cases` / `pmatrix` / `bmatrix` / `aligned` environments, horizontal scrolling, and a one-click **Copy LaTeX** button.

---

## [v0.8.6] - 2026-11-26

### Added
- **Android `tsnet` Forwarder & Native Dial Diagnostics** ([#30](https://github.com/letrahoo/lework/pull/30)):
  - Correlated `preamble.accept/reject`, `dial.start`, and dial results by anonymous local port in the Android client-only `tsnet` forwarder, exposing sanitized `LeworkTsDiag` logcat telemetry and wiring Android unit tests into CI.

### Fixed
- **Host Session Workspace Fallback, Symlinked `$HOME` & Claude Turn-2 Self-Lock** ([#31](https://github.com/letrahoo/lework/pull/31)):
  - Filtered filesystem root (`/`) from host workspace discovery, handled symlinked `$HOME` paths (e.g., `/home/<user> -> /data00/home/<user>`), safely fell back unusable root/generic `host:*` session `cwd`s to allowed `workspaceRoots` while preserving strict sandbox rejection with actionable CLI guidance for real out-of-root projects, and avoided spurious `checkpoint.list` errors on read-only host sessions.
  - Ignored Hub's own `claude-agent-acp` / `claude-agent-sdk` subprocesses (`ownedBySelf`, `sdk-*`, non-TTY) in `TerminalBridge` so Turn 2+ on materialized `host:claude:*` sessions no longer fails with false `unreachable_terminal` (`-32003`).

---

## [v0.8.5] - 2026-11-26

### Added
- **System-Wide macOS `⌃⌘E` Window Toggle & Universal `Esc` Modal Dismissal** ([#32](https://github.com/letrahoo/lework/pull/32)):
  - Bundled a permissionless Carbon/AppKit JNI bridge (`libLeworkMacHotkey.dylib`) registering `Ctrl + Cmd + E` (`⌃⌘E`) to show, hide, or activate Lework across English & Chinese IMEs, alongside Dock reopen, `⌘W` hide-to-background, clean `⌘Q` quit, deep-link auto-show, and MenuBar fallback.
  - Added KMP-pure LIFO `ModalEscapeDispatcher` and `Modifier.dialogEscapeDismiss` wired across Desktop Window preview key events and all modal dialogs/overlays (Settings, Workspace, Usage, Inspector, Model Picker, Global Search, Subagent Inspector, Provider Editor/Filter, Image Lightbox, Mermaid Fullscreen, Rename, Deep-Link Pairing, In-Session Find Bar) so pressing `Esc` reliably closes the topmost layer even without text focus.

---

## [v0.8.4] - 2026-11-25

### Changed
- **Expanded Detekt / KMP Static Lint Governance & Cross-Platform Hardening** ([#29](https://github.com/letrahoo/lework/pull/29)):
  - Expanded Detekt static analysis (`maxIssues: 0`) to 8 custom AST rules under `lework:` (`IosUnsafeVariadicCall`, `IosMainThreadUiKit`, `KmpCommonPlatformApi`, `SuspendCatchSwallowsCancellation`, `SuspendBlockingSleep`, `UnsafeNonNullAssertion`, `ComposeNestedSelectionContainer`, `ComposeMutableCollectionState`).
  - Resolved 100+ lint and cross-platform reliability issues across iOS (`CFRelease` null guards, main-queue UIKit dispatch, deterministic Skia resource `.close()`, `invokeOnCancellation`), JVM Desktop (suspending direct/SSH retries without `Thread.sleep`, Skia resource close), Android (`Bitmap` recycling), and `commonMain` (eliminating production `!!`, preserving `CancellationException`, normalizing TLS fingerprint casing).
  - Synced baseline cross-platform version metadata to `0.8.4`.

---

## [v0.8.3] - 2026-11-25

### Added
- **Free Conversation Text Selection & One-Click Message Copy** ([#28](https://github.com/letrahoo/lework/pull/28)):
  - Restored free drag-to-select text selection across Assistant Markdown replies (headings, paragraphs, lists, quotes, tables, code blocks) and conversation notice/error/approval/plan/queue banners with Everforest Dark `LocalTextSelectionColors`, wrapping code headers and Mermaid chrome in `DisableSelection` to keep copied text clean.
  - Raised Markdown virtualization thresholds (`16,000` chars / `32` blocks on Desktop; `3,200` chars / `10` blocks on Mobile) and removed Desktop `LazyColumn` click interception so multi-paragraph drag selection remains uninterrupted.
  - Added one-click **Copy** buttons alongside timestamps on User messages, Assistant replies, virtualized long replies, and `NetworkErrorRecoveryBanner`.

---

## [v0.8.2] - 2026-11-25

### Fixed
- **iOS Launch Crash from Native Variadic `NSLog` & Detekt AST Guardrails** ([#27](https://github.com/letrahoo/lework/pull/27)):
  - Replaced Foundation variadic `NSLog("%@", ...)` calls in iOS runtime logging with Kotlin `println` while retaining sanitized rolling `lework-runtime.log` file logging.
  - Integrated Detekt (`detektAll`, `detektCommonMain`, and custom AST rule `lework:IosUnsafeVariadicCall`) into Gradle and CI to permanently prevent unsafe iOS variadic calls and non-KMP imports in `commonMain`.

---

## [v0.8.1] - 2026-11-24

### Fixed
- **AGY Turn-2+ Presence Lock Self-Lock False Positive** ([#26](https://github.com/letrahoo/lework/pull/26)):
  - Skipped external-terminal lock rejection when Hub already owns a live managed AGY worker, tracked async `pendingCloses` before respawning, and added `inspectProcessAncestry()` so Hub's own direct/descendant `agy --input-format stream-json` workers are never mistaken for external IDE terminals while keeping genuine external lock protection intact.

---

## [v0.8.0] - 2026-11-24

### Added
- **Host-Scoped Model Providers, CPA Plugin, Model Curation & Same-Name Disambiguation** ([#25](https://github.com/letrahoo/lework/pull/25)):
  - Introduced a pluggable `ProviderAdapter` architecture (`hub/src/registry/provider-adapters.ts`) with per-host isolated `<LEWORK_HOME>/providers.json` storage and `provider.list` / `provider.upsert` / `provider.remove` / `provider.probe` RPCs:
    - **CPA plugin (`cpa`)**: zero-config auto-discovery of local `:8317` / `cpa-config.yaml` / `LEWORK_CPA_KEY` with latency probing and Usage statistics linkage.
    - **Generic adapter (`generic`)**: supports OpenAI / Anthropic / Ollama-compatible gateways (OpenRouter, LiteLLM, New-API, Ollama, custom proxies) with `0600` key storage (`hasApiKey`-only RPC), `apiKeyEnv`, and `manualModels` fallback.
  - Merged official and protocol-compatible external chat models per engine (`claude`, `codex`, `pi`; `agy` remains strictly official-only) with seamless in-session cross-provider switching and isolated environment-variable injection/cleanup.
  - Upgraded end-to-end model identity to `(engineId, providerId, modelId)` across Protocol, Hub, and KMP clients with source chips, natural sorting, per-provider model curation filtering, and a new **Model Providers (Current Host)** management panel in Desktop Settings (`DesktopProvidersSection.kt`).

---

## [v0.7.15] - 2026-11-24

### Added
- **Cross-Engine Full-Text Conversation Search (`⇧⌘F`) & In-Session Find (`⌘F`)** ([#22](https://github.com/letrahoo/lework/pull/22)):
  - Added `session.search` RPC, `stream.subscribe` `aroundSeq` / `hasMoreAfter` historical windowing, and `feature.search.v1` capability.
  - Implemented an incremental, zero-dependency Node 22 `node:sqlite` FTS5 (`trigram`) search index (`~/.lework/search-index.db`) with CJK short-query fallback and noise filtering.
  - Added Desktop `⇧⌘F` Global Search Palette (`DesktopSearchDialog`), Sidebar quick-search bridge, `⌘F` In-Session Find Bar (`DesktopInSessionFindBar`), matched-message jump highlight, and a floating **Jump to Latest** pill.
- **Host Engine Readiness-Driven Task Creation** ([#24](https://github.com/letrahoo/lework/pull/24)):
  - Derived Desktop and Mobile task creation engines, search/favorites, and draft defaults directly from the connected Hub's installed CLI entrypoints and non-interactive authorization status, blocking unauthenticated routes and removing simulated fallback messages.

### Fixed
- **Chat Timeline Vertical Bounce & Host Session State Oscillation** ([#23](https://github.com/letrahoo/lework/pull/23)):
  - Pinned `ClaudeLiveSpinnerRow` to a single-line fixed `28.dp` height and stabilized collapsed trace/subagent row heights in `LazyColumn(reverseLayout = true)`.
  - Added a `3.5s` `terminalActiveUntil` lease and `3.2s` `liveStatusText` hold hysteresis in `host-history.ts` to eliminate `350ms / 1400ms / 2500ms` state ping-pong.
  - Hardened auto-scroll and reverse-pagination guards, scoped background warm-session usage/artifact refreshes to the active session, and added anomaly-only `[TIMELINE]` diagnostics.

---

## [v0.7.14] - 2026-11-24

### Fixed
- **Strict TCP Tailscale Loopback WhoIs & Fallback Hub Probing** ([#20](https://github.com/letrahoo/lework/pull/20)):
  - Restricted loopback `WhoIs` verification strictly to TCP socket mappings, refreshed the active Tailscale account UID on every authentication check (preventing stale UID reuse across account switches), and continued probing fallback peers when initial hubs cannot authenticate under the same account while preserving saved-token connections.

---

## [v0.7.13] - 2026-11-24

### Added
- **Cross-Platform Secret-Free Runtime Diagnostic Logs** ([#21](https://github.com/letrahoo/lework/pull/21)):
  - Added unified token/secret-redacted rolling diagnostic logging (`RuntimeLog.kt`) across Desktop (`~/.lework/desktop/runtime.log`, Settings copy-path row, and uncaught crash logger), iOS (`Documents/lework-runtime.log`), Android (`filesDir/lework-runtime.log`), and Hub (`[lework-ws]` structured lifecycle logs).

### Fixed
- **Reconnect & Redirect Loop Guards** ([#21](https://github.com/letrahoo/lework/pull/21)):
  - Prevented RPC decode errors from tearing down healthy WebSocket connections, stopped misclassifying Desktop Local Direct (`127.0.0.1`) as embedded `tsnet`, added Bonjour auto-retry cooldown/cap, debounced brief Desktop window focus flickers, capped expired OAuth restarts, and deferred `NEEDS_AUTH` transitions during `tailscaleSameUser` fallback.

---

## [v0.7.12] - 2026-11-24

### Changed
- **Active-First SubAgent Ordering & Collapsible History** ([#18](https://github.com/letrahoo/lework/pull/18)):
  - Prioritized running, waiting-approval, and unconfirmed SubAgents by default across Desktop and Mobile while moving completed runs into a collapsible history section; aligned Hub explicit-finish vs silent-timeout classification and summary retention caps.

---

## [v0.7.11] - 2026-11-24

### Fixed
- **macOS `Tailscale.app` Netstack Loopback WhoIs & Multi-Peer `tsnet` Probe Starvation** ([#19](https://github.com/letrahoo/lework/pull/19)):
  - Added `tailscale whois --json` verification for `127.0.0.1` / `::1` userspace `netstack` proxy connections in `system-tailscale` mode (fixing `tailscaleSameUser: false` / `403` on macOS hosts) and corrected IPv6 ULA formatting.
  - Raised OkHttp `maxRequestsPerHost` and iOS `HTTPMaximumConnectionsPerHost` to `32` to eliminate `127.0.0.1:<port>` slot starvation across multi-node Tailnets, added `prioritizeTsnetPeers` to probe paired and desktop/server hosts ahead of mobile peers, and wired sandbox paths + `NetMon.InjectEvent()`.

---

## [v0.7.10] - 2026-11-24

> Consolidated milestone release ([#16](https://github.com/letrahoo/lework/pull/16)).

### Added
- **Official Engine Brand Icons**: Authentic official vector brand marks across Desktop and Mobile for Claude, OpenAI Codex, Google Antigravity (4-color gradient arch), Pi (3-color emblem), DeepSeek, Cursor, Trae, and ACP.
- **Unified Per-Engine Artifacts Inspector**: Added `artifact.list` and `artifact.read` RPCs with strict path containment, unified artifact discovery across AGY brain, Claude plans/artifacts, and Codex plans, plus an in-app inspector panel with one-click plan execution approval.
- **Full-Stack Pasted Image Display & Mobile Touch Paste**:
  - Parses AGY native `USER_INPUT.media` (`.user_uploaded/*`) images with session-brain containment and image-only turn support.
  - Downscales and caches thumbnails for oversized (`> 260KB`) Claude and Codex inline screenshots so high-DPI captures render cleanly on both Desktop and Mobile.
  - Parses Codex `input_image` blocks and staged image prompt headers.
  - Adds a touch-friendly **Paste Clipboard Image** action in the Mobile composer image menu (`SessionComposer`) and enlarges Desktop multi-image user bubbles with click-to-zoom lightbox support.
- **Repository Agent Collaboration Rules**: Added `AGENTS.md`, `CLAUDE.md`, and `.github/pull_request_template.md` for pre-flight conflict checks and cleaner parallel PR hygiene.

### Fixed
- **Stop Button Instant UI Sync for Host Terminal Sessions**: Immediately transitions stopped `host:*` sessions to `idle`, introduces cancel watermarks to prevent 75s transcript mtime bounce-back, parses Claude `[Request interrupted by user]` and AGY cancelled step statuses, and upgrades `ConsoleStore.cancelActiveTurn()` with immediate feedback and visible error reporting.
- **Codex Approvals & Session Mode Enforcement**: Properly honors Codex approval responses and applies active session modes to Codex turns.
- **Auto-Migrate Legacy Serial-Like macOS Hub Names**: Automatically upgrades existing `config.json` names that match serial-like `os.hostname()` defaults to the friendly macOS `ComputerName` on startup without overwriting user-customized names.

---

## [v0.7.9] - 2026-11-24

### Added
- **Queued Prompt Cancellation** ([#9](https://github.com/letrahoo/lework/pull/9)):
  - Added `session.cancelQueued` RPC (`index` single-item removal or `all: true` clear) across `protocol-schema`, `hub`, and KMP clients.
  - Hub-managed sessions cleanly splice or clear pending turns in FIFO order; live host-terminal (`host:*`) sessions safely dismiss entries from Lework's queue without sending disruptive terminal interrupts and display a clear notice.
  - Added per-item `×` cancel buttons and a multi-item **Clear All** action to `QueuedPromptsCard`, plus a quick cancel action on the composer queue strip, with instant optimistic updates and failure rollback.

---

## [v0.7.8] - 2026-11-23

### Added
- **Clipboard Image Paste in Composer** ([#10](https://github.com/letrahoo/lework/pull/10)):
  - Added cross-platform `readImagesFromClipboard()` support across JVM/macOS, Android, and iOS.
  - Desktop composer intercepts `⌘V` / `Ctrl+V` when the clipboard contains screenshots/bitmaps (including macOS Retina `MultiResolutionImage`), copied Finder image files, or raw `image/*` MIME streams, while transparently passing text-only clipboards through to native text paste.
  - Reuses the Skia thumbnail & progressive downscale pipeline, enforcing engine image capabilities and the 4-image attachment cap.

---

## [v0.7.7] - 2026-11-23

### Added
- **Live SubAgents Status Strip & Drill-Down Inspector** ([#7](https://github.com/letrahoo/lework/pull/7)):
  - Added `SubagentSummary` metadata to `SessionMeta` and live subagent discovery for AGY and Claude Code host sessions.
  - Displays a live **SubAgents** activity strip inside parent conversations on both Desktop and Mobile, with click-to-inspect read-only SubAgent transcript modals.

---

## [v0.7.6] - 2026-11-23

### Added
- **Network Error Alert Banner & One-Tap Seamless Turn Retry** ([#6](https://github.com/letrahoo/lework/pull/6)):
  - Detects host offline conditions, transient network failures, and upstream disconnects across engine adapters and Hub turns.
  - Collapses repeated timeline error notices (`×N`) and surfaces a clear recovery banner with a one-tap **Retry & Continue** button that reconnects and seamlessly resumes the interrupted turn without losing unsent prompts or attached images.

---

## [v0.7.5] - 2026-11-23

### Changed
- **Always-On macOS / iOS CI Verification** ([#8](https://github.com/letrahoo/lework/pull/8)):
  - Re-enabled automatic `iOS KMP Framework & Native Bridge Link (macOS)` CI checks on every pull request and `main` push so Linux, Android, Desktop, and iOS builds are continuously verified on the public repository.

---

## [v0.7.4] - 2026-11-23

### Added
- **Native Cross-Platform Mermaid Diagram Rendering** ([#4](https://github.com/letrahoo/lework/pull/4)):
  - Implemented a native Compose Canvas Mermaid renderer in Everforest Dark (`flowchart`, `sequence`, `state`, `class`, `er`, `pie`) with a **Diagram / Source** toggle, fullscreen zoomable lightbox, and streaming-safe fallback.

### Changed
- **Desktop Sidebar Pin & Row Action Polish** ([#5](https://github.com/letrahoo/lework/pull/5)):
  - Replaced the hollow pin stroke with a solid filled `LeworkPinIcon`.
  - Switched inline row actions to hover-only visibility and reordered buttons to `[Rename] [Archive] [Pin]`.

### Fixed
- **macOS `launchd` `lsof` Resolution & Lock Probe** ([#2](https://github.com/letrahoo/lework/pull/2)):
  - Added `/usr/sbin` and `/sbin` to Hub search paths and the macOS LaunchAgent `PATH`, introduced `resolveLsofBin()`, and removed the incompatible `-b` flag on macOS single-file `lsof` lock probes.

---

## [v0.7.3] - 2026-11-23

### Added
- **Local Direct Detection, Custom Host Rename & Friendly macOS Defaults** ([#3](https://github.com/letrahoo/lework/pull/3)):
  - Added `127.0.0.1` loopback prioritization on Desktop and surfaced a clear **Local Direct** connection indicator.
  - Added custom host alias renaming (`PairedHost.customName`) across Desktop sidebar, Desktop settings, and Mobile drawer.
  - Improved fresh macOS Hub initialization to replace serial-number-like MDM hostnames with `scutil --get ComputerName` or hardware model labels.

---

## [v0.7.2] - 2026-11-23

### Fixed
- **Clickable Inline-Code URLs & CJK Punctuation Trimming** ([#1](https://github.com/letrahoo/lework/pull/1)):
  - Made URLs inside inline code spans clickable in `EverforestMarkdown` and trimmed trailing CJK or closing punctuation from bare URLs.
- **Generic Git Forge SSH Host Filtering** ([#1](https://github.com/letrahoo/lework/pull/1)):
  - Filtered Git forge aliases (`User git`, `git.*` / `code.*` prefixes) cleanly from the Desktop SSH pairing host picker.
- **PR CI Trigger Alignment** ([#1](https://github.com/letrahoo/lework/pull/1)):
  - Removed `paths-ignore` from `.github/workflows/ci.yml` so required status checks always run on PRs.

---

## [v0.7.1] - 2026-11-23

### Added
- **Initial Public Open-Source Release**:
  - Published Lework under the Apache-2.0 license with bilingual documentation (`README.md` and `README.zh-CN.md`), full repository history sanitization, and automated cross-platform release pipelines (macOS DMG + Android APK + `SHA256SUMS.txt`).
  - Redesigned the Lework brand mark across macOS (`.icns`), iOS, Android, and in-app UI (`assets/brand/lework-logo.svg`).
  - Added `pnpm desktop:install` (`scripts/desktop-install.sh`) for incremental local macOS `/Applications/Lework.app` builds and installs.

---

[Unreleased]: https://github.com/letrahoo/lework/compare/v0.15.2...HEAD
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
