# ArtLIVE 画智体 · Core API

Core 负责身份与数据权限、画作目录、知识库、国画助手、智能评析和创作任务。仓库还包含单独运行、复用平台身份的 Community 服务。

> 基于 Spring Boot 3.2 与 Java 17。默认本地端口为 `5000`，AI 提供商凭据只保存在服务端。

## 开发入口

先用 `git status -sb`、`git rev-parse HEAD` 核对工作树和版本。新任务从核验过的远端 `main` 起步，协作、验收和发布见[贡献说明](CONTRIBUTING.md)。下表描述这份源码，启用情况另查运行配置和对应发布回执。

| 用户功能 | 从哪里查行为与副作用 | 对应验证 |
| --- | --- | --- |
| 国画助手 | [受理与断线恢复](docs/assistant-execution.md#请求受理核对)区分自动查找和主动关闭旧请求。[基础存储](docs/assistant-foundation.md)管理附件与配额 | [请求关闭与迟到提交](src/test/java/com/auralink/assistant/AssistantExecutionStorePostgresTest.java)需要隔离 PostgreSQL，[维护排空](src/test/java/com/auralink/assistant/AssistantMaintenanceExecutionTest.java)使用模拟依赖 |
| 智能评析 | [控制器](src/main/java/com/auralink/api/v1/critic/PaintingCritiqueController.java)分开查询与提交。[PostgreSQL 执行服务](src/main/java/com/auralink/catalogcritic/PostgresPaintingCritiqueService.java)在写入成功结果前调用[报告校验器](src/main/java/com/auralink/critic/service/CriticResponseValidator.java) | [暂停与历史读取](src/test/java/com/auralink/api/v1/critic/PaintingCritiqueControllerTest.java)、[并发准入](src/test/java/com/auralink/critic/service/PaintingCritiqueAdmissionTest.java) |
| 社区帖子与房间 | [社区 2.0 协议](community-service/docs/reference-v2.md)涵盖身份、写入回执和媒体权限。钱包相关 GET 也可能写库 | [接口与实时通信](community-service/tests/reference.test.mjs)、[独立服务 CI](.github/workflows/community.yml) |
| 画廊、知识库与后台 | [每日推荐](docs/gallery-daily-order.md)、[知识快照](docs/knowledge-snapshots.md)、[画作统计](docs/knowledge-painting-statistics.md)、[管理员导入与发布](docs/admin-console.md) | [知识库测试](src/test/java/com/auralink/api/v1/knowledge)、[管理端验收](tests/run_catalog_admin_acceptance.py) |
| 创作工坊 | [工作流验证](docs/round7-workflow-definition.md)、[执行与恢复](docs/round9b2-creation-execution.md)、[删除历史](docs/creation-history-deletion.md) | [隔离数据库历史删除测试](tests/run_creation_history_postgres.py) |

## 核心能力

| 领域 | 能力 | 启用条件或默认状态 |
| --- | --- | --- |
| 身份与账户 | 注册、登录、JWT 鉴权、用户资料 | 可用 |
| 官方画廊 | 画作检索、每日推荐、详情与收藏 | 可用 |
| MediaAsset | 图片上传、元数据、内容读取与下载 | 可用 |
| AI 导览 | 缓存读取、按需生成与配额保护 | 默认关闭 |
| 私有工作流 | 工作流定义、验证与用户级 CRUD | 默认关闭 |
| Creation 执行 | 有界队列、租约、恢复与提供商适配 | 默认关闭 |
| 国画助手 | 会话、附件、对话、检索与摘要 | 基础存储和执行分别显式启用 |
| 智能评析 | 读取已有报告或提交画作评析 | 新提交受配置和暂停状态约束 |
| 社区服务 | 帖子、房间、墨币与房间 AI 点评 | 独立 Node 服务，按 PostgreSQL 迁移版本与媒体配置开放 |
| 兼容接口 | 旧版上传、描述与音乐生成 API | 保留 |

## 技术栈

- Java 17
- Spring Boot 3.2.4
- Spring Security + JWT
- Spring Data JPA
- Flyway
- SQLite JDBC（本地默认配置）、PostgreSQL JDBC（目录、助手等按配置接入）
- 社区另需 Node.js 22.13+ 和 PostgreSQL
- Maven
- JUnit 5

## 本地运行

以下示例只启动默认配置的 Java 服务。空的 SQLite 文件不含业务数据，默认启动也不建表。需要真实数据副本时先确认隔离实例、迁移版本、媒体目录和配置来源。不要在现有工作树覆盖私有配置。

### 环境要求

- JDK 17+
- Maven 3.6+
- 可选：Guide、Critic、VMM 或其他内部 AI 服务

### 启动步骤

```bash
git clone https://github.com/bailangguihun/auralink-core-api.git
cd auralink-core-api
cp .env.example .env
```

至少为 `.env` 设置安全的 JWT 密钥：

```dotenv
AURALINK_JWT_SECRET=replace-with-a-long-random-secret
SERVER_PORT=5000
AURALINK_DATABASE_URL=jdbc:sqlite:./auralink.db
```

启动开发服务：

```bash
mvn spring-boot:run
```

服务默认监听 [http://localhost:5000](http://localhost:5000)，可通过 `GET /api/health` 检查基础状态。

当进程不从仓库根目录启动时，应在启动前通过 shell、容器或服务管理器设置 `AURALINK_ENV_FILE`。该变量用于定位环境文件，不能依赖目标 `.env` 自己定义。

## 常用命令

| 命令 | 用途 |
| --- | --- |
| `mvn test` | 执行 Maven 测试，核对跳过项。部分数据库用例需要单独配置 |
| `mvn clean package` | 测试并构建可执行 JAR |
| `mvn clean package -DskipTests` | 跳过测试构建 JAR |
| `mvn spring-boot:run` | 启动本地服务 |
| `java -jar target/auralink-backend-0.0.1-SNAPSHOT.jar` | 运行构建产物 |

## 主要 API

除公开健康检查、认证入口和公开画廊资源外，业务接口通常需要 bearer token。

### 身份、账户与健康检查

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/auth/register` | 注册 |
| `POST` | `/api/auth/login` | 登录并获取 token |
| `GET` | `/api/user/profile` | 获取当前用户资料 |
| `GET` | `/api/user/community-identity` | Community 使用的平台身份与实际权限 |
| `GET` | `/api/user/logs` | 获取当前用户生成记录 |
| `GET` | `/api/health` | 健康检查 |

### 官方画作目录

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/api/v1/paintings` | 检索与分页浏览公开画作 |
| `GET` | `/api/v1/paintings/daily` | 获取每日推荐 |
| `GET` | `/api/v1/paintings/{paintingId}` | 获取画作详情 |
| `PUT / DELETE` | `/api/v1/paintings/{paintingId}/favorite` | 收藏或取消收藏 |
| `GET` | `/api/v1/me/favorites/paintings` | 获取当前用户收藏 |

### MediaAsset

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/v1/assets/uploads` | 上传 JPEG/PNG；multipart 字段为 `file` |
| `GET` | `/api/v1/assets/{assetId}` | 获取安全元数据 |
| `GET` | `/api/v1/assets/{assetId}/content` | 内联读取内容，支持 HTTP Range |
| `GET` | `/api/v1/assets/{assetId}/download` | 下载资源 |

API 只公开 UUID 与逻辑 URL，不返回数据库内部 ID、存储键或服务器绝对路径。公开资源可匿名读取，私有资源仅所属用户可访问。

### AI 导览、智能评析与工作流

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET / POST` | `/api/v1/paintings/{paintingId}/guide` | 读取缓存或确保标准导览存在 |
| `GET` | `/api/v1/critic/capability` | 查询 Core 是否允许提交，AI 运行就绪需另行验证 |
| `GET / POST` | `/api/v1/paintings/{paintingId}/critic` | GET 查当前任务，POST 可复用成功结果或触发执行 |
| `GET` | `/api/v1/critic-tasks/{critiqueId}` | 读取指定评析任务 |
| `GET` | `/api/v1/workflow/node-types` | 获取节点能力目录 |
| `GET / POST` | `/api/v1/me/workflows` | 列出或创建私有工作流 |
| `GET / PUT / DELETE` | `/api/v1/me/workflows/{workflowId}` | 管理指定工作流 |
| `POST` | `/api/v1/me/workflows/validate` | 只验证、不保存工作流 |

两套智能评析方案共用[报告样本 v1](src/test/resources/critic-report-v1.json)。最终报告每项 `dimension_assessments[].conclusion` 都须有非空白内容，列表里的空白条目仍可保留。修改时同步核对 [AI 报告定义](https://github.com/bailangguihun/auralink-ai-service/blob/main/critic-service/README.md) 和 Web 解析，在本仓运行 `mvn -B -ntp -Dtest=CriticResponseValidatorTest,PythonCriticProviderTest test`。

跨版本发布时先更新 Core，再更新 AI。旧 AI 返回 HTTP 200 的无效报告由 Core 入库前拒绝。新 AI 拒绝空白结论时返回 HTTP 502 并带 `X-Auralink-Critic-Error: INVALID_RESPONSE`，[Core 适配器](src/main/java/com/auralink/critic/provider/PythonCriticProvider.java)据此保留任务错误码 `INVALID_RESPONSE`。普通 502 仍归入 `PROVIDER_UNAVAILABLE`。旧 Core 会把带标记的 502 也归入服务不可用。

完整协议与错误契约见 [工作流定义](docs/round7-workflow-definition.md)、[提供商适配器](docs/round8-provider-adapters.md) 和 [Creation 执行](docs/round9b2-creation-execution.md)。

社区不包含在 Java JAR 中，沿用 Core 身份校验。其独立运行、schema 1 合同与测试见 [Community foundation](community-service/README.md)；schema 2 API、显式 002 迁移、私有媒体和成长验证见 [图文与作品成长](community-service/LEARNING.md)。原版 2.0 的身份接口、显式 003 迁移、兼容投影、房间/墨币/AI 和测试边界见 [PostgreSQL 移植参考](community-service/docs/reference-v2.md)。

## 配置

可提交的 [`.env.example`](.env.example) 记录 Java 服务的配置项与安全默认值；独立社区服务的私有配置见上述社区文档。常用配置分为：

- 运行与数据：`SERVER_PORT`、`AURALINK_DATABASE_URL`、Flyway 与 JPA 设置
- 身份安全：`AURALINK_JWT_SECRET`、token 有效期、CORS 白名单
- 文件与目录：上传、音频、MediaAsset、官方画作 CSV 与图片目录
- 内部服务：Guide、Critic、Qwen、VMM 的 URL、超时、令牌与并发限制
- 功能开关：Guide、Critic、工作流、Creation 与提供商适配器
- 提供商凭据：Seedream、Qwen 等服务端密钥

真实 `.env`、JWT 密钥、内部令牌与模型提供商凭据不得提交到 Git，也不得下发给 Web 前端。

## 数据库与资源边界

- 普通启动默认使用 `ddl-auto=none` 且关闭自动 Flyway，不会隐式修改数据库结构。
- [Flyway 脚本](src/main/resources/db/migration/)、[PostgreSQL 增量脚本](db/postgres/migrations/)和[社区迁移](community-service/db/)各自有适用前提，先核对目标数据库和已应用版本。
- 既有数据库的基线与迁移只能在明确授权的维护窗口执行。
- 测试必须使用隔离数据库，不得对生产数据库运行测试。
- `catalog/` 引用受控的官方画作文件；`managed/` 保存用户上传及生成资源，两者互相隔离。
- 官方画作导入默认关闭，只有完成数据库准备与资源核验后才能显式启用。

## 安全原则

- 所有 AI 密钥和内部服务令牌仅存在于服务端。
- Guide 与 Critic 通过回环网络和内部 token 通信。
- 远程资源抓取受大小、超时与重定向数量限制。
- Creation 与 AI 能力采用关闭即安全的默认值，并设置并发、配额及队列上限。
- 用户上传、AI 生成资源与官方 Painting 目录保持独立。

## Docker

```bash
docker build -t auralink-core-api .
docker run --rm -p 5000:5000 --env-file .env auralink-core-api
```

生产发布由 [auralink-deploy](https://github.com/bailangguihun/auralink-deploy) 的受控流程管理，不应以本地 Docker 示例替代生产发布步骤。

## 参与贡献

按[贡献说明](CONTRIBUTING.md)完成对应检查。`mvn -B -ntp clean package` 已包含 Maven 测试阶段。涉及迁移、资源目录或 AI 提供商时说明数据边界与回退方式。
