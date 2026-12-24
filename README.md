# 文件中心

独立的 Spring Boot Starter，用于文件并发分片上传、断点续传、同用户秒传、内容去重、带鉴权的下载、视频拖动播放和多文件打包下载。内置 FastDFS 和 S3 协议（MinIO、RustFS 等）适配器，存储适配通过 SPI 扩展。

## 模块

| 模块 | 用途 |
| --- | --- |
| `file-center-core` | 身份、业务权限、附件清单和存储适配 SPI |
| `file-center-persistence` | 任务、文件引用、下载包和操作日志的 JDBC 实现 |
| `file-center-storage-fastdfs` | FastDFS 读写、偏移覆盖和短读保护 |
| `file-center-storage-s3` | S3 协议存储（MinIO、RustFS 等），并行暂存与原生 multipart 打包写入 |
| `file-center-spring-boot-starter` | 自动配置、HTTP 接口、上传校验、下载及后台任务 |
| `file-center-admin` | 可选的管理接口，由宿主权限系统保护 |
| `file-center-sdk-web` | 浏览器端上传、票据、下载和断点控制 |
| `file-center-sdk-uniapp` | uni-app 上传和下载控制，`audit-android/common/file-center` 为同源码副本 |

依赖 Java 8、Spring Boot 2.3.x。Starter 可被其他项目直接依赖；模块没有启动类，但宿主只需要提供数据库、Redis、FastDFS 或其他存储和两个业务 SPI 即可独立承载文件能力，不依赖稽核业务代码。

## 业务接入

1. 在宿主的业务表保存文件中心返回的 `fc:<32位文件ID>`。文件名称与业务归属由宿主保存，`fc_file` 保存物理对象引用。
2. 实现 `FileIdentityProvider`，从宿主登录态返回稳定的用户 ID，并判断 `fileCenter:admin` 等权限。
3. 实现 `FilePermissionProvider`：
   - `allowed` 判断用户能否对某个业务记录执行上传、绑定、下载、预览、打包或复用。
   - `legacy` 只返回已经属于该业务记录的旧文件引用，不能接受任意存储 Key。
   - `attachments` 返回该业务的当前附件清单，顺序即 ZIP 中的顺序。
   - `packageName(scene, businessId)` 可返回宿主业务名称，默认“附件包.zip”。系统会清理路径字符，补上 `.zip` 后缀，将总长度限制在 250 个字符内，并在创建任务时保存名称。
   - `isReferenced` 在清理物理文件前检查宿主旧表是否仍有引用。
4. 在保存业务表单的同一数据库事务中先写入业务附件表，再调用 `FileCenter.syncAttachments(scene, businessId, problemId, before, after)`。`before` 与 `after` 是 `fc:` 引用列表。绑定、解绑和回收判断在同一事务中完成。
5. 需要长期保留宿主自己的附件行时，`FileCenter.downloadTo` 可在已授权的业务代码中读取新文件和已登记旧文件；批量写入响应前可用 `FileCenter.requireDownload` 先统一完成业务鉴权。

部署前在宿主业务库执行相应脚本。已有文件中心表的环境需要先执行升级脚本再发布新版 Starter，初始化脚本中的 `CREATE TABLE IF NOT EXISTS` 会跳过已有表。

| 数据库 | 新库初始化 | 已有文件中心升级 |
| --- | --- | --- |
| PostgreSQL | [postgresql.sql](file-center-persistence/src/main/resources/file-center/postgresql.sql) | [postgresql-upgrade-packages.sql](file-center-persistence/src/main/resources/file-center/postgresql-upgrade-packages.sql)、[postgresql-upgrade-parallel-uploads.sql](file-center-persistence/src/main/resources/file-center/postgresql-upgrade-parallel-uploads.sql) |
| MySQL | [mysql.sql](file-center-persistence/src/main/resources/file-center/mysql.sql) | [mysql-upgrade-packages.sql](file-center-persistence/src/main/resources/file-center/mysql-upgrade-packages.sql)、[mysql-upgrade-parallel-uploads.sql](file-center-persistence/src/main/resources/file-center/mysql-upgrade-parallel-uploads.sql) |

已有库请按以下顺序升级，两个脚本都可以重复执行。

1. 将当前 schema 切换到已有的文件中心表所在位置。先执行 `upgrade-packages`，即使执行过旧版也要重跑，以补齐 `fc_download_item.problem_id`，供单文件重试和逐项鉴权使用。历史任务仅回填缺失的打包模式。
2. 执行 `upgrade-parallel-uploads`，为 `fc_upload_part` 补齐 `storage_key` 及相关索引。旧串行分片的该字段为空，可以继续续传。
3. 升级全部后端节点及后台任务进程，再更新全部 Web 节点和 Android 客户端。旧后端无法识别并行分片接口，旧任务进程会把单文件任务当成 ZIP 处理。

PostgreSQL/Vastbase 的每份升级脚本都是一条完整的 `DO '...'` 语句，请全选整份执行。脚本按表的 `regclass` 查询 `pg_catalog.pg_attribute` 以确认列是否存在，用 `CREATE INDEX IF NOT EXISTS` 补齐索引。MySQL 脚本使用 `information_schema` 和动态 `PREPARE`。

多实例共享同一业务库和 Redis。分片偏移、验证、发布、下载包和清理均落在共享表中；每个节点只运行有界工作线程，SQL 租约和条件更新避免重复发布或重复完成打包。FastDFS 的物理 Key 不返回给浏览器。

## 稽核项目接入

本仓库已完成以下接入：

- 稽核问题核实页（PC）与稽核问题步骤（Android）上传到新模块，支持多文件并发、暂停/继续、失败重试、取消、断点续传和完成后播放。
- 问题核实页关闭再打开或重新选择相同文件时，以服务器确认的分片偏移为准；页面保存前会阻止仍有上传任务的提交。
- 已保存附件与历史 `group1/M00/...` 文件都通过业务权限取短期访问票据；视频和音频支持拖动和重复读取，票据过期后重新签发。
- 稽核单附件按文件大小分流，案件附件包按源文件总大小分流，包名为“稽核名称附件.zip”。PC 端在“我的下载任务” (`#/user/file-packages`) 查看进度、取消、重试或下载。Android 每 2 秒查询单文件任务，就绪后自动下载，等待超过 30 分钟时提示到 PC 端查看。
- 管理页面在 `#/file-center/index`，提供文件、任务、回收站、操作日志、存储状态和当前配置查看。
- 其他业务原先的上传、下载和文件字段继续按原接口运行。旧附件在新页面可预览或下载，但不会自动迁移到 `fc_file`。

配置位于：

- `audit-server/audit_adm.properties` 与部署使用的 `audit_adm.properties`：启用 Starter、FastDFS、鉴权、秒传、范围下载和清理。
- `audit-server/audit-manage-web-generic/src/main/resources/application.properties`：指定 `dynamicDataSource` 和项目 ID，保证本地启动与部署一致。
- `audit-server/sql/file-center-menu.sql`：安装管理菜单和 `fileCenter:admin`、`fileCenter:download` 权限。脚本需在目标数据库手工执行，然后在角色管理中授权。

`AuditFilePolicy` 负责把稽核负责人、当前处理人、创建人、转办人、检查组成员、流程候选人和管理员映射为模块权限。管理员权限只开放给拥有 `admin` 角色或 `fileCenter:admin` 权限的账号；读取文件内容还要求 `fileCenter:download`。

## 配置

以下是模块支持的主要配置，实际值见上述 properties。

| 配置 | 说明 |
| --- | --- |
| `file-center.enabled` | Starter 总开关，默认 `true` |
| `file-center.project-id` | 多项目共用库时的隔离标识 |
| `file-center.data-source-bean` | 与 `file-center-spring-boot-starter` 共用事务的数据源 Bean；当前稽核项目为 `dynamicDataSource` |
| `file-center.api-prefix` | 接口前缀，默认 `/web/file-center` |
| `file-center.storage.default` | 默认存储适配 ID |
| `file-center.storage.providers.<id>.type` | 适配类型：`fastdfs` 或 `s3` |
| `file-center.storage.providers.<id>.group` | FastDFS 组，例如 `${fsstore.bucket}` |
| `file-center.storage.providers.<id>.endpoint` | S3 服务地址，例如 `http://127.0.0.1:9000` |
| `file-center.storage.providers.<id>.bucket` | S3 桶，需提前创建 |
| `file-center.storage.providers.<id>.access-key` / `secret-key` | S3 访问凭据 |
| `file-center.storage.providers.<id>.region` | S3 区域，默认 `us-east-1` |
| `file-center.storage.providers.<id>.path-style` | S3 是否使用 path-style 访问，默认 `true`，MinIO/RustFS 保持开启 |
| `file-center.storage.providers.<id>.prefix` | S3 对象 Key 前缀，可选 |
| `file-center.storage.providers.<id>.part-size` | S3 后台打包 multipart 分片大小，默认 `16MB`，范围 `5MB..2GB` |
| `file-center.auth.enabled` | 是否要求宿主身份，默认 `true` |
| `file-center.auth.permission-enabled` | 是否执行业务权限回调，默认 `true` |
| `file-center.auth.signed-url-enabled` | 是否签发短期内容访问票据，默认 `true`；播放器使用该能力 |
| `file-center.auth.signed-url-expire` | 票据有效期，默认 `10m`，载体为 Redis 中的哈希键 |
| `file-center.upload.chunk-enabled` | 分片上传开关 |
| `file-center.upload.resume-enabled` | 断点续传开关，SDK 同时使用该值决定本地检查点 |
| `file-center.upload.chunk-threshold` | 使用分片的最小文件大小，默认 `5MB` |
| `file-center.upload.chunk-size` | 分片大小，默认 `5MB` |
| `file-center.upload.max-file-size` | 单文件上限，默认 `10GB` |
| `file-center.upload.max-concurrent-files` | 单页面并发文件数，默认 `3` |
| `file-center.upload.parts-per-request` | 兼容批量接口在单个请求中携带的分片数，默认 `1`，范围 `1..50`；FastDFS 始终一片一请求 |
| `file-center.upload.max-concurrent-parts` | 同一文件同时传输的独立分片请求数，默认 `3`，范围 `1..50`；设为 `1` 时新任务使用兼容串行流程，已进入 staged 模式的任务继续逐片走 staged 接口 |
| `file-center.upload.max-retries` | 网络重试次数，默认 `3` |
| `file-center.upload.task-expire` | 未完成任务有效期，默认 `7d` |
| `file-center.instant-upload.enabled` | 同用户秒传开关；关闭后仍可在完整上传校验后做物理去重 |
| `file-center.instant-upload.scope` | `USER`（默认，仅当前用户的授权文件）、`AUTHORIZED` 或 `PROJECT`；为保护文件存在性，保持 `USER` |
| `file-center.deduplication.enabled` | 完整校验后的内容去重开关 |
| `file-center.deduplication.scope` | `PROJECT`（默认）或 `USER`，算法为 SHA-256 |
| `file-center.download.range-enabled` | HTTP `Range`、`206`、`HEAD` 和 `ETag` 支持 |
| `file-center.download.async-zip-enabled` | 启用单文件后台准备和异步打包，默认 `true`。关闭后自动模式直接下载，显式异步打包返回 HTTP 400 |
| `file-center.download.async-zip-threshold` | 单文件大小或 ZIP 源文件合计大小达到该值时转入后台，默认 `500MB`（524288000 字节） |
| `file-center.download.package-max-attempts` | 后台下载任务最大执行次数，含首次执行，默认 `3`，最小为 `1` |
| `file-center.download.package-chunk-size` | 异步附件包写入存储的分块大小，默认 `16MB`；内存只保留一个块缓冲，不再生成完整临时 ZIP |
| `file-center.download.package-expire` | 下载任务有效期，默认 `24h` |
| `file-center.cleanup.enabled` | 过期任务、未引用文件、回收站和冗余副本清理 |
| `file-center.cleanup.unbound-file-expire` | 未绑定文件保留时间，默认 `24h` |
| `file-center.cleanup.recycle-bin-expire` | 回收站保留时间，默认 `30d` |
| `file-center.cleanup.history-expire` | 已完成任务和日志的保留时间，默认 `90d` |
| `file-center.admin.enabled` | 是否加载可选管理接口 |
| `file-center.admin.operation-log-enabled` | 是否记录上传、预览、下载、打包和清理日志 |
| `file-center.legacy-provider` | 稽核业务历史附件使用的存储适配 ID，默认 `fastdfs-main` |

`auth.enabled=false` 时模块以 `anonymous` 身份运行，不再允许秒传，打包任务也归入这个共享身份，所有调用方会看到同一份 `anonymous` 任务列表；`permission-enabled=false` 只跳过业务回调，身份检查仍然有效。管理接口始终要求管理员身份，不随这两个开关放开。

**宿主 multipart 限制。** Spring Boot 2.3 默认的单文件 multipart 上限是 `1MB`，会早于 Starter 拒绝拦截默认 `5MB` 分片。宿主需要把单文件上限设为不小于 `file-center.upload.chunk-size`，并让 `max-request-size` 至少容纳一个分片及表单开销；启用多片批量接口的存储再按 `parts-per-request` 放宽，例如：

```properties
spring.servlet.multipart.max-file-size=20MB
spring.servlet.multipart.max-request-size=100MB
```

**秒传与隐私。** 只有同一用户仍有权访问、且大小/摘要/扩展名和存储对象校验一致的文件才会在初始化阶段复用。其他用户上传相同内容时必须实际发送分片，完成校验后才在物理层去重。给普通用户的接口和页面只返回“文件上传成功”，不在任务进度、页面提示或普通用户接口中返回秒传命中标识。管理页可以查看 `instant_hit`，但需要管理员权限。

**S3 协议存储（MinIO / RustFS）。** 引入 `file-center-storage-s3` 依赖并配置 `type=s3` 即可使用：

```properties
file-center.storage.default=minio-main
file-center.storage.providers.minio-main.type=s3
file-center.storage.providers.minio-main.endpoint=http://127.0.0.1:9000
file-center.storage.providers.minio-main.bucket=file-center
file-center.storage.providers.minio-main.region=us-east-1
file-center.storage.providers.minio-main.access-key=minioadmin
file-center.storage.providers.minio-main.secret-key=minioadmin
# 可选
# file-center.storage.providers.minio-main.prefix=uploads
# file-center.storage.providers.minio-main.path-style=true
# file-center.storage.providers.minio-main.part-size=16MB
```

S3 不支持往同一个对象追加写入，适配器声明 `supportsParallelUpload=true`、`supportsBatchedAppend=false`、`supportsSequentialAppend=false`：新 SDK 使用 `/staged-parts/{number}` 并行暂存；旧客户端或 `max-concurrent-parts=1` 调用多片顺序接口时，服务端自动改为暂存分片，单片小文件直接用一次 PutObject 写入。后台异步 ZIP 通过原生 multipart 上传分块写入，按 `part-size` 缓冲，失败、取消或租约失效时调用 AbortMultipartUpload 并删除未发布对象；进程异常退出遗留的未完成分片建议在桶上配置 `AbortIncompleteMultipartUpload` 生命周期规则回收。桶需要预先创建并允许应用访问。

**新增存储。** 实现 `StorageFactory` 与 `StorageProvider` 即可接入其他存储。`StorageProvider` 需要提供原子/可恢复的写入、按偏移读取、长度查询、删除和状态查询；适配器自行处理 SDK 的重试、连接失效和短读。支持并行暂存或单请求多片的适配器分别保持 `supportsParallelUpload=true`、`supportsBatchedAppend=true`；FastDFS 将两者声明为 `false`，新任务逐片顺序写入。无法追加写入的对象存储可覆盖 `supportsSequentialAppend=false`，并用 `openWriter` 提供原生 multipart 写入器供后台打包使用；默认 `openWriter` 会退化为 `begin` + `write`。托管在 Spring 容器中的 `StorageFactory` 会被自动发现，随后配置新的 provider ID 即可。

**FastDFS 连接复用。** 适配器默认把 `fdfs.pool.test-on-borrow` 设为 `true`，在借出连接时先检查连接是否仍被存储节点接受，避免上传过程中连续借到已失效的空闲连接。需要覆盖该默认值时显式设置 `fdfs.pool.test-on-borrow=false`；生产建议保持开启。

## 主要接口

接口统一返回 `{code, data, message}`，成功 `code=0`。文件内容响应不使用该 JSON 包装。

| 方法与路径 | 用途 |
| --- | --- |
| `GET /config` | 登录后获取上传限制、允许扩展名和功能开关 |
| `POST /upload` | 不超过分片阈值的普通表单上传，成功消息为“文件上传成功” |
| `POST /uploads/init` | 初始化分片任务；同用户命中可复用时直接返回 `COMPLETED`，不暴露命中字段 |
| `POST /uploads/{id}/parts/{number}` | 上传从 1 开始编号的分片，表单字段为 `file`，可附 `sha256` |
| `POST /uploads/{id}/staged-parts/{number}` | 并行上传一个独立分片，表单字段为 `file`，可附 `sha256`；分片可乱序到达，响应包含 `uploadedParts`、`uploadedBytes` 和 `uploadMode` |
| `POST /uploads/{id}/parts` | 兼容串行模式下批量提交连续分片，表单字段为 `startNumber` 和多个 `files`；每片独立事务，响应为最后一片完成后的任务状态 |
| `GET /uploads/{id}` | 查询连续确认偏移、已保存片号、已保存字节数、待校验状态或最终业务附件字段 |
| `POST /uploads/{id}/complete` | 所有分片到齐后进入 `VERIFYING`，后台逐片校验、按号合并并生成 `fc_file` |
| `DELETE /uploads/{id}` | 取消任务并等待清理物理副本 |
| `POST /access-ticket` | 传入 `scene`、`businessId`、`problemId`、`fileUrl` 和 `purpose`。单附件用 `purpose=download` 和 `mode=AUTO` 获取短期地址或后台任务。预览及旧版取票请求直接返回短期地址 |
| `GET` 或 `HEAD /content/{token}` | 读取授权内容；支持 `Range`、`If-Range` 和 `ETag`，不暴露存储 Key |
| `GET /{fileId}/preview`、`GET /{fileId}/download` | 直接鉴权读取新文件，支持范围请求 |
| `POST /packages` | 传入 `scene`、`businessId` 和可选的 `mode`，默认 `AUTO`，传 `ASYNC` 可直接加入后台队列 |
| `GET /packages` | 查看本项目当前账号有权限的单文件和打包任务，支持 `page`（默认 1）、`size`（默认 20，最多 100）和 `status`，返回 `{total,page,size,items}` |
| `GET /packages/{id}` | 查询下载任务进度和结果 |
| `DELETE /packages/{id}` | 取消正在等待或运行的任务 |
| `POST /packages/{id}/retry` | 按原问题和原附件引用重试单文件下载。重新打包用 `POST /packages` 获取业务最新清单 |
| `POST /packages/{id}/access-ticket` | 为已完成任务取短期下载票据 |
| `GET /packages/{id}/download` | 当前用户直接鉴权下载有效的原文件或 ZIP |

管理接口位于 `/admin` 下，所有方法先校验管理员身份；读取文件内容仍检查 `fileCenter:download`。管理页不通过前端拼装 FastDFS Key 下载文件，而是先请求短期票据。

**上传并发。** Web 和 uni-app/Android SDK 对只有一片的新文件使用 `/parts/1`，服务端直接校验已写入的文件。支持并行分片的存储会在服务端返回 `parallelUploadParts` 大于 `1` 时使用 `/staged-parts/{number}`，每片独立发起 HTTP 请求。FastDFS 新任务返回 `uploadMode=SEQUENTIAL`，每个文件一次只发起一个 HTTP 请求并只追加一个分片；单页仍可同时上传多个文件。其他存储默认每个文件最多同时传 `3` 片，实际并发数还受浏览器和网关限制。

每片写入独立存储对象，服务端允许乱序登记片号。`confirmedOffset` 表示从第 1 片开始连续到齐的字节数，`uploadedParts` 和 `uploadedBytes` 表示所有已保存的片号与字节数。断点续传会跳过已保存的片号。

全部片号连续到齐后，客户端调用完成接口。后台任务逐片核对长度和 SHA-256，按片号合并到节点临时文件并计算整文件 SHA-256，再写入最终对象；发布事务同时校验任务状态和 SQL 租约，取消或失去租约的旧任务不会产生 `fc_file`。合并完成后会回收独立分片对象，去重产生的多余最终副本也会在终态清理。任务一旦写入 staged 分片，后续不能再切回串行接口，反向切换也会返回 HTTP `409`，避免混合写入不可恢复的乱序对象。

任务为 `SEQUENTIAL`、存储不支持并行分片或服务未返回 `parallelUploadParts` 时使用顺序流程。Web SDK 对 `SEQUENTIAL` 任务始终一片一请求，即使旧配置仍返回 `batchUploadParts > 1`；支持批量顺序落盘的存储才使用 `/parts` 批量接口，FastDFS 适配器会在服务端拒绝多片请求。uni-app/Android SDK 使用单分片接口。已经存在 staged 分片的任务即使之后把并发数改成 `1`，也会继续以单路请求调用 staged 接口，避免与旧接口混用。升级时应先执行数据库脚本并更新全部后端节点，再发布新前端，避免前端从新节点读到并行配置后，请求被旧节点当作未知接口处理。后端兼容现有串行任务和旧客户端。

并行上传分片合并时，处理节点仍会在 `java.io.tmpdir` 创建完整临时文件，部署时应为同时处理的文件预留磁盘空间。异步附件包不再生成完整临时 ZIP，而是按 `package-chunk-size` 分块顺序写入存储的追加对象；每个执行中的打包任务只占用一个块缓冲，失败、取消或租约失效时会删除尚未发布的对象。FastDFS 在清理前会同时保存独立分片与最终文件。存储适配器应为每次写入生成独立 Key。清理临时分片前会检查其他数据库引用。

## 播放与下载

视频播放使用浏览器原生 `<video>`、`Range` 和短期票据，服务端不转码。MP4 等浏览器支持的编码可以直接拖动播放；AVI、WMV、旧编码 FLV 等能否播放仍取决于终端解码能力，失败时页面提供原文件下载。移动端同样依赖系统播放器能力。

新文件使用透明业务地址 `fc:<文件ID>`，不同文件即使名称相同也会分别保留。历史附件仍按问题、位置和名称去重，避免把旧逻辑已经存在的同名残片重新混入。打包对内嵌文件名做了路径字符清理，且旧文件也必须通过问题归属校验。

开启异步下载后，`AUTO` 模式按大小分流。历史附件缺少大小时，每个请求共用 3 秒的存储查询预算，每个节点最多同时运行 4 个探测请求。达到阈值或暂时无法确认长度时，接口返回 `ASYNC / PENDING` 和 `notice`，剩余的长度校验交给后台完成。

- 单文件小于阈值时直接返回短期地址。大文件创建 `kind=FILE` 任务，后台检查存储原件和长度，就绪后按原文件名和格式下载，支持 `Range`。任务进度表示服务端准备进度，实际传输由浏览器或移动端下载器负责。
- 多文件按所有源文件的合计大小判断。小包返回 `kind=PACKAGE` 和 `STREAM / COMPLETED`，取票下载时流式生成 ZIP。大包或显式指定 `ASYNC` 时，后台生成 ZIP 并存入配置的存储服务。进度按已处理文件数计算。

用 `taskId` 查询进度，个人列表按创建时间和任务 ID 倒序排列。`sourceBytes` 表示源文件总字节数，未知时为 `null`，后台完成后回填。`sizeBytes` 表示已就绪原文件或已存储 ZIP 的字节数，流式包和待处理任务为 0。列表、详情、取消、取票和直接下载均核对任务归属，并按任务类型检查 `DOWNLOAD` 或 `PACKAGE` 权限。取票和直接下载时还会核对原附件或逐项校验打包清单。

后台任务从 `PENDING` 进入 `RUNNING`。遇到短暂存储或网络故障时，等待 15 秒后重试。达到最大执行次数仍未成功或发现附件缺失、长度变化等永久错误时转为 `FAILED`。用户取消后显示 `CANCELLED`。等待中、运行中或已完成任务超过有效期时显示 `EXPIRED`，已失败和已取消的任务保留原状态。后台任务从成功时重新计算有效期，过期后票据失效，清理任务仅回收生成的 ZIP 副本。

## 构建与验证

```powershell
# 安装 Starter 到本机仓库，供本机其他 Maven 项目引用
mvn -f file-center/pom.xml install

# 发布全部模块到 GitHub Packages（需 ~/.m2/settings.xml 配置 github 仓库凭据）
mvn -f file-center/pom.xml deploy

# 稽核后端（按部署环境选择 profile）
mvn -f audit-server/pom.xml -pl audit-manage-web-generic -am package -DskipTests
```

### 发布与引用（GitHub Packages）

当前版本为 `1.0.0-SNAPSHOT`。推送 `master` 分支时 GitHub Actions 自动发布快照版到 `https://maven.pkg.github.com/AshleyYh/file-center`；推送 `v` 开头的标签（如 `v1.0.0`）时，流水线先用标签号替换全部模块版本号再发布正式版。本地手工发布需要 `~/.m2/settings.xml` 配置：

```xml
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>GitHub 用户名</username>
      <password>带 read:packages、write:packages 权限的 PAT</password>
    </server>
  </servers>
</settings>
```

其他项目引用时在宿主 pom 或 `settings.xml` 中声明仓库，并配置同一个 `github` 服务器凭据（PAT 至少带 `read:packages`）：

```xml
<repositories>
  <repository>
    <id>github</id>
    <url>https://maven.pkg.github.com/AshleyYh/file-center</url>
  </repository>
</repositories>

<dependencies>
  <dependency>
    <groupId>com.filecenter</groupId>
    <artifactId>file-center-spring-boot-starter</artifactId>
    <version>1.0.0-SNAPSHOT</version>
  </dependency>
  <!-- 需要 FastDFS 存储时再加 -->
  <dependency>
    <groupId>com.filecenter</groupId>
    <artifactId>file-center-storage-fastdfs</artifactId>
    <version>1.0.0-SNAPSHOT</version>
  </dependency>
  <!-- 需要 S3 协议存储（MinIO/RustFS）时再加 -->
  <dependency>
    <groupId>com.filecenter</groupId>
    <artifactId>file-center-storage-s3</artifactId>
    <version>1.0.0-SNAPSHOT</version>
  </dependency>
  <!-- 需要管理接口时再加 -->
  <dependency>
    <groupId>com.filecenter</groupId>
    <artifactId>file-center-admin</artifactId>
    <version>1.0.0-SNAPSHOT</version>
  </dependency>
</dependencies>
```

PC 前端通过 `audit-ui/config/alias.config.js` 中 `@file-center/sdk-web` 指向同仓库相邻 SDK；发布到其他项目时使用 `file-center-sdk-web` 或 `file-center-sdk-uniapp` 包即可。Android 客户端保留 `audit-android/common/file-center` 副本，更新 SDK 后需从 `file-center-sdk-uniapp/src` 同步。

本仓库包含 H2/MySQL 模式、PostgreSQL 18、FastDFS 客户端与内存连接、Spring MVC、SDK 和并行分片、断点续传、大小文件分流、视频范围读取等回归测试。Vastbase 已在会话临时表上验证重复升级、乱序分片和下载任务。真实 FastDFS 服务、反向代理并发连接限制和 Android 真机播放仍需在部署环境联调。
