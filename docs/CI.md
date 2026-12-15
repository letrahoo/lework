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

## 发布与排错

1. main 推送和手动 Release 由 `release.yml` 串行解析版本，调用 `ci.yml` 检查同一提交。通过后才构建签名制品。自动 patch 只在上次版本以来存在产品改动时发布。保留 `[skip release]`、`[no release]` 与手动版本覆盖。
2. 发布前核对 APK、DMG 和四份 Hub 包，生成 SHA256SUMS。禁止把已有 tag 的制品替换成其他提交的构建。
3. 发布成功后，TestFlight 和双语 Changelog 各自独立触发。仅验证或跳过发布的运行不会生成上传或日志条目。手动运行 Sync Bilingual Changelog 可补历史版本。日志 PR 的自动检查依赖 `CHANGELOG_PR_TOKEN` 及仓库权限。
4. TestFlight 仅处理 main 的已发布提交。检查 tag 与已验证 SHA 一致后，相对上次成功上传的 SHA 比较 iOS 产品代码。缺少上传记录、手动发布和大版本都会构建。若找不到最近 20 次成功工作流里的上传记录，也保守构建。上传失败可直接重跑该 TestFlight 工作流，不用重发 GitHub Release。
5. `Publish GitHub Release` 任务及 `Publish vX.Y.Z (full|patch)`、`Upload TestFlight <SHA>` 步骤名称供下游识别。改名时同步更新 `scripts/ci/testflight.mjs`、`changelog-sync.yml` 与测试。JVM 失败时查看 `kmp-test-results` 中的 XML，特别是协程的 suppressed exceptions。

本地用 `node --test scripts/ci/*.test.mjs` 验证路径、版本、门禁和发布行为。使用 `actionlint` 校验工作流。
