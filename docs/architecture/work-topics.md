# Lework 专题（Work Topics）与自闭环控制面 MCP 架构

> **状态**：方案 A 已落地（薄底座 + 普通 Markdown 简报 + 自闭环控制面 MCP `lework`）  
> **原则**：**Thin Harness + Smart Orchestrator Agent** — 零后台正则/LLM 自动对账，零闲置烧 Token，零 Jira 表单负担；专题聚焦「目录内平权分组 + 一份普通 Markdown 真相文件」，所有跨会话信息拉取、调度与状态更新交由轻量快响应的 Agent 会话通过 `lework` MCP 自主完成。

---

## 1. 心智模型与全端术语

```text
Host（Lework Hub 主机）
└── Project（项目目录：由物理路径 cwd 界定）
    ├── ◈ Topic（专题：可选的轻量分组 + 一份普通 Markdown 简报）
    │   ├── 专题简报（绑定仓库 BRIEF.md / TASK.md，或由 Hub 托管在 LEWORK_HOME/topic-briefs/<id>.md）
    │   └── Sessions（关联会话：跨引擎、跨子目录聚合；可指定一个总控会话负责调度与记账）
    ├── ○ Session（独立会话：与专题一级平权并列，按最近活跃时间混排）
    └── ▸ 杂项 / 探活（可选折叠明显无价值的空探活会话）
```

- 无专题的目录外观与普通平铺会话列表完全一致（此刻没用的，就不出现）。
- 新建默认仍是普通会话；聊深后随时可一键「升级为专题」或「归入已有专题」。

---

## 2. 唯一真相与零丢数据兼容（Zero-Data-Loss）

- **唯一真相文件**：每个专题的真相直接以普通 Markdown 维护（仓库内 `briefPath` 或 Hub 托管 `topic-briefs/<topicId>.md`），人和任意引擎（Claude / Codex / AGY / DSH / Pi）均可直接读写。
- **老数据 100% 兼容不丢项（无破坏性清空开关）**：
  - 协议层保留 `TopicDecision` / `TopicItem` 兼容字段，不破坏老版本 Mobile / Desktop 客户端；原始结构化记录始终保留可读，任何普通简报编辑都不会消费或清空历史记录。
  - 若旧专题存在历史 `decisions` / `items` / `links` 且未绑定仓库文件，Hub 自动将其完整渲染进托管 Markdown 简报（完整保留优先级、状态、依赖 `blockedByIds`、外部等待 `waitingFor`、验收条件与会话出处 `evidence`）。
  - 凡仍包含历史结构化事项的专题（无论已绑定仓库 `BRIEF.md` 还是 Hub 托管），客户端在简报下方显式展示只读「历史待跟进与决策」，支持来源跳转与无损「复制到简报」；`lework_topic_read` 同步以只读字段返回给 Agent，确保零遗漏。

---

## 3. 自闭环控制面 MCP（`lework` Control Plane MCP）

- **全引擎统一注入**：Hub 内嵌环回 Streamable HTTP MCP 网关（`127.0.0.1:<ephemeral>/mcp/<sessionId>`，Bearer 鉴权，仅对 `owner` 会话开放），自动注入 Claude / AGY / DSH / Codex，并以直连桥接提供给嵌入式 Pi。
- **16 个正交原语（零业务硬编码）**：
  - **只读观测（9 个，ACP 自动放行）**：`lework_status`、`lework_sessions_list`、`lework_session_read`（流式分片合并为紧凑轮次）、`lework_session_search`、`lework_session_artifact_read`、`lework_session_wait`（零 Token 同步等待）、`lework_topics_list`、`lework_topic_read`、`lework_watch_list`。
  - **跨会话调度与异步自唤醒（7 个，遵循审批与护栏）**：`lework_session_spawn`、`lework_session_send`、`lework_session_cancel`、`lework_watch_set` / `lework_watch_cancel`（事件或定时零 Token 异步唤醒当前会话，支持 `any / all / each`）、`lework_topic_write`（读写 Markdown 简报与会话分组）、`lework_notify`。
- **安全与防失控红线**：仅 `owner` 可用；禁止同步自发消息与低权限提权；嵌套派发深度上限 `2`；连续无人介入自动唤醒熔断上限 `12` 次（人工发消息即清零）；通知每分钟限流 `6` 次；仓库简报路径严格受 `PathGuard` 约束。
