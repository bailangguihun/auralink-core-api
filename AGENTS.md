# Core 开发入口

使用 ArtLIVE 多仓工作区时，若工作区文件旁有 `PROJECT_MAP.md`，先核对任务目录和版本。先按[开发入口](README.md#开发入口)确定由 Spring Boot 还是独立社区服务处理请求，再按[协作说明](CONTRIBUTING.md#选择验证路径)选择测试。

- 沿控制器、业务服务、存储事务核对权限、请求键和副作用。助手查[请求受理核对](docs/assistant-execution.md#请求受理核对)。社区查[写入回执与钱包读取](community-service/docs/reference-v2.md)。
- 需要数据库的测试先确认隔离库和启用条件，检查实际执行数与跳过项。修改返回结构时核对 Web 解析与 AI 私有协议的兼容范围。
- 交付前对照 [PR 模板](.github/pull_request_template.md#独立审查)记录独立审查与复测。请未参与实现的审查者或新会话从用户要求和实际差异复核。涉及请求受理时核对数据库写入和实际执行数，见[隔离测试](CONTRIBUTING.md#助手与目录-postgresql-专项)。
