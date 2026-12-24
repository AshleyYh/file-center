# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 模块与依赖

Spring Boot 2.3.x / Java 8 的多模块 Maven 工程，作为 Starter 被宿主项目（稽核系统）依赖，无启动类。

- `file-center-core`：宿主 SPI（`FileIdentityProvider`、`FilePermissionProvider`）、存储 SPI（`StorageFactory`、`StorageProvider`）、`fc:` 文件引用与通用工具
- `file-center-persistence`：基于 `JdbcTemplate` 的 `FileStore`（任务、文件引用、下载包、操作日志），`TicketStore` 及 Redis 票据实现，以及 MySQL / PostgreSQL 建表与升级脚本
- `file-center-storage-fastdfs`：FastDFS 适配器，`supportsParallelUpload`/`supportsBatchedAppend` 均为 `false`，固定一片一请求顺序写入
- `file-center-storage-s3`：S3 协议适配器（AWS SDK v2，MinIO/RustFS），`supportsBatchedAppend`/`supportsSequentialAppend` 为 `false`，覆写 `openWriter` 用原生 multipart 写异步 ZIP；测试用 JDK HttpServer 桩模拟 S3
- `file-center-spring-boot-starter`：自动配置、`FileCenter` 宿主入口、HTTP 控制器、上传/分片校验/下载/异步打包及 `Jobs` 后台工作循环
- `file-center-admin`：可选管理接口（`/admin`），需要宿主权限 `fileCenter:admin` / `fileCenter:download`
- `file-center-sdk-web`、`file-center-sdk-uniapp`：浏览器与 uni-app 上传/下载 SDK（原生 ESM）；`file-center-sdk-uniapp` 与稽核工程的 `audit-android/common/file-center` 同源，改动需同步。uni-app SDK 自带 `sha256.js`/`transport.js`，不与 web SDK 共用代码

## 常用命令

Maven 模块（在仓库根目录执行；本机需自行安装 `mvn`）：

```bash
mvn -f pom.xml install -DskipTests              # 安装全部 Java 模块到本地仓库
mvn -f file-center-spring-boot-starter/pom.xml test   # 运行 Starter 测试（需先 install 依赖模块）
mvn -f file-center-spring-boot-starter/pom.xml test -Dtest=FileCenterTest#parallelUploadUpgradePreservesSequentialPartsAndEnablesStagedUploads  # 单测方法
```

版本为 `1.0.0-SNAPSHOT`，发布目标为 GitHub Packages（`https://maven.pkg.github.com/AshleyYh/file-center`，仓库 id `github`）。`.github/workflows/deploy.yml` 在推送 `master` 时 `mvn deploy` 快照版，推送 `v*` 标签时用标签号通过 `versions:set` 替换全部模块版本后发布正式版。拆分子模块时 `processAllModules=true` 依赖参与该调用的 `versions` 插件行为，改动模块列表后需确认标签发布会同步更新子模块 parent 版本。

测试默认用 H2（MySQL 模式）加载 `file-center/mysql.sql`。设置 `FILE_CENTER_TEST_PG_PORT`、`PGUSER`、`PGPASSWORD` 后则连本机 PostgreSQL 并用 `postgresql.sql`，每次测试独立 schema。

SDK（Node 原生测试运行器，无需依赖安装）：

```bash
cd file-center-sdk-web && npm test          # node --test test/*.test.mjs
cd file-center-sdk-web && node --test test/upload.test.mjs
cd file-center-sdk-uniapp && npm test
```

## 架构要点

**宿主接入面**：宿主只通过 `FileCenter` 门面（`syncAttachments`、`requireDownload`、`downloadTo`）和 HTTP 接口交互；业务附件用 `fc:<32位ID>` 引用。`syncAttachments` 必须在保存业务表单的同一数据库事务中调用，它完成绑定/解绑/回收判断。`FileAccess` 集中做身份、业务权限和管理员校验，所有控制器及服务都经它取当前用户。

**存储与并发模型**：多节点共享业务库和 Redis，不依赖内存状态。分片上传分两条路径：顺序（`/parts`，FastDFS 逐片追加，可批量）与并行暂存（`/staged-parts/{n}`，每片独立存储对象，可乱序登记）。`supportsSequentialAppend=false` 的存储（S3）收到多片 `/parts` 请求会在 `UploadService.part` 内转到 `stagedPart`，单片走 `begin`（一次 PutObject）。任务一旦写入 staged 分片不能切回串行（返回 409）。合并与发布、下载包构建都由 `Jobs` 后台线程用 SQL 租约（`lease_token`/`lease_until`）和条件更新保证幂等；取消或失去租约的旧 worker 不会发布 `fc_file`。`UploadService.verify*` 逐片核对长度与 SHA-256；`PackageService.AppendZipOutput` 通过 `StorageProvider.openWriter` 按 `package-chunk-size` 分块写 ZIP 到存储，不再生成完整临时 ZIP（默认 writer 退化为 `begin`/`write`，S3 用原生 multipart；并行合并仍在 `java.io.tmpdir` 生成完整临时文件）。

**秒传与去重**：秒传（`instant-upload.scope`，默认 `USER`）仅在初始化阶段复用当前用户有权访问且大小/摘要/扩展名匹配的文件，对外接口不暴露命中标识；跨用户只能走完整上传后的物理去重（`deduplication.scope`，默认 `PROJECT`，SHA-256）。

**下载与票据**：浏览器不接触存储 Key，一律凭 Redis 短期票据（`TicketStore`）访问 `/content/{token}`，支持 `Range`/`If-Range`/`ETag`。`AUTO` 模式按单文件或 ZIP 源文件合计大小（默认 500MB）分流同步/后台任务；任务状态为 `PENDING/RUNNING/COMPLETED/FAILED/CANCELLED/EXPIRED`。后台任务短暂故障 15 秒后重试，达到 `package-max-attempts` 失败；取消与失败状态不会被过期覆盖。

**数据库**：所有表按 `project_id` 隔离，行查询统一经 `FileStore.row/find`。新增列或索引必须同时修改 `mysql.sql`/`postgresql.sql`，并新增可重复执行的 `*-upgrade-*.sql`；PostgreSQL 升级脚本是整条 `DO '...'` 语句，MySQL 用 `information_schema` + 动态 `PREPARE`。发布顺序：先跑升级脚本 → 全部后端节点与后台任务进程 → Web/Android 客户端。

**SDK**：`FileCenter`（web，单例共享页面级并发）或 `createFileCenter`（uni-app）缓存 `/config` 60 秒并按 `parallelUploadParts`/`uploadMode` 选择顺序、批量或并行分片；断点续传以服务器返回的已保存片号与偏移为准。登录用户变化时中止传输。测试通过内存 `transport` 模拟，无浏览器依赖。

## 约定

- 宿主可见配置项集中在 README「配置」表与 `FileCenterSettings`，新增开关需同步 README、`clientConfig()` 和 SDK。
- 用户可见错误与提示为中文；不向普通用户泄露存储 Key、其他用户文件存在性或秒传命中。
- README 是配置、接口和发布顺序的权威文档，修改接口或行为时一并更新。
