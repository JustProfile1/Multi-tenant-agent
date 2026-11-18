# Agent Workbench

Java 控制面 + Python/LangGraph Agent Runtime 的多模型工作台起步项目。开发阶段优先验证 Agent 执行、工作区/会话隔离、上下文压缩、长期记忆索引映射和文件审批闭环。

## 本地启动（Windows PowerShell）

1. 在根目录 `.env` 中填入需要使用的模型 API key。真实 key 只保存在 `.env`，不要提交；`.env.example` 展示可配置项。
2. 安装并启动 Python Runtime：

   ```powershell
   .venv\Scripts\python.exe -m pip install -r ai-runtime\requirements-dev.txt
   Set-Location ai-runtime
   ..\.venv\Scripts\python.exe -m uvicorn app.main:app --reload --host 127.0.0.1 --port 8000
   ```

3. 在另一个终端启动 Java API（需要 JDK 17+；项目带 Maven Wrapper）：

   ```powershell
   Set-Location backend
   .\mvnw.cmd spring-boot:run
   ```

   Java API 监听 `http://localhost:8080`，开发数据库保存在根目录 `.data/workbench`。

4. 安装并启动 Web 工作台：

   ```powershell
   Set-Location frontend
   npm install
   npm run dev
   ```

   打开 `http://localhost:5173`。

也可以在 Windows 资源管理器中双击根目录的 `start-dev.cmd` 一键启动三个服务（Python 8000、Java 8080、前端 5173），或在 PowerShell 执行 `./start-dev.ps1`。脚本会自动寻找 JDK 17+，并打开浏览器；停止服务执行 `./stop-dev.ps1` 或双击 `stop-dev.cmd`。若端口已被旧进程占用，先关闭旧服务。

根目录 `.env` 中的 `INTERNAL_API_KEY` 必须与 Java API 和 Python Runtime 共用。第一次运行默认使用 SQLite 和 Qdrant 本地嵌入式存储，不要求 Docker；要改用 PostgreSQL + Qdrant 服务，可运行 `docker compose up -d`，再把 `.env` 中 `DATABASE_URL` 改为 `postgresql+asyncpg://agent_workbench:local-development-only@localhost:5432/agent_workbench`、设置 `QDRANT_URL=http://localhost:6333`。

架构、请求时序、JWT/BCrypt 和 AI Runtime 核心流程见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

右上角 **Skills** 可以安装经典工作流或创建自定义 Skill。运行开始时，执行步骤会显示“已加载 Skill”，并将已安装 Skill 指令作为受控任务规范传给 AI；工具权限和审批规则仍由 Runtime 硬规则控制。

网站首屏先进入登录/注册页；登录后才加载项目和会话。表单中的“组织 / 租户标识”是多租户隔离边界，本地开发填 `local`，正式环境应由组织邀请或身份系统分配。用户账户保存在 Java H2 的 `.data/workbench.mv.db`，密码只保存 BCrypt 哈希；Python 的 `.data/ai-runtime.db` 保存消息、摘要、执行事件和长期记忆正文，Qdrant 保存长期记忆向量。具体表和召回流程见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 模型厂商和可选模型

模型选择器的厂商目录及模型清单统一由根目录 `.env` 控制，Python Runtime 从这里读取，前端通过 Java 转发的 `GET /api/v1/models` 动态显示，不在 UI 代码中维护模型清单。`.env.example` 提供无密钥模板。配置示例：

```dotenv
MODEL_PROVIDERS=openai,anthropic,google,deepseek,qwen,groq,self_hosted
OPENAI_MODELS=gpt-4.1-mini,gpt-4.1,o4-mini
ANTHROPIC_MODELS=claude-sonnet-4-5,claude-3-7-sonnet-20250219
GOOGLE_MODELS=gemini-2.5-flash,gemini-2.5-pro
DEEPSEEK_MODELS=deepseek-chat,deepseek-reasoner
QWEN_MODELS=qwen-plus,qwen-max
GROQ_MODELS=llama-3.3-70b-versatile
SELF_HOSTED_BASE_URL=http://127.0.0.1:8006/v1
SELF_HOSTED_API_KEY=
SELF_HOSTED_MODELS=qwen2.5-7b-instruct-q4_k_m
SELF_HOSTED_LABEL=自部署 Llama（llama.cpp）
```

编辑 `MODEL_PROVIDERS` 控制显示哪些已支持的厂商；编辑对应的 `<厂商>_MODELS` 变量控制下拉框中的模型和默认模型（列表第一个）。`SELF_HOSTED_BASE_URL` 使用 OpenAI 兼容接口地址并包含 `/v1`，`SELF_HOSTED_API_KEY` 可留空（需要鉴权的服务再填写）。修改 `.env` 后重启 Python Runtime。

余额和模型单价也由 Java 从同一份 `.env` 读取。`MODEL_PRICES_CNY_PER_MILLION` 的格式是 `厂商/模型:输入每百万 Token 单价:输出每百万 Token 单价`，例如 `openai/gpt-4.1-mini:2:8,self_hosted/*:0:0`；这里的价格仅作格式示例，需按你的服务商账单填写。所有计划开放的付费模型都要配置价格，未配置时后端会在预扣阶段拒绝请求。开发测试可设置 `BILLING_MOCK_TOPUP_ENABLED=true` 并通过右上角余额面板充值；这是模拟余额，不会触发真实支付。修改价格或充值开关后重启 Java API。

当前量化模型可用 llama.cpp server 提供接口：

```powershell
E:\AI\llama\llama-server.exe -m "E:\AI\model\qwen2.5-7b-instruct-q4_k_m-00001-of-00002.gguf" --host 127.0.0.1 --port 8006 --jinja --ngl 99 -c 4096
```

随后将 `.env` 中 `SELF_HOSTED_BASE_URL` 设为 `http://127.0.0.1:8006/v1`。模型选择器中的名称会作为 OpenAI 兼容请求的 `model` 字段发送；llama.cpp server 只加载当前模型，因此可使用 `SELF_HOSTED_MODELS` 配置的别名。工具调用是否可用取决于 GGUF 的 chat template 和量化模型本身。

## 当前实现范围

- LangGraph 承载单 Agent 的模型/工具/审批状态流；LiteLLM 统一调用 OpenAI、Anthropic、Gemini、DeepSeek、通义千问、Groq 和自部署 OpenAI 兼容端点（如 llama.cpp server）。LangChain 组件按需增加，不把租户权限或账务交给 Agent 框架。
- Agent 执行过程通过事件流展示安全的步骤摘要：任务接收、模型分析、工具名称/目标、审批等待、工具结果、API 最多 3 次瞬时故障重试和完成/失败状态。界面不会展示模型私有推理原文。
- 项目作为独立工作区文件夹保存，一个项目内可创建多个对话；每个对话的消息与短期上下文单独存储。
- 对话消息和摘要存关系库；超出上下文预算后压缩较早消息，保留最近消息和可追溯的完整会话记录。
- 长期记忆正文和租户/工作区/session scope 存关系库；Qdrant 存 embedding 和检索过滤字段；`memory_vector_map` 将向量 point id 映射回关系库的 canonical memory row。
- 工具包含网页搜索、文件列表/读取/写入/精确文本编辑、长期记忆检索与记忆写入。文件根目录按 tenant/workspace 隔离；“请求批准”会暂停写操作，“完全访问”允许 Agent 继续执行。
- 项目下按文件夹列出多个对话，支持归档/恢复项目和单个对话。新建对话先在 UI 中保持草稿状态；只有发送非空的第一条消息时后端才创建 session。项目归档不删除项目文件或对话，恢复后可继续访问；归档对话可单独恢复。消息与短期上下文按 session 隔离，项目文件由该项目下的对话共享。右侧文件/预览栏独立滚动，聊天滚动仅作用于消息区。

## 安全与当前限制

这是本地开发骨架。Java 已提供 JWT 登录/注册和 BCrypt 密码哈希；默认 `AUTH_ENFORCE=false` 以兼容本地调试，生产应设置 `AUTH_ENFORCE=true`、替换 `JWT_SECRET`，并把本地 H2 换成 PostgreSQL，继续完善 RBAC、MCP 工具审计、速率限制、密钥管理和迁移备份。不要把开发默认配置直接暴露到公网或用于真实多租户数据。

文件工具禁止工作区外路径，单次文件读写上限 1 MB。右侧预览面板支持 UTF-8 文本和 HTML；HTML 在 sandbox iframe 中运行，禁用对外网络访问。PDF/图片等预览器尚未实现。Embedding 默认使用 OpenAI `text-embedding-3-small`，也可以通过 `EMBEDDING_MODEL` 配置兼容的模型；长记忆向量功能需要配置对应供应商的 API key。

## 验证

```powershell
..\.venv\Scripts\python.exe -m pytest ai-runtime\tests
Set-Location frontend
npm run build
```
