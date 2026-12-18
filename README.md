# 文件中心

独立的 Spring Boot Starter，用于文件分片上传、断点续传、同用户秒传、内容去重、带鉴权的下载、视频拖动播放和多文件打包下载。当前实现 FastDFS，存储适配通过 SPI 扩展。

## 模块

| 模块 | 用途 |
| --- | --- |
| `file-center-core` | 身份、业务权限、附件清单和存储适配 SPI |
| `file-center-persistence` | 任务、文件引用、下载包和操作日志的 JDBC 实现 |
| `file-center-storage-fastdfs` | FastDFS 读写、偏移覆盖和短读保护 |
| `file-center-spring-boot-starter` | 自动配置、HTTP 接口、上传校验、下载及后台任务 |
| `file-center-admin` | 可选的管理接口，由宿主权限系统保护 |
| `file-center-sdk-web` | 浏览器端上传、票据、下载和断点控制 |
| `file-center-sdk-uniapp` | uni-app 上传和下载控制，`audit-android/common/file-center` 为同源码副本 |

依赖 Java 8、Spring Boot 2.3.x。Starter 可被其他项目直接依赖；模块没有启动类，但宿主只需要提供数据库、Redis、FastDFS 和两个业务 SPI 即可独立承载文件能力，不依赖稽核业务代码。

## 业务接入

1. 在宿主的业务表保存文件中心返回的 `fc:<32位文件ID>`。文件名称与业务归属由宿主保存，`fc_file` 保存物理对象引用。
2. 实现 `FileIdentityProvider`，从宿主登录态返回稳定的用户 ID，并判断 `fileCenter:admin` 等权限。
3. 实现 `FilePermissionProvider`：
   - `allowed` 判断用户能否对某个业务记录执行上传、绑定、下载、预览、打包或复用。
   - `legacy` 只返回已经属于该业务记录的旧文件引用，不能接受任意存储 Key。
   - `attachments` 返回该业务的当前附件清单，顺序即 ZIP 中的顺序。
   - `isReferenced` 在清理物理文件前检查宿主旧表是否仍有引用。
4. 在保存业务表单的同一数据库事务中先写入业务附件表，再调用 `FileCenter.syncAttachments(scene, businessId, problemId, before, after)`。`before` 与 `after` 是 `fc:` 引用列表。绑定、解绑和回收判断在同一事务中完成。
5. 需要长期保留宿主自己的附件行时，`FileCenter.downloadTo` 可在已授权的业务代码中读取新文件和已登记旧文件；批量写入响应前可用 `FileCenter.requireDownload` 先统一完成业务鉴权。

宿主必须安装建表脚本。项目使用 PostgreSQL 时执行 [postgresql.sql](file-center-persistence/src/main/resources/file-center/postgresql.sql)；MySQL 使用 [mysql.sql](file-center-persistence/src/main/resources/file-center/mysql.sql)。脚本可重复执行，模块不会自动改表。

多实例共享同一业务库和 Redis。分片偏移、验证、发布、下载包和清理均落在共享表中；每个节点只运行有界工作线程，SQL 租约和条件更新避免重复发布或重复完成打包。FastDFS 的物理 Key 不返回给浏览器。

## 稽核项目接入

本仓库已完成以下接入：

- 稽核问题核实页（PC）与稽核问题步骤（Android）上传到新模块，支持多文件并发、暂停/继续、失败重试、取消、断点续传和完成后播放。
- 问题核实页关闭再打开或重新选择相同文件时，以服务器确认的分片偏移为准；页面保存前会阻止仍有上传任务的提交。
- 已保存附件与历史 `group1/M00/...` 文件都通过业务权限取短期访问票据；视频和音频支持拖动和重复读取，票据过期后重新签发。
- 稽核案件包改为后端打包下载。小于阈值且全部为新文件时直接流式输出，需要合并旧文件或超过阈值时异步生成 ZIP。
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
| `file-center.storage.providers.<id>.type` | 适配类型，当前为 `fastdfs` |
| `file-center.storage.providers.<id>.group` | FastDFS 组，例如 `${fsstore.bucket}` |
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
| `file-center.upload.max-retries` | 网络重试次数，默认 `3` |
| `file-center.upload.task-expire` | 未完成任务有效期，默认 `7d` |
| `file-center.instant-upload.enabled` | 同用户秒传开关；关闭后仍可在完整上传校验后做物理去重 |
| `file-center.instant-upload.scope` | `USER`（默认，仅当前用户的授权文件）、`AUTHORIZED` 或 `PROJECT`；为保护文件存在性，保持 `USER` |
| `file-center.deduplication.enabled` | 完整校验后的内容去重开关 |
| `file-center.deduplication.scope` | `PROJECT`（默认）或 `USER`，算法为 SHA-256 |
| `file-center.download.range-enabled` | HTTP `Range`、`206`、`HEAD` 和 `ETag` 支持 |
| `file-center.download.async-zip-enabled` | 大包和含旧文件的包使用异步打包 |
| `file-center.download.async-zip-threshold` | 异步打包的已知大小阈值，默认 `500MB` |
| `file-center.download.package-expire` | 下载包有效期，默认 `24h` |
| `file-center.cleanup.enabled` | 过期任务、未引用文件、回收站和冗余副本清理 |
| `file-center.cleanup.unbound-file-expire` | 未绑定文件保留时间，默认 `24h` |
| `file-center.cleanup.recycle-bin-expire` | 回收站保留时间，默认 `30d` |
| `file-center.cleanup.history-expire` | 已完成任务和日志的保留时间，默认 `90d` |
| `file-center.admin.enabled` | 是否加载可选管理接口 |
| `file-center.admin.operation-log-enabled` | 是否记录上传、预览、下载、打包和清理日志 |
| `file-center.legacy-provider` | 稽核业务历史附件使用的存储适配 ID，默认 `fastdfs-main` |

`auth.enabled=false` 时模块以 `anonymous` 身份运行，不再允许秒传；`permission-enabled=false` 只跳过业务回调，身份检查仍然有效。管理接口始终要求管理员身份，不随这两个开关放开。

**宿主 multipart 限制。** Spring Boot 2.3 默认的单文件 multipart 上限是 `1MB`，会早于 Starter 拒绝拦截默认 `5MB` 分片。宿主需要把单文件上限设为不小于 `file-center.upload.chunk-size`，并为普通表单请求预留总大小，例如：

```properties
spring.servlet.multipart.max-file-size=20MB
spring.servlet.multipart.max-request-size=100MB
```

**秒传与隐私。** 只有同一用户仍有权访问、且大小/摘要/扩展名和存储对象校验一致的文件才会在初始化阶段复用。其他用户上传相同内容时必须实际发送分片，完成校验后才在物理层去重。给普通用户的接口和页面只返回“文件上传成功”，不在任务进度、页面提示或普通用户接口中返回秒传命中标识。管理页可以查看 `instant_hit`，但需要管理员权限。

**新增存储。** 实现 `StorageFactory` 与 `StorageProvider` 即可接入 MinIO 等其他存储。`StorageProvider` 需要提供原子/可恢复的写入、按偏移读取、长度查询、删除和状态查询；适配器自行处理 SDK 的重试、连接失效和短读。托管在 Spring 容器中的 `StorageFactory` 会被自动发现，随后配置新的 provider ID 即可。

## 主要接口

接口统一返回 `{code, data, message}`，成功 `code=0`。文件内容响应不使用该 JSON 包装。

| 方法与路径 | 用途 |
| --- | --- |
| `GET /config` | 登录后获取上传限制、允许扩展名和功能开关 |
| `POST /upload` | 不超过分片阈值的普通表单上传，成功消息为“文件上传成功” |
| `POST /uploads/init` | 初始化分片任务；同用户命中可复用时直接返回 `COMPLETED`，不暴露命中字段 |
| `POST /uploads/{id}/parts/{number}` | 上传从 1 开始编号的分片，表单字段为 `file`，可附 `sha256` |
| `GET /uploads/{id}` | 查询确认偏移、待校验状态或最终业务附件字段 |
| `POST /uploads/{id}/complete` | 全部分片写入后进入 `VERIFYING`，后台逐片校验并生成 `fc_file` |
| `DELETE /uploads/{id}` | 取消任务并等待清理物理副本 |
| `POST /access-ticket` | 按 `scene`、`businessId`、`problemId`、`fileUrl` 和 `purpose` 获取短期内容地址 |
| `GET` 或 `HEAD /content/{token}` | 读取授权内容；支持 `Range`、`If-Range` 和 `ETag`，不暴露存储 Key |
| `GET /{fileId}/preview`、`GET /{fileId}/download` | 直接鉴权读取新文件，支持范围请求 |
| `POST /packages` | 按当前授权附件清单创建下载包 |
| `GET /packages/{id}` | 查询打包进度和结果 |
| `POST /packages/{id}/access-ticket` | 为已完成下载包取短期访问票据 |

管理接口位于 `/admin` 下，所有方法先校验管理员身份；读取文件内容仍检查 `fileCenter:download`。管理页不通过前端拼装 FastDFS Key 下载文件，而是先请求短期票据。

## 播放与打包约束

视频播放使用浏览器原生 `<video>`、`Range` 和短期票据，服务端不转码。MP4 等浏览器支持的编码可以直接拖动播放；AVI、WMV、旧编码 FLV 等能否播放仍取决于终端解码能力，失败时页面提供原文件下载。移动端同样依赖系统播放器能力。

新文件使用透明业务地址 `fc:<文件ID>`，不同文件即使名称相同也会分别保留。历史附件仍按问题、位置和名称去重，避免把旧逻辑已经存在的同名残片重新混入。打包对内嵌文件名做了路径字符清理，且旧文件也必须通过问题归属校验。

## 构建与验证

```powershell
# 安装 Starter 到本机仓库，供其他 Maven 项目引用
mvn -f file-center/pom.xml install

# 稽核后端（按部署环境选择 profile）
mvn -f audit-server/pom.xml -pl audit-manage-web-generic -am package -DskipTests
```

PC 前端通过 `audit-ui/config/alias.config.js` 中 `@file-center/sdk-web` 指向同仓库相邻 SDK；发布到其他项目时使用 `file-center-sdk-web` 或 `file-center-sdk-uniapp` 包即可。Android 客户端保留 `audit-android/common/file-center` 副本，更新 SDK 后需从 `file-center-sdk-uniapp/src` 同步。

本仓库包含 H2/MySQL 模式、真实 PostgreSQL 18 临时集群、FastDFS 客户端与内存连接、Spring MVC、SDK 和多文件并发/恢复/下载/视频范围读取的离线回归。FastDFS 客户端层测试覆盖 4 GiB 偏移、失败重试、尾部校验、短读和连接丢弃。真实 FastDFS 服务、目标数据库 Vastbase 和 Android 真机播放仍需在部署环境联调。
