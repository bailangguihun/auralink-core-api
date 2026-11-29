# ArtLIVE 管理员控制端

Web 入口为 /admin。具有 ROLE_ADMIN 的账号可从账号页进入。Core 每次判断账号当前权限。所有管理员共享同一角色，账号变更按事务串行执行，至少保留一名可用管理员。

## Core 配置

- 对目标 PostgreSQL 应用 db/postgres/migrations/V019__catalog_admin.sql。使用现有迁移机制记录版本和校验值。
- Core 运行账号需要读写本次新增的 catalog_admin 表和审计序列。发布会写入目录批次、修订、当前选择、来源、作品、媒体和注释表。使用现有 catalog-auth PostgreSQL 连接。
- 在业务运行配置设置 auralink.catalog-admin.enabled=true 和 auralink.catalog-admin.storage-root。存储根使用 Core 可读写的独立绝对路径，放在支持硬链接和原子重命名的同一文件系统。暂存文件与已发布文件都在此根内。已发布媒体在关闭控制端后仍依赖该配置。
- 由数据库操作者在首次启用时将一个已授权的现有账号设为 ROLE_ADMIN，并记录操作。此后通过控制端管理角色。注册继续使用 ROLE_USER。
- Web 与 Core 沿用现有 API 地址和 CORS 配置。管理 API 为 /api/v1/admin/**。

## 导入规则

第一版支持 .xlsx 和 JPEG、PNG，可多选图片或上传 ZIP。工作簿最大 8 MiB，图片最大 24 MiB、5000 万像素。单个 ZIP 最大 70 MiB、解压后最大 512 MiB。单任务最多登记 5000 张图片，图片总计最大 8 GiB。每次可选中最多 500 行发布。

新建任务时填写批次名、稳定的资料来源名称和默认图片授权说明。工作簿保留在暂存区。管理员确认工作表、单行或多行表头范围与列映射，可保存供同来源、同表头的后续任务复用。来源编号和文件名至少映射其一。作品的标题、匹配图片、来源和授权进入发布检查。原始行数据仅存入内部目录来源记录。

完整相对路径优先。规范化路径、同名文件和省略扩展名的候选只有唯一匹配时才自动采用。管理员可以预览和手动选择已上传的图片。重复来源编号或回退图片身份阻止发布。同名作品和相同图片内容提供核对提示。来源编号由资料来源和 Excel 显示值共同确定，图片路径可在编号为空时提供稳定身份。

选中的合格行作为一次目录修订提交。每次提交拥有独立回执和请求 UUID。相同 UUID 与相同行集合的重试返回原回执。文件在提交前落到受控目录，目录事务成功后才对画廊可见。未选中和待处理的行留在导入任务。首次部分发布后固定工作簿与映射，仍可为其他行上传或更换图片。下架保留批次、作品和审计记录。

## 本地验收

运行 Core 仓库的 Maven verify，生成 Spring Boot JAR。使用独立 PostgreSQL 16 的 initdb 和 pg_ctl，以及 Python 测试依赖 psycopg[binary]、openpyxl 和 Pillow。

    python3 tests/run_catalog_admin_acceptance.py --pg-bin /local/postgresql/bin \
      --fixture /local/scratch/new-admin-fixture \
      --jar target/auralink-backend-0.0.1-SNAPSHOT.jar

加上 --web 指向装好依赖的 Web 工作树，--playwright-module 指向本机 Playwright 的 index.mjs，可同时执行真实 Web 浏览器验收。脚本使用新目录、回环监听和合成账号，结束后回收 Java、Next 和 PostgreSQL 进程。旧版 .xls、表内嵌图和特殊媒体格式在收到对应样本后另行复测。
