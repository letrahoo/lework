# Lework Agent Collaboration & Engineering Rules

本文件是 Lework 仓库的单一规范源（Single Source of Truth），由 Antigravity (AGY)、Codex、Pi 及 Claude Code（通过 [CLAUDE.md](CLAUDE.md) 引入）共同加载。

---

## 1. 仓库架构速览

- `protocol-schema/`：Zod 单一协议真相源，负责生成 JSON Schema、事件 fixtures 与 Kotlin `@Serializable` 模型。
- `hub/`：Host Hub 守护进程（TypeScript / Node 22+），负责多引擎适配器（Claude / Codex / AGY / Pi / DSH / ACP）、宿主机历史与终端桥接、事件流与权限审批。
- `tsnet-bridge/`：内嵌 Tailscale `tsnet` Go 桥接层（Host / Android / iOS）。
- `app/`：Compose Multiplatform 客户端（`shared`、`desktopApp`、`androidApp`、`iosApp`）。

---

## 2. 多会话并行开发、冲突预检与 PR 策略（核心）

Lework 经常由多个 AI 会话或 git worktree 并行迭代。**开工前**与**推送 / 提 PR 前**必须执行以下流程：

### 2.1 强制前置巡检（Pre-flight Audit）
1. **同步最新主干**：
   ```bash
   git fetch origin && git log --oneline -n 5 origin/main
   ```
2. **盘点所有活跃 PR 与 worktree**：
   ```bash
   gh pr list --state open --json number,title,headRefName,files
   gh pr list --state merged --limit 5 --json number,title,mergedAt
   git worktree list
   ```
3. **无损三方合并预演（提 PR 前必跑）**：
   对所有存在文件交集的 OPEN PR，执行不修改工作区的三方合并检查：
   ```bash
   git merge-tree --write-tree --name-only HEAD origin/<pr-branch>
   ```
   明确区分：
   - **0 冲突**（自动干净合并）
   - **轻微尾部冲突**（如仅测试文件末尾追加新用例）
   - **核心逻辑 / 协议冲突**（状态机、协议字段、同区域 UI 或引擎适配逻辑实质冲突）

### 2.2 PR 原子性 vs 聚合合并决策
- **默认坚持单 PR 原子性**：功能边界独立、无功能重合、核心代码零冲突（或仅测试尾部极轻冲突）的改动，应保持独立原子 PR，便于独立审查、CI 排错与回滚。
- **以下情况必须提前聚合，禁止各提各的互相打架**：
  1. **功能重合 / 重复造轮子**：若发现已有 OPEN PR 或活跃会话在实现同类能力（如同一检查器面板、同一协议事件、同一交互入口），立即横向对比两边实现优缺点，**取优融合后聚合到同一 PR 提交**。
  2. **对方已合入 `main`**：绝对不要提议关闭或覆盖已合入 PR；应先 `git fetch origin`，用 `git rebase --onto origin/main <duplicate-base>` 丢弃本地重复提交，仅以已合入方案为基准保留干净增量。
  3. **多处核心热点实质冲突**：若多个并行改动在下方“高冲突热点文件”上存在多处实质逻辑冲突，优先**聚合为同一个集成 PR**，或明确串行合入顺序（先合基础 PR，后 rebase 增量 PR）。

### 2.3 Lework 高冲突热点文件（Red Zone）
修改以下文件前须格外关注 OPEN PR 交集，尽量做小范围、低侵入的增量改动：
- **协议与代码生成链路**：`protocol-schema/src/index.ts`、`protocol-schema/scripts/gen-json-schema.ts`、`protocol-schema/schema/protocol.schema.json`、`app/shared/src/commonMain/kotlin/dev/lework/protocol/ProtocolModels.kt`
  - **严禁手动编辑生成产物**；任何 rebase / 冲突解决后必须重跑 `pnpm --filter @lework/protocol gen` 并确认 `git diff --exit-code` 为 0 drift。
- **Hub 核心路由与宿主机同步**：`hub/src/server.ts`、`hub/src/session-manager.ts`、`hub/src/storage/host-history.ts`、`hub/src/storage/host-history/agy-history.ts`、`hub/src/storage/host-history/claude-history.ts`
- **客户端核心状态与顶层界面**：`app/shared/src/commonMain/kotlin/dev/lework/store/ConsoleState.kt`、`ConsoleStore.kt`、`app/shared/src/commonMain/kotlin/dev/lework/ui/ConsoleApp.kt`、`app/shared/src/commonMain/kotlin/dev/lework/ui/desktop/DesktopConsoleApp.kt`
- **尾部追加热点测试**：`app/shared/src/jvmTest/kotlin/dev/lework/UiAutomationStressTest.kt`、`ConsoleStoreStateTest.kt`、`protocol-schema/test/protocol.test.ts`
  - **防冲突最佳实践**：独立新功能的单测 / UI 测试**优先新建独立测试文件**（如 `hub/test/artifacts.test.ts`、`app/shared/src/jvmTest/kotlin/dev/lework/SubagentInspectorTest.kt`），减少往巨型测试文件末尾集中追加。

### 2.4 直接提正式 PR，常规改动自动开启 auto-merge

除非用户明确另有要求，所有会话都按以下流程交付自己负责的 Lework PR。

1. **直接提正式 PR**。完成巡检和本地验证后，提交并推送工作分支，使用 `gh pr create` 创建正式 PR（Ready for review），不加 `--draft`。若本次负责的 PR 已是草稿，验证通过后用 `gh pr ready <pr>` 转为正式 PR。描述中列明基线提交、功能查重与冲突预演结论、本地验证结果。
2. **区分常规 PR 与高风险改动**：
   - **常规功能 / 修复 / 文档 PR**：创建 PR 后**立即开启 GitHub 原生 auto-merge**（统一使用 `merge commit`，不用 `squash`）：
     ```bash
     gh pr merge <pr> --auto --merge --match-head-commit <sha>
     ```
     这样即使会话结束或重启，全部必需 CI 通过后也会自动合入 `main`。
   - **高风险改动（保留手动合并）**：凡涉及发版/签名与 CI 发布流、协议破坏性变更、核心鉴权/安全边界、破坏性迁移/运维脚本，或由外部插件仓库会话（如 `levi`）跨仓触发的 PR，**不要**开启 auto-merge；应在 PR 描述与回复中明确列出风险点与验收项，交由用户手动确认合并。
3. **跟进全部 CI 检查**。每次创建或更新 PR 后，记录本次推送的提交 SHA，后台运行 `gh pr checks <pr> --watch --interval 15`。若检查失败，用 `gh run view <run-id> --log-failed` 定位并修复，推送后重新校验并更新 auto-merge 锁定的 SHA。检查尚未上报、仍在运行或已取消时不得视为全绿；禁止用 `--admin` 绕过保护。确认 PR 状态为 `MERGED` 后报告合并结果并按下节收尾。

### 2.5 Worktree 合入后清理与保护红线
- **合入即收尾**：通过独立同级 worktree（如 `../lework-<feature>`）开发的 PR 合入 `main` 后，应在确认发版/收尾阶段执行 `git worktree remove <path>` 并删除对应本地分支，防止 `node_modules` / Gradle 缓存长期堆积（每个约 0.5–1.4 GB）。
- **清理前必查三条红线**：
  1. **保护运行态 worktree**：本机主力 Hub 守护进程（`:64450`）与 `lework-tsnet` 可能直接运行在独立 detached worktree（如 `../lework-hub`）中；清理任何 worktree 前必须先核查 `ps aux` / `lsof`，严禁删除有进程挂载的目录。
  2. **警惕沙箱 `prunable` 误报**：受限沙箱看不到仓库外同级目录，会导致 `git worktree list --porcelain` 将活跃 worktree 误标为 `prunable`；禁止在未核实真实磁盘状态时直接 `git worktree prune`。
  3. **区分 Squash/聚合合入与未合入 WIP**：对 `dirty > 0` 或 `ahead > 0` 的 worktree，必须结合 `git status`、`git cherry` 与 `gh pr list --state all` 核对；确认已被合入/替代的才可清理，真实未合入 WIP 必须保留并提示用户决策。

---

## 3. 跨平台与 UI 工程约束

- **用户体验至高无上（主原则）**：**「复杂应该留给系统，不要留给用户，用户体验至高无上。」**
  - 所有交互方案、界面文案与功能设计必须遵循 [docs/UX_PRINCIPLES.md](docs/UX_PRINCIPLES.md) 定义的 **8 条铁律**：
    1. **系统能判断的，不留给用户**（按平台裁剪能力与提示，自动识别剪贴板链接/格式/上下文）
    2. **此刻没用的，就不出现**（非 Git 仓库隐藏快照、空白会话隐藏无内容入口、单一选项隐藏冗余开关）
    3. **能替人做的，就直接做**（弹窗自动聚焦与键盘直达、已登录网络自动发现、取消排队保留草稿）
    4. **同一件事，处处一样**（统一术语如 **Lework Hub 主机**、**断开连接**、**Token**、**子任务**，跨端同义同形）
    5. **按下去有回应，再按能收回**（所有异步操作有状态反馈、可逆操作可撤销、切出面板可无损返回）
    6. **不打断人手上的事**（连接新主机不中断当前连接与草稿、非阻塞通知；移动端仅在剪贴板文本变更且开启开关时检测有效 `lework://share` 分享链接并只在有效时弹窗，配对页及其他场景不自动读剪贴板）
    7. **常用的好做，会丢东西的难误碰**（高频操作支持快捷键直达；清凭证/断连/移除主机/移除服务等高危动作必须二次确认）
    8. **界面自己说明自己**（空态区分具体原因，用人话替代底层术语与个人硬编码示例）
- **KMP `commonMain` 纯净性**：`app/shared/src/commonMain/` 中严禁使用 JVM 专属 API（如 `java.*`、`String.format`、`System.currentTimeMillis`），平台能力必须通过 `dev.lework.platform` 的 `expect`/`actual` 封装，避免破坏 Android / iOS CI。
- **语义化中文 UI 文案**：面向用户的按钮、标签和提示使用直观业务词汇（如“Lework Hub 主机”、“会话产物”、“确认并开始执行”、“取消排队”），避免暴露底层实现黑话；视觉风格保持 **Everforest Dark** 一致。
- **测试隔离**：涉及宿主目录或元数据持久化的 Hub 单元测试 / Mock 测试，必须通过临时目录隔离 `LEWORK_HOME` / `HOME`，禁止读写开发者真实 `~/.lework/` 或真实引擎历史目录。
- **真实引擎联调与验证会话卫生（避免干扰侧边栏与残留）**：当需要调用本机真实引擎（如 `agy` / `claude` / `codex` / `dsh`，依赖真实登录态且会写入宿主机历史）做联调或端到端验证时：
  1. **允许在 `$TMPDIR` / `/tmp` 隔离测试目录中执行**：Lework Hub 宿主机扫描已自动忽略纯临时目录（`$TMPDIR`、`/tmp`、`/private/tmp`、macOS `/var/folders/.../T` 及其已删除子目录）产生的历史会话，避免侧边栏出现 `T`、临时目录或回退至主目录（`~`）等干扰分组。
  2. **禁止在系统临时目录外乱建测试目录**：不得在 `$HOME` 或项目同级目录随手新建临时测试文件夹。
  3. **测试结束后及时清理**：验证完毕后仍应删除临时目录并清理产生的原生测试会话（如 AGY 执行 `agy conversations clean --yes <convId>` 并同步删除 `~/.gemini/antigravity-cli/brain/<convId>`），避免本机磁盘与原生 CLI 历史长期堆积。

### 3.1 宿主与插件分层边界（禁止私有业务耦合）

Lework 是通用、面向多插件的宿主（`Apache-2.0`），不是某个个人业务插件的定制前端。所有涉及插件、门户、快捷操作或原生设备能力的改动必须遵循以下边界：

- **职责划分**：
  - **Lework（通用宿主与安全守门层）**：负责底层设备能力接入与原始采集（如 HealthKit、生物识别、Tailnet 代理、受控 WebView、推送、本地偏好）、通用容器交互（门户启动器、搜索/置顶/最近、通用表单与回执），以及不可绕过的安全守门（系统授权、显式原生目标与范围确认、禁重定向传输、隔离窗口；原始健康或隐私样本不得直接暴露给 WebView JS 或模型）。
  - **插件 / 业务应用（声明、调度与消费层，如 `levi` 及独立 Web 应用）**：负责声明式配置与调度 Lework 的基础能力、领域规则与统计口径（如时区归属、切日边界、缺失日判定、业务分组、超时与业务文案）、数据处理与聚合消费，以及定制化视图样式与交互（由独立 Web 页面托管并在受控 WebView 中承载）。
- **准入判据（通用性测试）**：改动落入 `lework` 前先问——「换一个与当前用户无关、使用不同插件、不同时区与不同端口的人使用 Lework，这行代码是否需要修改？」不需要才放 `lework`；需要则留在插件侧，或抽象为通用协议/元数据字段由插件下发。
- **禁止新增私有硬编码**：严禁在 `protocol-schema/`、`hub/` 与 `app/` 中新增面向特定插件（如 `levi` 等）的私有 ID、个人端口、私有主机名正则或端点路径、固定时区与业务切日口径、专属中文文案/分组、或单插件超时特判。原生采集类能力（如 HealthKit）统一基于通用能力契约与原始 UTC 时间窗 / 游标运行，业务口径与补查策略由插件或接收端服务端决定。
- **跨仓触发与历史债收敛**：若任务发起自外部插件仓库会话，须先经用户明确确认后再对 `lework` 做跨仓修改，且只提交通用能力改动。仓库内既有的插件特判不要求一次性大重构，后续按需求粒度触及相关区域时逐步收口为通用协议字段或移回插件侧，严禁新增同类耦合。

---

## 4. 提 PR 前本地验证清单（对齐 CI）

改动对应模块时，推送与开 PR 前需确认以下检查全部通过：

1. **版本一致性**：
   ```bash
   node scripts/resolve-version.mjs --check
   ```
2. **协议生成 0 Drift & TypeScript 检查**：
   ```bash
   pnpm --filter @lework/protocol gen
   git diff --exit-code protocol-schema/ app/shared/src/commonMain/kotlin/dev/lework/protocol/
   pnpm -r check
   ```
3. **Protocol & Hub 测试**：
   ```bash
   pnpm -r test
   ```
4. **KMP 共享模块测试与桌面编译**：
   ```bash
   ./app/gradlew -p ./app :shared:jvmTest :desktopApp:compileKotlinJvm
   ```
   若修改了 `commonMain` UI/平台桥接或 Gradle 配置，建议同步验证 `:androidApp:assembleDebug`（及 macOS 上的 `:shared:compileKotlinIosSimulatorArm64`）。
5. **用户体验自查**：凡涉及 UI、交互流程、提示文案或 CLI 输出的改动，提 PR 前须按 [docs/UX_PRINCIPLES.md](docs/UX_PRINCIPLES.md) 第 4 节逐条完成 8 项 UX 自查。
6. **本地 Dev/Beta 隔离真机验收**：凡涉及 UI 交互、历史回放或 Hub 运行时行为改动，提 PR 合入 `main` 发 Release 前，应优先通过 `pnpm dev:preview`（或 `./scripts/dev-preview.sh --package-app` 打包独立的 `/Applications/Lework Dev.app`）在隔离环境（`LEWORK_HOME=~/.lework-dev`、`127.0.0.1:64451`、`LEWORK_DESKTOP_DEV=1`）完成肉眼验收，避免污染日常主力生产环境（`~/.lework` / `:64450` / `/Applications/Lework.app`）。若需直连本机真实引擎做验证，务必遵守第 3 节「真实引擎联调与验证会话卫生」（优先在 `$TMPDIR` / `/tmp` 隔离执行，结束后及时清理临时目录与测试会话）。
7. **分支纪律**：严禁直接推送 `main` 或覆盖他人分支；rebase 更新己方分支时使用 `git push --force-with-lease`。
8. **双语 Changelog 同步**：常规功能/修复 PR **不要**各自去改 `CHANGELOG.md` / `CHANGELOG.zh-CN.md`（避免并行 PR 争抢 `Unreleased` 同一行且合入前无法预知最终 tag）。每次 `Release Android & Desktop` 发版后，`.github/workflows/changelog-sync.yml` 会自动运行 `node scripts/update-changelog.mjs --write` 并在独立的滚动分支 `docs/changelog-sync` 同步双语条目（带 `[skip release]`，不触发空发版）；本地亦可随时执行 `pnpm changelog:sync` / `pnpm changelog:check`。
