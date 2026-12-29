# Lework 专题（Work Topics）架构方案 RFC

> **状态**：已对齐（AGY × Codex 方案共识）· 阶段 1 已合入，阶段 2（Desktop & Mobile 交互闭环）推进中  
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

## 2. 四大核心机制

### 2.1 专题状态与会话状态解耦（防沉默遗忘）
- **会话状态**：仅描述执行期（`idle` / `running` / `waiting_permission` / `error`）。
- **待跟进状态机**：`needs_confirmation（待确认）` → `in_progress（进行中）` → `pending_verify（待验收）` → `done（已完成）`，外加 **`waiting（等待中）`**。
- **依赖链自动唤醒**：支持 `blockedByIds`（如 `新增独立接口 → 业务 A 迁移 & 业务 B 迁移 → 清理旧过渡字段`）。前置全部标记 `done` 时，`waiting` 事项自动重新浮出为 `in_progress`，沉默一个月也不会丢失。

### 2.2 文件优先双向绑定（全引擎原生共享）
- 每个专题默认由 Hub 托管（`LEWORK_HOME/topics.json`），同时支持可选绑定项目内 Markdown 文件（`briefPath`，如 `BRIEF.md` / `TASK.md` / `.lework/topics/*.md`，经 `PathGuard` 严格校验边界）。
- 当绑定了仓库内文件后，不仅 Lework UI 可读可写，直接在终端里跑的 AGY / Codex / Claude 也能直接读取同一份真相文件，彻底打破工具锁死。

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
- **并发写提醒**：同一专题或同一工作区下有 ≥ 2 个运行中会话时返回非阻塞提示，防止双会话并发互踩。

---

## 3. 通用宿主边界（对齐 [AGENTS.md](../../AGENTS.md) §3.1）

- Lework 核心仅建模通用原语：`Topic`、`TopicDecision`、`TopicItem`、`TopicEvidenceRef`、`TopicExternalLink`、`briefPath`。
- 严禁在核心协议、Hub 或 App 中硬编码任何公司内部平台（如 Meego、飞书、特定业务名）；外部系统双向同步留给插件或用户自定义 Skill，通过 `TopicExternalLink` 与 `briefPath` 承载。

---

## 4. 分阶段推进路线图

| 阶段 | 范围 | 交付内容 |
| :--- | :--- | :--- |
| **阶段 1（P0 底座 · 本次推进）** | `protocol-schema/` + `hub/` + `app/shared`（Transport & Grouping） | `feature.work-topics.v1` 协议契约、Hub `TopicStore` 持久化与依赖链唤醒、`topic.*` RPC + `topics.updated` 推送、Fork 自动继承、按目标裁剪上下文与会话增量提取、`BRIEF.md/TASK.md` 自动发现、KMP 客户端 RPC 与跨目录/跨引擎分组模型及全套单测 |
| **阶段 2（P0 交互 · 下一 PR）** | `app/shared` UI（桌面端 + 移动端） | 侧边栏可选二级专题分组 + 杂项折叠、右侧「专题概览」检查器（决策 / 待跟进 / 关联会话 / 聚合产物）、新建会话上下文预览条、会话一键「沉淀到专题」弹窗、并发写内联提醒 |
| **阶段 3（P1 主动防遗漏）** | `hub/` 后台分析 + 全局聚合条 | 会话 `turn.done` 后静默抽取候选风险/决策变更、同源风险跨评审自动合并、跨主机「待你处理」聚合专题待确认项、决策漂移提醒 |
