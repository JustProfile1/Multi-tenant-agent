# Enterprise Multi-Model & Multi-Tenant Agent Orchestration Platform

> **Java Control Plane (Spring Boot 3.5 / Spring Security JWT + BCrypt / MySQL 8.0 / Redis) + Python Execution Plane (FastAPI / LangGraph / LiteLLM / Qdrant / SSE) + React & TypeScript Parallel Workbench**

面向企业场景的多模型、多租户 AI Agent 编排与计量平台。系统采用 **控制面与执行面分离（Control Plane / Execution Plane）** 架构，严格实现 `Tenant → Workspace → Session` 三级资源与数据隔离，覆盖多模型自动容灾降级、高并发账务预扣与对账、三层分级记忆压缩、动态热注册 Skills、Human-in-the-Loop（HITL）人工审批及全链路 SSE 流式推送。

---

## 核心架构特性（Key Highlights）

| 模块 | 核心工程实现 |
| :--- | :--- |
| **控制面与三级多租户隔离** (`backend/`) | Spring Boot 3.5.7 + Java 17 + Spring Security Stateless JWT + BCrypt(12)；`TenantContextResolver` 强制从 JWT 提取 `tenant_id`，缺省 `X-Tenant-Id` 绝不回退 `"local"`，跨租户伪造直接 403/404 拦截。 |
| **高并发账务与精准计量** (`BillingService`) | **Redis `SET NX PX` + Lua 原子解锁分布式锁**（支持零依赖本地分段锁自动降级）+ **幂等键去重** (`UNIQUE(tenant_id, user_id, idempotency_key)`) + **MySQL 事务与版本号乐观锁** (`version = version + 1`) + `RESERVED → SETTLED \| RELEASED \| RECONCILING` 异步对账状态机。经 **200 并发压测验证：0 超扣、0 负余额、0 重复计费**。 |
| **多模型网关与自动降级** (`ai-runtime/app/providers.py`) | 基于 LiteLLM 统一接入 OpenAI / Anthropic / Gemini / DeepSeek / 通义千问 / Groq / 自部署 OpenAI 兼容推理服务（vLLM / llama.cpp）。瞬时故障（408/425/429/5xx/Timeout）执行 **3 次指数退避重试**，耗尽后按 `MODEL_FALLBACK_CHAINS` **自动降级至备用模型**，实时推送 `fallback` 事件并按实际服务模型结算。 |
| **全链路真 SSE 流式与 TTFT 监控** (`streaming.py` / `RunStreamService`) | Python `RunEventBus` + FastAPI `StreamingResponse (text/event-stream)` → Java `SseEmitter` 实时透传 → React `fetch + ReadableStream`（携带 JWT Header）。增量流式输出 Token，精准统计 **TTFT（首字延迟 ms）**，运行结束/失败时由 Java 实时触发账务结算或释放。 |
| **三层分级记忆与上下文压缩** (`cache.py` / `context.py` / `memory.py`) | **L1** Redis 短期会话缓存（TTL + 新轮次自动失效）；**L2** 滑动窗口摘要压缩（基于 `tiktoken` 精准度量活跃窗口，修复历史行重复触发问题，24 轮长对话实测节省 **>40% Token**）；**L3** 单例 `AsyncQdrantClient` 语义检索（强制 `tenant_id` & `workspace_id` 过滤 + `memory_vector_map` 回表关联规范 SQL 记录）。 |
| **动态 Skills 热注册与 HITL 审批** (`skills.py` / `SkillController`) | 支持内置工作流安装与自定义 Skill 完整 CRUD（创建、编辑、启停、删除），支持为 Skill 配置 **JSON Schema 参数校验** 与 **`requires_approval` 门控**；写文件、改文件、写记忆及受控 Skill 在 `request_approval` 模式下暂停并等待人工批准，批准后异步恢复并继续通过 SSE 推送。 |
| **多会话并行前端工作台** (`frontend/`) | React 18 + TypeScript 5.7 模块化组件；基于 `Record<string, SessionRunState>` 实现**真正的多会话并行 SSE 运行**（切换会话互不阻塞）；右侧独立滚动工作区文件树与 **CSP 沙箱 HTML 预览**；14 日堆叠柱状图 + 按模型成本拆分 + 最近 30 条账单仪表盘。 |

---

## 系统架构概览

完整架构设计、时序图、计费状态机与接口规范请查阅 **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**。

```mermaid
flowchart LR
    UI["React + TypeScript Workbench\n(Parallel SSE / Sandbox Preview)"]
    CP["Java Control Plane\n(Spring Boot 3.5 · JWT · Billing · Skills · SSE Proxy)"]
    EP["Python Execution Plane\n(FastAPI · LangGraph · LiteLLM · RunEventBus)"]
    MYSQL[("MySQL 8.0 / H2\nAccounts · Ledger · Sessions · Memories")]
    REDIS[("Redis 7\nDistributed Lock · L1 Cache · Pub/Sub")]
    QDRANT[("Qdrant\nL3 Tenant-Scoped Vectors")]
    LLM["Multi-Model Providers\nOpenAI / DeepSeek / Qwen / Anthropic / Self-Hosted"]

    UI -- "HTTPS / JWT / SSE" --> CP
    CP -- "Internal API Key / SSE" --> EP
    CP --> MYSQL
    CP --> REDIS
    EP --> MYSQL
    EP --> REDIS
    EP --> QDRANT
    EP -- "Retry(3x) + Auto Fallback" --> LLM
```

---

## 目录结构

```text
Multi-tenant-agent/
├── backend/                     # Java 17 + Spring Boot 3.5.7 控制面
│   ├── src/main/java/dev/agentworkbench/
│   │   ├── config/              # SecurityConfig, WebConfig (CORS & SSE)
│   │   ├── security/            # JwtService, JwtAuthenticationFilter, TenantContextResolver
│   │   ├── controller/          # AuthController, WorkbenchController, BillingController, SkillController
│   │   ├── service/             # BillingService, DistributedLockService, RunStreamService, SkillService, AiRuntimeClient
│   │   ├── repository/          # SqlRowUtils (MySQL 8.0 / H2 大小写无关兼容层)
│   │   ├── dto/                 # Java 17 Typed Records
│   │   └── exception/           # ApiException, GlobalExceptionHandler (@RestControllerAdvice)
│   ├── src/main/resources/      # application.properties, schema.sql (MySQL 8.0 & H2 兼容)
│   ├── src/test/java/           # 16 个 JUnit 5 测试（含 200 并发压测与跨租户隔离验证）
│   └── Dockerfile
├── ai-runtime/                  # Python 3.13 + FastAPI + LangGraph + LiteLLM 执行面
│   ├── app/
│   │   ├── main.py              # FastAPI Lifespan, SSE /stream, Async HITL Resume, Skills API
│   │   ├── agent.py             # LangGraph StateGraph 编排与事件驱动状态流
│   │   ├── providers.py         # LiteLLM 路由、3 次指数退避重试、自动降级与 TTFT 统计
│   │   ├── streaming.py         # RunEventBus 异步发布/订阅与 SSE 帧编码
│   │   ├── cache.py             # L1 Redis 短期会话缓存（含内存 TTL 自动回退）
│   │   ├── context.py           # L2 滑动窗口摘要压缩（tiktoken + 节省率统计）
│   │   ├── memory.py            # L3 Qdrant 向量检索 + memory_vector_map 规范表回表
│   │   ├── skills.py            # 动态 SkillRegistry + JSON Schema 校验
│   │   ├── tools.py & file_tools.py # 路径沙箱文件工具、联网检索、记忆工具
│   │   └── database.py & models.py  # SQLAlchemy Async (MySQL 8.0 / SQLite)
│   ├── tests/                   # 21 个 pytest 异步单元与集成测试
│   └── Dockerfile
├── frontend/                    # React 18 + TypeScript 5.7 + Vite 工作台
│   ├── src/
│   │   ├── hooks/useSessionRuns.ts  # 多会话并行 SSE 状态机
│   │   ├── components/          # AuthView, Sidebar, ChatPanel, ActivityTimeline, ApprovalCard, RightWorkbench, UsageModal, SkillsModal
│   │   ├── api.ts & types.ts    # Typed REST 客户端 + 带 JWT Header 的 SSE ReadableStream 解析器
│   │   └── App.tsx & styles.css
│   ├── Dockerfile & nginx.conf  # Nginx SPA + 关闭缓冲的 SSE 反向代理
├── benchmarks/
│   └── concurrency_billing_bench.py # 200 并发账务预扣/幂等压测脚本
├── docs/ARCHITECTURE.md         # 架构设计、Mermaid 时序/状态图与 API 手册
├── docker-compose.yml           # MySQL 8.0 + Redis 7 + Qdrant + Backend + Runtime + Frontend 一键编排
└── .env.example                 # 无密钥环境变量模板
```

---

## 快速启动（Quickstart）

### 方式一：Docker Compose 完整生产栈（MySQL 8.0 + Redis 7 + Qdrant + 全服务）

```bash
cp .env.example .env
# 在 .env 中填入至少一个模型厂商 API Key（如 OPENAI_API_KEY / DEEPSEEK_API_KEY / DASHSCOPE_API_KEY）
docker compose up --build -d
```

启动后访问：
- **Web 工作台**：`http://localhost:3000`
- **Java 控制面 API**：`http://localhost:8080/health`
- **Python 执行面**：`http://localhost:8000/health`

### 方式二：零基础设施本地开发（嵌入式 H2 + SQLite + 本地 Qdrant + 本地分段锁）

适合无 Docker 环境快速体验与调试（无需预装 MySQL / Redis / Qdrant）：

1. 复制 `.env.example` 为 `.env`，填入模型 API Key。
2. 启动 Python 执行面：
   ```powershell
   python -m pip install -r ai-runtime\requirements-dev.txt
   Set-Location ai-runtime
   python -m uvicorn app.main:app --reload --host 127.0.0.1 --port 8000
   ```
3. 启动 Java 控制面（需 JDK 17+）：
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
   Set-Location backend
   .\mvnw.cmd spring-boot:run
   ```
4. 启动前端工作台（需 Node 20+）：
   ```powershell
   Set-Location frontend
   npm install
   npm run dev
   ```
   打开 `http://localhost:5173`，注册账户即可进入工作台。

---

## 自动化测试与 200 并发压测验证

```powershell
# 1. Java 控制面 JUnit 5 测试（16 个用例，含 200 并发账务压测、Redis Lua 锁、SSE 结算与跨租户隔离）
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
Set-Location backend
.\mvnw.cmd test

# 2. Python 执行面 pytest 异步测试（21 个用例，含重试降级、SSE TTFT、>40% 上下文压缩、Qdrant 隔离、HITL 与 Skills Schema 校验）
Set-Location ..\ai-runtime
python -m pytest -v

# 3. 前端 TypeScript 类型检查与生产构建
Set-Location ..\frontend
npm run build

# 4. 200 并发计费完整性与延迟压测（支持 --self-test 零依赖自检 或 --target http://localhost:8080 实测）
Set-Location ..
python benchmarks/concurrency_billing_bench.py --self-test --concurrency 200
```

---

## 核心 API 速览

| 分类 | 接口 | 说明 |
| :--- | :--- | :--- |
| **认证** | `POST /api/v1/auth/register`, `POST /api/v1/auth/login`, `GET /api/v1/auth/me` | 多租户 BCrypt 注册与 Stateless JWT 签发校验 |
| **工作区与会话** | `GET/POST /api/v1/workspaces`, `POST /api/v1/workspaces/{id}/archive`, `GET /api/v1/workspaces/{id}/sessions` | 严格租户隔离的项目与会话管理（首条消息懒创建 Session） |
| **Agent 运行与 SSE** | `POST /api/v1/workspaces/{id}/runs`, `GET /api/v1/runs/{runId}/stream`, `POST /api/v1/runs/{runId}/approvals/{approvalId}` | 预扣发起运行、实时 SSE 事件流推送、HITL 异步审批恢复 |
| **账务与成本监控** | `GET /api/v1/account/usage`, `POST /api/v1/account/topups` | 余额/冻结/可用、14 日堆叠用量、按模型拆分、最近 30 条流水与幂等模拟充值 |
| **Skills 热注册** | `GET/POST /api/v1/skills`, `POST /api/v1/skills/{slug}/install`, `PUT /api/v1/skills/{id}`, `PATCH /api/v1/skills/{id}/toggle`, `DELETE /api/v1/skills/{id}` | 内置技能安装、自定义 JSON Schema Skill 热注册与启停管理 |
| **安全沙箱文件** | `GET /api/v1/workspaces/{id}/files`, `GET /api/v1/workspaces/{id}/file` | Path-Jailed 工作区只读/受控写入（单文件 ≤ 1 MB，禁止越权穿越） |
