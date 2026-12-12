# Core API 团队协作与发布

本仓含 Spring Boot 后端和独立的 Node 社区服务。先按 [README 开发入口](README.md#开发入口)找到功能、接口和对应测试。关联仓库为 [Web](https://github.com/bailangguihun/auralink-web)、[AI](https://github.com/bailangguihun/auralink-ai-service) 和 [Deploy](https://github.com/bailangguihun/auralink-deploy)。

## 日常协作

先运行 `git status -sb`、`git worktree list`、`git rev-parse HEAD`，确认任务所在分支和未提交工作。接续已有任务时保留其工作树。仅在首次获取仓库时运行以下命令。

```bash
git clone https://github.com/bailangguihun/auralink-core-api.git
cd auralink-core-api
```

新任务从最新 `main` 创建独立分支。以下用未占用的目录和分支举例。

```bash
git fetch origin refs/heads/main:refs/remotes/origin/main
git worktree add --no-track -b feat/example ../core-example origin/main
cd ../core-example
git rev-parse HEAD origin/main
```

修改时同步更新受影响的主文档和测试，标出接口的写入、副作用和兼容要求。按[模板](.github/pull_request_template.md)向 `main` 提 PR，列出关联仓库 PR、验证结果、未覆盖路径与回退办法。只由 `bailangguihun` 在实际规则、必需检查和审查讨论均满足后合并到 `main` 或 `release`。分配 CODEOWNER 与强制批准是两项独立设置，以目标分支现行规则为准。

## 选择验证路径

只使用隔离环境和合成数据。以下命令从 Core 仓库根目录运行。

| 变更范围 | 快速验证 | 还要核对 |
| --- | --- | --- |
| 助手 | `mvn -B -ntp -Dtest=AssistantControllerTest,AssistantMaintenanceExecutionTest test` | [断线受理核对](docs/assistant-execution.md#请求受理核对)还需运行下方[隔离 PostgreSQL 专项](#助手与目录-postgresql-专项) |
| 智能评析 | `mvn -B -ntp -Dtest=PaintingCritiqueControllerTest,PaintingCritiqueAdmissionTest test` | 覆盖提交暂停与并发。Core CI 固定 [v1 样本](src/test/resources/critic-report-v1.json) 的 SHA-256。变更评析时按 [AI 联测说明](https://github.com/bailangguihun/auralink-ai-service/blob/main/critic-service/README.md#三仓评析样本) 核对 AI 生成、旧版响应与 Web 解析 |
| 社区 | 在 `community-service/` 运行 `npm ci --ignore-scripts` 和 `npm test` | [社区 CI](.github/workflows/community.yml)另测 PostgreSQL 并发、成长数据及真实 Core 互操作。打包测试见下文 |

[Core CI](.github/workflows/ci.yml) 使用 Java 17。以下命令仅对本次 Maven 进程清空测试数据库变量，再构建 JAR、验证制品和社区打包规则。完整 CI 还含 Python 3.12、openpyxl 3.1.5、隔离 PostgreSQL 16 启动与迁移检查。

```bash
env -u ASSISTANT_TEST_JDBC_URL -u ASSISTANT_TEST_JDBC_USER -u ASSISTANT_TEST_JDBC_PASSWORD \
    -u ARTLIVE_TEST_JDBC_URL -u ARTLIVE_TEST_DB_USER -u ARTLIVE_TEST_DB_PASSWORD \
    -u CATALOG_REPAIR_TEST_JDBC_URL mvn -B -ntp clean package
python3 scripts/verify-r25-artifact.py target/auralink-backend-0.0.1-SNAPSHOT.jar --output target/r25-artifact-verification.json
python3 -B -m unittest discover -s tests -p 'test_community_bundle.py' -v
```

### 助手与目录 PostgreSQL 专项

普通 Maven 构建可能跳过依赖数据库的测试。每次 `Build core API` 会额外执行九组助手和目录测试。本地先用上面的 `clean package` 准备依赖，再以非 root 用户运行。

```bash
python3 -B -m unittest discover -s tests -p 'test_assistant_postgres_runner.py' -v
evidence="$(mktemp -d)/assistant-postgres"
python3 -B tests/run_assistant_postgres.py --fixture "$evidence"
```

[运行器](tests/run_assistant_postgres.py)默认使用 `/usr/lib/postgresql/16/bin`，其他安装位置可指定 `--pg-bin` 和 `--pg-lib`。它创建临时 PostgreSQL 16 实例，只监听 `127.0.0.1`，自动生成凭据，离线运行 Maven 后关闭并删除实例。若重试后仍无法确认停库，检查会失败并提示保留的私有目录，核实实例已停止后再清理。无需提供数据库连接信息。

每次使用全新的证据目录。`RESULT.json` 记录运行状态，成功时列出实际用例和跳过数。CI 将其保存到 `assistant-postgres-*` 制品。运行器只接受本次 Surefire 报告。每组实际执行数必须达到脚本中 `SUITES` 的下限，当前九组合计至少 131 项，含参数化用例。组内重名、跳过、失败、重跑失败后转绿或漏跑请求归属与关闭测试都会导致检查失败。

### 社区候选包与 Deploy 联测

拆分社区模块、修改打包清单或更新接收器时，在 Core 根目录用下列命令复测。需要 Linux、Node.js 22.13+ 或 24、Python 3 和可信的本地 Deploy 仓库。首次安装需要获取依赖，已安装且缓存齐全时可省略第一行。下面的提交对应 [Community CI](.github/workflows/community.yml) 固定的接收器版本。

```bash
(cd community-service && npm ci --ignore-scripts)
python3 -B -m unittest discover -s tests -p 'test_community_*.py' -v
python3 -B scripts/check_community_compatibility.py --deploy ../deploy \
  --deploy-commit e8d73e312c1aed9f9424a7f76f9610b3fab0764f
```

1. [打包器](scripts/community-release-bundle.py)继续使用显式文件清单。`create` 与 `verify` 都对本次生成的 ZIP 执行[模块检查](scripts/community-module-graph.mjs)。从 `src/main.mjs` 沿相对的静态 import 和 export 递归读取包内 .mjs，拒绝缺失模块、越界路径或语法错误。解析器不执行服务代码。运行时 `import()`、动态读取的资源、外部包导出和接口语义仍需单独测试。
2. [联测脚本](scripts/check_community_compatibility.py)将当前源码复制到临时目录，离线安装锁定的生产依赖并执行原有 sharp 探测。它使用合成运行编号，不写入开发目录的 node_modules。脚本从指定的 Deploy 完整提交读取 `r25/community_bundle.py` 及 `r25/r25_storage.py`，让独立进程验收实际 ZIP、清单及预期来源，再复核包内依赖。结束后清理临时包，仅输出检查结果。Deploy 工作树的未提交改动不参与。
3. 如果新增运行文件，先确认是否涉及兼容性和清单版本调整。Core 漏登时会报告来源和缺失路径，单边扩充 Core 清单时旧接收器会拒绝多出的文件。两侧规则分别评审，更新固定提交前用新旧版本核对兼容性。保留历史演练。联测不执行数据库迁移、服务启动、上传或生产切换。

## main 到 release

阶段验收后从同一仓库的 `main` 向 `release` 发起 PR。保留 `Build core API`、`Verify main-to-release promotion` 及其他现行必需检查。使用 Create a merge commit 保留长期分支历史。冲突通过独立协调 PR 解决并重新验证，禁止直接推送、强推或删除长期分支。

## 当前发布边界

| 工作流 | 触发与产物 | 生产边界 |
| --- | --- | --- |
| [Core 发布](.github/workflows/deploy.yml) | `release` 推送或从该分支手动触发。构建、校验并绑定 JAR 摘要、仓库、提交、运行 ID 与尝试次数 | 仅当 `R25_DEPLOY_ENABLED` 精确为 `true` 时进入 `production` 环境的发布任务，否则摘要记录 `NOT_DEPLOYED` |
| [社区打包](.github/workflows/community-package.yml) | `release` 推送，独立测试和打包 Node 服务 | 只生成候选包。安装、数据库迁移和激活依照 [Deploy 社区发布流程](https://github.com/bailangguihun/auralink-deploy/blob/main/docs/community-reference-v2-publication.md)分别核验 |

Core 发布任务核对服务器公钥，通过已安装的 R25 控制器准备接收、拉取精确候选并受控发布，随后检查公网健康。执行前核对实际控制器版本、兼容策略、开关、环境审批及恢复入口。保留共享锁、进程身份、事务和恢复证据，禁止绕开控制器手动替换 JAR 或进程。超时或失败先核对事务和当前版本，不能假定已经回退。

跨仓记录应区分合并、制品、发布回执、实际版本、公网健康和业务验收，列出匹配的 Web、Core、AI 与 Deploy 版本以及配置、数据库变化和回退版本。具体发布状态以该次运行和受管环境证据为准。

## 数据与密钥

代码发布与画作批次导入分别验收。`tools/catalog_batch/validate.py` 只校验输入文件，批次回滚工具应先确认实际数据库结构和目标批次。私有配置、凭据、生产数据、用户文件和模型权重不得进入 Git 或验证日志。README 的本地 SQLite 和 Docker 示例仅适用于开发。
