# Lework 专题（Work Topics）架构方案 RFC

> **状态**：阶段 1、2 已合入 · 本轮补齐归属、进展和增量同步 · 阶段 3 暂缓
> **定位**：在物理目录（Project）与单次对话（Session）之间引入可选的逻辑事务层 **「专题（Topic）」**，把“容易遗漏的长期工作状态”从易耗对话气泡中抽离为 Harness 原生资产。

---

## 1. 核心心智模型与命名规范（全端唯一术语）

传统 Coding Agent Harness 将「电脑目录」等同于「项目」，导致同一大需求下的调研、方案、评审、排障与多仓编码散落为平铺会话（跨引擎、跨子目录 worktree 割裂），关键决策漂移、P0 风险反复发现又沉底遗忘。

Lework 确立正交层级与**目录内一级平权并列**模型（保留现有目录语义，零破坏兼容，绝大多数日常轻量工作无需建专题）：

```text
Host（Lework Hub 主机）
└── Project（项目目录：在哪里工作，由物理路径 cwd 界定）
    ├── ◈ Topic（专题：可展开子会话，跨子目录 / 跨引擎聚合；点标题看专题概览）
    │   ├── 专题简报（Topic Brief：可托管，也可双向绑定仓库内 BRIEF.md / TASK.md）
    │   ├── 决策（Decision：已拍板 / 待确认 / 已被取代 + 出处证据）
    │   ├── 待跟进（Item：风险 / 阻塞 / 待复测 / 延迟清理 + 依赖链自动唤醒）
    │   ├── 聚合产物（跨会话汇总的方案 / 图表 / 报告）
    │   └── Sessions（关联会话：带轻量角色标记，默认可不填）
    ├── ○ Session（独立会话：与专题同级并列，按最近活跃时间平权混排，不套“其他会话”外壳）
    └── ▸ 杂项 / 探活（仅对明显无价值的 synthetic / 连通性探活空会话提供可选折叠）
```

> **目录内平权规则**：
> - 没有专题的目录外观与既有平铺列表完全一致（此刻没用的，就不出现）。
> - 有专题的目录内，专题节点与普通独立会话**同级、同缩进并列**，置顶优先、其余按最近活跃时间（`updatedAt`）完全平权混排。
> - 新建默认仍是普通会话；聊深后随时可一键「升级为专题」或「归入已有专题」，移出后无损恢复为独立会话。

### 全端唯一术语（对齐 [UX_PRINCIPLES.md](../UX_PRINCIPLES.md)）

| 概念 | 规范中文文案 | 协议 / 代码标识 | 禁用混称 |
| --- | --- | --- | --- |
| 跨会话逻辑事务容器 | **专题** | `Topic` | 工作流（已归属 Swarm/Workflow）、任务（易混子任务/定时任务）、需求（偏研发黑话） |
| 专题结构化真相摘要 | **专题简报** | `TopicBrief` / `briefPath` | 上下文包、Prompt 模板 |
| 专题内拍板结论 | **决策** | `TopicDecision` | ADR 黑话 |
| 专题内未闭环事项 | **待跟进** | `TopicItem` | 账本、Ledger、Bead |

---

## 2. 专题的核心机制

### 2.1 专题状态与会话状态解耦（防沉默遗忘）
- **会话状态**：仅描述执行期（`idle` / `running` / `waiting_permission` / `error`）。
- **待跟进状态机**：`needs_confirmation（待确认）` → `in_progress（进行中）` → `pending_verify（待验收）` → `done（已完成）`，外加 **`waiting（等待中）`**。
- **依赖链自动唤醒**：支持 `blockedByIds`（如 `新增独立接口 → 业务 A 迁移 & 业务 B 迁移 → 清理旧过渡字段`）。前置全部标记 `done` 时，`waiting` 事项自动重新浮出为 `in_progress`，沉默一个月也不会丢失。

### 2.2 文件优先双向绑定与实时进度联动（全引擎原生共享）
- 每个专题默认由 Hub 托管（`LEWORK_HOME/topics.json`），同时支持可选绑定项目内 Markdown 文件（`briefPath`，如 `BRIEF.md` / `TASK.md` / `.lework/topics/*.md`，经 `PathGuard` 严格校验边界）。
- 当绑定了仓库内文件后，不仅 Lework UI 可读可写，直接在终端里跑的 AGY / Codex / Claude 也能直接读取同一份真相文件，彻底打破工具锁死。
- **全自动实时进度同步（零手动刷新）**：
  - Hub 通过 `TopicBriefWatcher` 监听所有活跃专题的 `briefPath` 变更，并结合工具写文件即时触发与读前极速 `statSync` + SHA-256 校验，自动解析 GFM 复选框（`- [x]` / `- [ ]`）、Markdown 状态表与显式状态行，实时推进已有待跟进事项状态、导入新增复选框任务并自动解锁 `blockedByIds` 依赖链（同时尊重手动 UI 改动与删除墓碑防复活）。
  - 每次专题内会话完成轮次（`turn.done` / 宿主会话 `running → idle`）时，Hub 自动执行双层同步（0ms 确定性规则 + 可选轻量 HTTP LLM 语义校验），实时推进已闭环/待验收项并推送 `topics.updated`，驱动桌面端与移动端专题卡片进度条与专题概览面板自动刷新。

### 2.3 按目标裁剪上下文继承（Intent-Scoped Context）
- 严禁将历史几百条消息整包塞入新会话。通过 `topic.composeContext(topicId, intent)` 按新会话目标按需装配精简上下文（上限 ~8,000 字符）：
  - `design`（写方案）：目标、活跃/待确认决策、范围边界、外部文档链接；
  - `coding`（开发）：目标、已拍板约束、进行中 P0/P1 阻塞与关联文件路径；
  - `review`（评审）：设计假设、待确认决策、历史已发现风险（防重复编号考古）；
  - `debug` / `verify`（排障/验收）：待验收事项、验收条件、关联历史排障证据。
- 新建会话前在输入框上方展示可展开、可剔除的上下文预览条；执行 **Memory Fork** 时新会话自动继承父会话的 `topicId`。

### 2.4 增量沉淀与防双写踩踏
- **一键沉淀（`topic.extractUpdates`）**：复用 `session-memory-fork` 的对话与计划提取能力，从任意会话提炼候选「决策 / 待跟进 / 外部链接」（保留来源会话与消息 `seq` 溯源），用户确认后增量落入专题。
- **跨目录自动收拢**：专题支持 `linkedWorkspaces[]`，将同一项目下的稀疏 Worktree（如 `workspaces/<task>/`）自动折叠回父目录对应专题，消除侧边栏割裂。
- **并发写提醒**：同一专题中有 ≥ 2 个运行或等待授权的会话时返回非阻塞提示，防止双会话并发互踩。

---

## 3. 通用宿主边界（对齐 [AGENTS.md](../../AGENTS.md) §3.1）

- Lework 核心仅建模通用原语：`Topic`、`TopicDecision`、`TopicItem`、`TopicEvidenceRef`、`TopicExternalLink`、`briefPath`。
- 严禁在核心协议、Hub 或 App 中硬编码任何公司内部平台（如内部项目管理平台、配置中心、发布环境代号或特定业务名）；外部系统双向同步留给插件或用户自定义 Skill，通过 `TopicExternalLink` 与 `briefPath` 承载。

---

## 4. 接续长线工作

打开专题 → 看进展和出处 → 继续主线 → 预览变化 → 随下一条消息同步。

### 4.1 归属与依赖

- 手动归入优先。手动移出后，重启也不会自动归回。
- 关联目录、附加工作区和 worktree 来源只匹配一个活跃专题时才自动归入。多个专题命中时保留独立会话。
- 统计、并发提醒和产物采用同一归属规则。
- 拒绝循环依赖。前置全部完成即唤醒，前置被删除则转待确认。无前置的手动等待继续保留。
- 专题记录先写入再发布。无法解析旧文件时保留原件并返回错误。

### 4.2 专题进展与出处

- 从现有记录展示待确认、阻塞、最近完成和下一步，跳过已归档会话。
- 点进展可定位决策或待跟进。点出处回到来源主机和消息，缺少消息位置时打开来源会话。
- 优先继续最近活跃的主线，缺少主线时继续最近会话。「主线」仅标识会话角色，不会自动向其他会话派工。

### 4.3 已有会话按需同步

- 支持 `feature.topic-changes.v1` 的主机按会话保存上次实际带入的条目摘要。旧主机仍走原有手动同步流程。
- 首次可手动同步。之后当前会话空闲且专题有变化时，输入区提供预览。用户可选择带入或忽略。
- 变更包括决策被取代、事项已完成、条目删除和专题简报更新。超出预算的条目留到下次同步。
- 预览和撤销不更新记录。版本变化时需重新预览。同一会话仅允许一次在途同步，普通消息可排队。
- Hub 托管轮次正常结束后记账。直连外部终端以终端确认接收为准，不判断外部任务是否完成。
- 仅比较已保存的专题内容。手动沉淀产生的决策候选默认待确认。

## 5. 自闭环控制面 MCP（Control Plane MCP）与演进方向

> **架构收敛结论（Thin Harness + Smart Orchestrator Agent）**：停止在 Hub 侧堆叠确定性正则抽取、硬编码进度状态机与单 Case 启发式规则；将跨会话信息获取、长期状态维护与多引擎调度下沉为通用的 **Lework Control Plane MCP (`lework`)**，由轻量快响应的调度 Agent 会话自闭环驱动。

- **全引擎统一注入**：Hub 内嵌环回 Streamable HTTP MCP 网关（`127.0.0.1:<ephemeral>/mcp/<sessionId>`，Bearer 鉴权，仅对 `owner` 会话开放），自动注入 Claude / AGY / DSH / Codex，并以直连桥接方式提供给嵌入式 Pi 引擎。
- **正交原语（零业务硬编码）**：
  - **读信息（只读自动放行）**：`lework_status`、`lework_sessions_list`、`lework_session_read`（流式分片合并为紧凑轮次）、`lework_session_search`、`lework_session_artifact_read`、`lework_session_wait`、`lework_topics_list`、`lework_topic_read`、`lework_watch_list`。
  - **跨会话调度与自闭环唤醒（遵循审批与安全红线）**：`lework_session_spawn`、`lework_session_send`、`lework_session_cancel`、`lework_watch_set` / `lework_watch_cancel`（事件或定时异步唤醒当前会话，零 Token 等待）、`lework_topic_write`（读写受 `PathGuard` 保护的 Markdown 简报与会话分组）、`lework_notify`。
- **安全与防失控红线**：仅 `owner` 可用；禁止权限升级与越权目录创建；嵌套派发深度上限 `2`；连续无人介入自动唤醒熔断上限 `12` 次（人工发消息即重置）；通知按分钟限流。
