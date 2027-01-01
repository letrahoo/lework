# Lework CI 与发版

PR 的 `Detect Changed Scope` 摘要会列出预测和实际执行的任务。多个目录按并集处理。版本、双语日志和路由测试始终执行。

| 变更 | 验证范围 |
|---|---|
| 根目录 Markdown、LICENSE、docs 和架构示意图 | 仅基础检查 |
| Hub 实现与测试 | 协议生成、Hub 测试、类型检查、Host tsnet |
| Hub 服务入口、会话管理、认证、安全、TLS 测试服务 | 再加 JVM 和真实 TLS 集成测试 |
| Android、iOS、Desktop 专属实现 | 对应端构建。Kotlin 源还会运行 Detekt，桌面实现也运行 JVM 测试 |
| shared 的 commonMain，含 ui/desktop | 全部客户端 |
| jvmTest、androidUnitTest、commonTest | 对应 JVM、Android 或两者，以及 Detekt |
| 协议、tsnet、Gradle、依赖锁、工作流或无法识别的路径 | 全量 |

- PR 用三点差异。重命名同时计入旧路径和新路径。main 从最近成功的主干发布工作流累计比较，覆盖排队期间被替换、取消或失败的提交。缺少历史、空差异、首版和版本跨主版本或次版本时全跑。
- 加 `ci:full` 标签可要求 PR 全跑。手动运行 CI 或 Release、每周日北京时间 03:17 的定期检查也全跑。仅运行 CI 不触发发布。仓库变量 `CI_SHADOW=true` 可临时保留范围预测并执行全部检查。
- 维持 main 的三个必需检查名。iOS 和 macOS 并行构建，原 Apple 检查汇总所有 job。检测失败、计划缺失、取消或意外跳过都会阻止通过。
- tsnet 仅使用精确命中的目标缓存。构建脚本、源码、依赖、工具链、SDK、OS、架构和目标参与缓存键。命中仍验证产物并运行 Go 测试。发布从受信任分支构建，不下载 PR 构建产物。

## 提 PR 前的本地验证

`pnpm verify` 依次运行以下三组检查，遇错即停。它是本地通用验证，不代替各平台 CI。

- `pnpm verify:meta`：CI 路由与脚本测试、版本一致性、双语 Changelog 校验。仅文档改动可只跑这组。
- `pnpm verify:ts`：只读比对协议产物，再跑 Protocol / Hub 类型检查与测试。若协议源有意变更，先运行 `pnpm --filter @lework/protocol gen`，检查差异并一同提交。`gen --check` 不会替你改文件。
- `pnpm verify:jvm`：KMP JVM 测试和桌面 Kotlin 编译。协议或跨模块改动用完整的 `pnpm verify`。

按上方范围补对应端的验证；`pnpm verify` 不包含 Go、Detekt、Android APK、iOS 链接或桌面打包。例如改了 `commonMain` 或平台桥接，在有 SDK 的机器上加跑 `:androidApp:assembleDebug`，在 macOS 上加跑 `:shared:compileKotlinIosSimulatorArm64`。实际 PR 门禁以 CI 为准。

## 发布与排错

1. main 推送和手动 Release 由 `release.yml` 串行解析版本，调用 `ci.yml` 检查同一提交。通过后才构建签名制品。自动 patch 只在上次版本以来存在产品改动时发布。保留 `[skip release]`、`[no release]` 与手动版本覆盖。
2. 发布前核对 APK、DMG 和四份 Hub 包，生成 SHA256SUMS。禁止把已有 tag 的制品替换成其他提交的构建。
3. 发布成功后，TestFlight 和双语 Changelog 各自独立触发。仅验证或跳过发布的运行不会生成上传或日志条目。手动运行 Sync Bilingual Changelog 可补历史版本。日志 PR 的自动检查依赖 `CHANGELOG_PR_TOKEN` 及仓库权限。
4. TestFlight 仅处理 main 的已发布提交。检查 tag 与已验证 SHA 一致后，相对上次成功上传的 SHA 比较 iOS 产品代码。缺少上传记录、手动发布和大版本都会构建。若找不到最近 20 次成功工作流里的上传记录，也保守构建。上传失败时不用重发 GitHub Release。
5. `Publish GitHub Release` 任务及 `Publish vX.Y.Z (full|patch)`、`Upload TestFlight <SHA>` 步骤名称供下游识别。改名时同步更新 `scripts/ci/testflight.mjs`、`changelog-sync.yml` 与测试。JVM 失败时查看 `kmp-test-results` 中的 XML，特别是协程的 suppressed exceptions。

## TestFlight 内部测试

- iOS 验证和上传使用 Apple Silicon 的 `macos-15`，优先选择 Xcode 26.3。镜像移除该版本时检查默认工具链，iOS SDK 低于 26 会在编译前失败。
- 自动上传仅供内部测试。保留 Release 签名，仅本次构建通过 `leworkInternalTestFlight=true` 关闭 Kotlin/Native 的优化，限制 Gradle 堆为 4 GB。本地和其他发布构建保持原有设置。
- 在 App Store Connect 的内部测试组启用自动分发。上传后，`confirm-internal-testing` 按 App、版本号和构建号查询 Apple，直到处理状态为 `VALID` 且内部测试状态为 `IN_BETA_TESTING`。这表示构建已进入内部测试，具体设备是否自动安装取决于 TestFlight 设置。
- 如果只有确认任务超时或失败，先检查 Apple 的处理状态、合规提示和测试组设置，再选择 **Re-run failed jobs**。单独重试确认任务不会重复上传。只有确认 Apple 未收到构建或已拒绝构建时才重新打包。

本地用 `node --test scripts/ci/*.test.mjs` 验证路径、版本、门禁和发布行为。使用 `actionlint` 校验工作流。
