# 并行开发与 PR 交付

本指南在修改 Lework、交付 PR 或清理已合入工作区时使用。只读咨询不走交付流程。

## 开工与提交前：查重

开工前和推送/提 PR 前各做一次巡检：

```bash
git fetch origin && git log -5 --oneline origin/main
gh pr list --state open --json number,title,headRefName,files
gh pr list --state merged --limit 5 --json number,title,mergedAt
git worktree list
```

- 基于最新主干开自己的工作区；不要把其他会话的分支或未提交文件带进来。
- 比较功能而不只比较文件名：同一协议字段或 UI 入口由一份实现交付；已合入的实现不覆盖，只在它之上保留增量。
- 协议源与生成器、Hub 路由和会话管理、宿主历史、客户端顶层状态与界面是常见交集。独立测试优先新建文件，避免争抢大测试文件末尾。
- 提 PR 前，对每个有文件交集的 OPEN PR，用其最新 head 做无损三方预演：`git merge-tree --write-tree --name-only HEAD <other-head>`。分清干净合并、仅测试尾部追加冲突与实质逻辑冲突；能独立合入就独立，后者先整合或明确串行依赖。Git 无冲突不能替代功能查重。

## 验证与交付

1. 按[本地验证与 CI 范围](CI.md)验证。改 UI、交互、文案或 CLI 输出时，完成[体验原则](UX_PRINCIPLES.md)文末自检。
2. 仅推自己的工作分支；只有自己的分支变基后才用 `--force-with-lease`。不开草稿 PR；已有草稿验证通过后用 `gh pr ready <pr>`。描述写明基线提交、查重与冲突预演结果、本地验证结果。
3. 按[项目合并边界](../AGENTS.md)区分常规与人工合并。常规 PR 创建后启用 `gh pr merge <pr> --auto --merge --match-head-commit <sha>`。人工合并的 PR 写明风险点与验收项，不开启 auto-merge。
4. 每次推送后记录 SHA，后台运行 `gh pr checks <pr> --watch --interval 15`。检查失败用 `gh run view <run-id> --log-failed` 定位，修复后按新 SHA 重新检查。未上报、运行中或已取消不是通过；以 PR 状态 `MERGED` 确认合入。

## 隔离验收

- UI、历史回放或 Hub 运行时改动优先用 `pnpm dev:preview`；要安装独立的 Dev 应用时用 `./scripts/dev-preview.sh --package-app`。Dev 环境使用 `~/.lework-dev`、`127.0.0.1:64451` 和 `LEWORK_DESKTOP_DEV=1`，不要覆盖日常 Hub 或桌面应用。
- 普通测试隔离 `HOME` / `LEWORK_HOME`。换了主目录也不会隔离 `PATH` 或本机正在监听的模型服务；只测插件行为时传入测试引擎和测试端点。
- 用真实登录态联调引擎时，仅在 `$TMPDIR` 或 `/tmp` 下创建专用目录。结束后核实本次会话 ID，清理该会话与临时目录；例如 AGY 使用 `agy conversations clean --yes <convId>`，并清理与该 ID 对应的 `~/.gemini/antigravity-cli/brain/<convId>`。不要批量清理其他引擎历史。

## 合入后：只清理自己的工作区

1. 先核实工作区目录在真实磁盘上是否存在。沙箱看不见同级目录也会标记 `prunable`；不要据此运行 `git worktree prune`。
2. 用 `ps` / `lsof` 核实没有挂载该目录的进程；日常 Hub 和 `lework-tsnet` 可能从 detached worktree 运行。有占用就保留。
3. 核对 `git status`、`git cherry` 和相关 PR（包括已关闭和已合入的）。区分 squash/整合后已合入与真实未合入 WIP；后者保留并告知用户。
4. 对确认已合入、干净、空闲的工作区运行 `git worktree remove <path>`，删除对应已合入的本地分支，再用 `git fetch --prune` 更新远程追踪引用。
