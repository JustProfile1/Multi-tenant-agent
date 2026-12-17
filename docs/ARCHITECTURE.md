# Enterprise Multi-Model & Multi-Tenant Agent Orchestration Platform — Architecture Design

本文档详细阐述平台的分层架构、多租户安全边界、高并发账务一致性设计、多模型容错降级策略、三层分级记忆机制及全链路 SSE 流式与 HITL 审批闭环。

---

## 1. 总体分层架构（Control Plane vs. Execution Plane）

系统严格拆分 **Java 控制面** 与 **Python 执行面**，职责清晰解耦：
- **Java Control Plane (`backend/`, Spring Boot 3.5.7 / Java 17)**：负责系统唯一权威事实（Source of Truth）—— 身份认证（JWT + BCrypt）、`Tenant → Workspace → Session` 权限边界、财务预扣/实扣/对账账本、Skills 元数据持久化及面向浏览器的 SSE 代理与结算。**不将权限校验或账务逻辑交给任何 LLM/Agent 框架。**
- **Python Execution Plane (`ai-runtime/`, FastAPI / LangGraph / LiteLLM)**：专注 AI 编排与状态图执行 —— LiteLLM 多模型路由与退避重试降级、LangGraph 工具与 HITL 审批状态机、三层分级记忆（Redis L1 + Sliding-Window L2 + Qdrant L3）、路径沙箱文件工具与 `RunEventBus` 实时事件流。

```mermaid
flowchart TB
    subgraph Client["React 18 + TypeScript Frontend"]
        Auth["AuthView (JWT + Tenant ID)"]
        Parallel["useSessionRuns (Record&lt;sessionId, SessionRunState&gt;)"]
        Sandbox["RightWorkbench (CSP Sandboxed HTML iframe)"]
        Dash["UsageModal &amp; SkillsModal"]
    end

    subgraph ControlPlane["Java Control Plane (Spring Boot 3.5 · :8080)"]
        Filter["JwtAuthenticationFilter + TenantContextResolver"]
        WC["WorkbenchController"]
        BC["BillingController &amp; BillingService"]
        SC["SkillController &amp; SkillService"]
        SSEProxy["RunStreamService (SseEmitter + Real-Time Settlement)"]
        Lock["DistributedLockService (Redis SET NX PX + Lua / Striped Fallback)"]
        Recon["BillingReconciliationScheduler"]
    end

    subgraph ExecutionPlane["Python Execution Plane (FastAPI · :8000)"]
        API["Internal API (X-Internal-Api-Key)"]
        Graph["AgentService (LangGraph StateGraph)"]
        Router["Multi-Model Router (LiteLLM · 3x Retry · Fallback · TTFT)"]
        Bus["RunEventBus (Async Pub/Sub + Ring Buffer)"]
        L1["L1 SessionCache (Redis / Memory TTL)"]
        L2["L2 ContextManager (tiktoken Sliding Window)"]
        L3["L3 MemoryService (Singleton AsyncQdrantClient)"]
        Tools["Path-Jailed File Tools + Web Search + SkillRegistry (JSON Schema)"]
    end

    subgraph Infra["Stateful Infrastructure"]
        MySQL[("MySQL 8.0 / H2")]
        Redis[("Redis 7")]
        Qdrant[("Qdrant Vector DB")]
    end

    Client -- "Bearer JWT + X-Tenant-Id" --> Filter
    Filter --> WC & BC & SC
    WC --> SSEProxy
    WC & BC --> Lock
    BC & SC & WC & Recon --> MySQL
    Lock --> Redis
    SSEProxy -- "GET /internal/runs/{id}/stream" --> API
    WC -- "POST /internal/runs" --> API
    API --> Graph & Bus
    Graph --> Router & L1 & L2 & L3 & Tools
    L1 --> Redis
    Bus -. "Optional Pub/Sub" .-> Redis
    L2 --> MySQL
    L3 --> Qdrant
    L3 --> MySQL
```

---

## 2. 严格多租户隔离模型（Tenant → Workspace → Session）

1. **JWT 强制声明绑定**：
   - `JwtAuthenticationFilter` 解析 HMAC-SHA256 JWT，提取 `sub (user_id)`、`tenant_id`、`username`、`roles`。
   - 若请求同时携带 `X-Tenant-Id` 且与 JWT 中 `tenant_id` 不一致，立即返回 `403 Forbidden`。
   - 默认 `app.auth.enforce=true`，未携带有效 Bearer JWT 访问受保护业务接口返回 `401 Unauthorized`。
2. **杜绝默认租户回退漏洞**：
   - 所有控制面控制器均通过 `TenantContextResolver.resolveTenantId(authTenantId, headerTenantId)` 解析租户。对于已认证请求，**即使省略 `X-Tenant-Id` Header，也严格锁定为 JWT 签发的 `authTenantId`，绝不回退到 `"local"`**。
3. **存储与文件物理隔离**：
   - 关系型表（`workspaces`, `agent_sessions`, `agent_runs`, `billing_*`, `skills`, `chat_messages`, `memory_items`）均以 `tenant_id` 作为查询必备谓词。
   - 工作区文件根目录按 `WORKSPACES_ROOT/{tenant_id}/{workspace_id}` 划分，`file_tools.safe_path` 通过 `Path.resolve()` 严格校验路径边界，拒绝 `..` 穿越、符号链接及超过 1 MB 的读写。
   - Qdrant 向量查询强制附加 `must=[tenant_id, workspace_id]` 过滤条件，且召回点必须通过 `memory_vector_map` 回表连接规范 SQL 记录并二次校验 `tenant_id` / `workspace_id` / `scope`。

---

## 3. 高并发账务引擎与对账状态机

所有金额均以 **人民币微元（micros of CNY，`1 CNY = 1,000,000 micros`）整数** 计算，避免浮点舍入误差。

### 3.1 四重并发防线
1. **Redis 分布式锁（`DistributedLockService`）**：
   - 按账户维度加锁 `lock:billing:acct:{tenantId}:{userId}`。
   - 采用 `SET key uuid NX PX ttl` 获取锁，释放时执行原子 Lua 脚本校验 token 一致后删除，避免误删他线程锁。
   - 当 `app.redis.enabled=false` 时自动降级为 256 分段公平 `ReentrantLock`，确保零基础设施开发和单元测试同样强一致。
   - **锁包裹数据库事务**（`TransactionTemplate` 位于分布式锁内部）：确保事务 `COMMIT` 完成后再释放锁，杜绝读已提交隔离级别下的脏读竞争。
2. **幂等键去重**：`billing_reservations`、`billing_topups`、`billing_ledger` 均建立 `UNIQUE(tenant_id, user_id, idempotency_key)` 唯一约束，客户端重试风暴下最多扣费一次。
3. **数据库乐观锁（Optimistic Locking）**：
   - `billing_accounts` 维护 `version BIGINT NOT NULL DEFAULT 0`。
   - 扣减与结算执行带版本条件更新：
     ```sql
     UPDATE billing_accounts
     SET available_balance_micros = available_balance_micros - ?,
         reserved_balance_micros  = reserved_balance_micros + ?,
         version                  = version + 1,
         updated_at               = CURRENT_TIMESTAMP
     WHERE tenant_id = ? AND user_id = ? AND version = ? AND available_balance_micros >= ?
     ```
   - 发生版本冲突时自动有界重试（默认最多 6 次）；余额不足立即快速失败返回 `402 Payment Required`，数据库层同时设置 `CHECK (available_balance_micros >= 0)` 兜底。
4. **状态机与异步对账调度器（`BillingReconciliationScheduler`）**：

```mermaid
stateDiagram-v2
    [*] --> RESERVED : reserve() 预扣冻结保守预算
    RESERVED --> SETTLED : 运行完成且 usage.precise=true\n实扣多退少补 + 写 usage_records &amp; ledger
    RESERVED --> RELEASED : 运行 failed / cancelled\n全额释放预扣冻结金额
    RESERVED --> RECONCILING : usage 不精准 / 超额余额不足 /\n上游超时或滞留超过 5 分钟
    RECONCILING --> SETTLED : 定时对账核实最终用量并补扣成功
    RECONCILING --> RELEASED : 定时对账核实任务已失败或取消
    SETTLED --> [*]
    RELEASED --> [*]
```

---

## 4. 全链路 SSE 流式输出与 HITL 审批闭环

```mermaid
sequenceDiagram
    autonumber
    participant UI as React Frontend
    participant Java as Java Control Plane
    participant Py as Python Execution Plane
    participant LLM as LiteLLM Multi-Model

    UI->>Java: POST /api/v1/workspaces/{ws}/runs (idempotency_key)
    Java->>Java: 分布式锁 + 乐观锁预扣预算 (RESERVED)
    Java->>Py: POST /internal/runs (注入启用中的 Skills)
    Py-->>Java: 200 { run_id, status: "running" } (后台异步启动 Graph)
    Java-->>UI: 200 { run_id, session_id, billing: RESERVED }

    UI->>Java: GET /api/v1/runs/{run_id}/stream (Bearer JWT, Accept: text/event-stream)
    Java->>Py: GET /internal/runs/{run_id}/stream (SseEmitter 代理)

    Py->>LLM: acompletion(stream=True) [失败最多退避重试 3 次，自动降级备用模型]
    LLM-->>Py: 流式 Token / Tool Call (统计 TTFT ms)
    Py-->>Java: SSE: step / fallback / delta / tool_call
    Java-->>UI: SSE 实时渲染步骤、降级徽章、TTFT 与流式文本

    alt 命中受控写操作 (write_file / edit_file / remember_fact / HITL Skill)
        Py-->>Java: SSE: approval_required (状态落库 pending_approval)
        Java-->>UI: 渲染 ApprovalCard 人工审批卡片
        UI->>Java: POST /api/v1/runs/{run_id}/approvals/{approvalId} { approved: true }
        Java->>Py: POST /internal/runs/{run_id}/approvals/{approvalId}
        Py->>Py: 执行工具并将剩余图执行提交至后台异步任务
        Py-->>UI: 返回 status: "running"，前端重连 SSE 继续实时流式输出
    end

    Py-->>Java: SSE: done { status: "completed", usage, served_provider, served_model }
    Java->>Java: RunStreamService 实时触发 billing.settle() (多退少补)
    Java-->>UI: SSE: done (附带最新 SETTLED 账单与余额)
    UI->>UI: 自动刷新聊天记录、工作区文件树与余额面板
```

---

## 5. 三层分级记忆与多模型容错架构

```mermaid
flowchart TD
    Msg["New User Message"] --> Invalidate["Invalidate L1 Session Cache"]
    Invalidate --> L1Check{"L1 Redis Session Cache\nsession:{tenant}:{ws}:{session}"}
    L1Check -- "Hit" --> Ready["Context Ready"]
    L1Check -- "Miss" --> LoadDB["Load ChatMessages + SessionContext from SQL"]
    LoadDB --> ActiveCheck{"Estimate Tokens(summary + unsummarized_active_rows)\n> CONTEXT_MAX_TOKENS?"}
    ActiveCheck -- "No" --> SaveL1["Write L1 Cache (TTL 1800s)"]
    ActiveCheck -- "Yes (and active_rows > recent_window)" --> Compress["L2 Sliding-Window Summarizer\nCompress older active rows -> update summarized_through_id\nRecord raw_tokens, compressed_tokens, saved_ratio"]
    Compress --> SaveL1
    SaveL1 --> L3Recall["L3 Qdrant Semantic Recall\nFilter: must(tenant_id, workspace_id) + should(workspace, session)\nJoin memory_vector_map -> canonical memory_items"]
    L3Recall --> Prompt["Assemble System Prompt + Active Skills + L3 Memories + L2 Context"]
    Prompt --> Primary["Primary Model\n(3x Exponential Backoff on 408/425/429/5xx)"]
    Primary -- "Success" --> Done["Stream Tokens + Track TTFT &amp; Usage"]
    Primary -- "Exhausted" --> Backup["Fallback Chain\n(MODEL_FALLBACK_CHAINS -> Default Configured Providers)"]
    Backup --> EmitFB["Emit SSE 'fallback' + Track served_provider/served_model"]
    EmitFB --> Done
```

---

## 6. 数据库 Schema 兼容性说明

- `backend/src/main/resources/schema.sql` 完全兼容 **MySQL 8.0** 与 **H2 (`MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE`)**：
  - 所有索引均内联声明在 `CREATE TABLE IF NOT EXISTS` 中（避免 MySQL 8.0 不支持的 `CREATE INDEX IF NOT EXISTS`）。
  - 全部长文本列使用标准 `TEXT`（替代 H2 专有 `CLOB`），移除了 MySQL 8.0 不支持的 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`。
  - Java 侧通过 `SqlRowUtils` 实现大小写无关的列读取，消除 H2 大写列名与 MySQL 小写列名的差异。
- `ai-runtime` 通过 SQLAlchemy 2.0 Async 同时支持 `mysql+aiomysql://`（Docker/生产）、`postgresql+asyncpg://` 和 `sqlite+aiosqlite://`（零依赖开发/测试）。
