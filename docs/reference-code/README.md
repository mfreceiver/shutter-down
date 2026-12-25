# Shutter-Down 难点参考代码（非生产代码）

> 状态：**参考样例**，用于说明核心不变量与难点算法；不是 App 骨架，不能直接投产。
> 验证状态（最终版）：6 个 .kt 已用离线 Kotlin 2.2.10 / JDK 21.0.10（jvm-target 17）编译 exit 0；`ReferenceChecks` 66 项自检全部 PASS（ALL PASS，exit 0）。[schema.sql](<schema.sql>) 经 Python sqlite3（:memory:）验证 DDL、约束/触发器、分配事务、幂等、删除不复用、高水位、回滚与 NULL 约束（0 错误）；文档 45 个本地链接检查通过（0 错误）。未做 Android、Room、SMB/SMBJ、设备、真实照片验证；样例非生产代码。
> 架构上下文见 [core-architecture.md](<../architecture/core-architecture.md>)；命名规则决策状态见 [ADR-0001](<../architecture/adr-0001-capture-time-upload-names.md>)。

## 文件与覆盖范围

所有 Kotlin 文件同一 package `shutterdown.reference`，只依赖 Kotlin 标准库 + JDK（`java.time`、`java.security`、`java.util.zip`、`java.util.concurrent`）。Android / Room / SMBJ 一律以**端口接口**表示且**未实现**；没有任何文件伪装成可运行的平台实现。

| 文件 | 已实现（纯算法） | 仅端口/契约（未实现） |
|---|---|---|
| [CaptureTime.kt](<CaptureTime.kt>) | EXIF `DateTimeOriginal`+`SubSecTimeOriginal`+`OffsetTimeOriginal` 严格解析（`uuuu:MM:dd HH:mm:ss`、`ResolverStyle.STRICT`、`Locale.ROOT`、`DecimalStyle.STANDARD`）；零日期/非闰年 2-29/秒 60/24 时/年 0 拒绝而不规范化；亚秒按小数位语义（"5"=0.5s、"05"=0.05s）；offset 非法→警告+未知，不臆断 UTC/手机时区；缺失/非法 → `NeedsUserTime`（Digitized/MediaStore/导入时间只作带 source 的候选，Epoch 候选须用户选时区）；名字主体 `uuuu-MM-dd HHmmss` | `ImportedMetadataPort`（读私有原图 EXIF；Android 可用 androidx.exifinterface） |
| [UploadNaming.kt](<UploadNaming.kt>) | `UploadNameAllocator`：幂等（photoId 已分配返回原名）、批内按 墙钟→亚秒→导入序 首次分配、迟到导入取 high-water+1 不重排、已确认策略 `ALWAYS_SUFFIX`（另有已否决的 `FIRST_BARE` / `ONLY_WHEN_MULTIPLE`(→`NeedsDecision`) 仅作对比）、namespace 策略一次固定 | `NameLedgerPort`（生产=SQLite 事务）；`InMemoryNameLedger` **仅演示**：JVM 内锁，非持久、非跨进程 |
| [schema.sql](<schema.sql>) | 可直接 `executescript` 的 DDL：UUID 身份（文本主键显式 NOT NULL）、单活动处理版指针、per-photo lease、资产 journal、导入证据约束、命名 namespace（set-once 触发器）、**append-only `name_high_water`**（禁减/禁删触发器）、`photo_upload_name`（unique(bucket,seq)/unique(planned_name)/不可改）、上传项/回执（`time_state` KNOWN⇔`uploaded_at` 非空）、清理 journal | 分配事务与到期查询以**注释**给出（`BEGIN IMMEDIATE` + upsert `RETURNING`） |
| [AssetJournal.kt](<AssetJournal.kt>) | 处理版保存：journal（先记临时名与新资产 id）→fsync 临时文件→原子发布到新 UUID 资产→DB 指针 CAS（revision+lease+旧指针一致）→删除旧文件。旧 id 只取自 Catalog，删除前再经 `safeToDeleteOldProcessed` 复核（非原图、无引用，否则留孤儿不删）；提交抛异常时重读指针判定，只在证明未被引用时丢弃新资产；旧文件删除失败保持 `DB_COMMITTED` 待恢复；启动恢复以 DB 指针为准；源删除门控（证据+私有副本+源重验）与系统结果逐项判定（`RESULT_OK` 不等于 MOVED，不可读≠已删） | `PrivateFilesPort`、`CatalogPort`、`SourcePort`（MediaStore/`setRequireOriginal` 适用性待 PoC） |
| [UploadCommit.kt](<UploadCommit.kt>) | 预检 fail-closed（必需能力 `EXCLUSIVE_CREATE`/`NO_REPLACE_RENAME`/`READ_BACK`/`STABLE_FILE_ID`、revision+lease 冻结、staged 字节完整）；按 attempt 新建独占 `.sd-<item>-<attempt>.part`，持久化**创建它的同一打开句柄**返回的服务器 fileId（不事后按路径认领；创建响应丢失则该文件为未知孤儿，不删、下次换新 attempt）→完整读回 SHA-256+length→持久化 `RENAME_ISSUED`→`renameNoReplace`；同名进入 `CONFLICT_WAITING`；用户决定（`UnlockedUserGesture` 绑定锁 epoch，过期手势被忽略）：CRC 改名（只基于 plannedName stem 追加一次）、受保护替换（需 `GUARDED_REPLACE` 且身份等于用户所见快照，否则保留旧文件）、跳过；结果未知时恢复：最终名 fileId==自己的 part fileId 且内容一致→`COMMITTED_TIME_UNKNOWN`，否则 `RECONCILIATION_REQUIRED`（不归档不计时）；IOException 记在最新持久化行上，phase 不回退、已 COMMITTED 不降级；receipt 落库后才 archive；`CancellationException` 原样抛出 | `RemoteTargetPort`（SMB 适配未实现，映射候选待 PoC）、`UploadStorePort`（前置契约：每 item 单飞执行；`UPLOAD` lease 的 holder_ref=item id + fencing epoch + 到期；所有写入按 epoch 条件更新，失效 worker 写入即停止） |
| [RetentionAndContracts.kt](<RetentionAndContracts.kt>) | 72h 判定（`>=72h` 到期；未知时间/租约/负年龄/时钟可疑保留）；时钟可疑检测（只能发现回拨与同次开机内墙钟/单调时钟分歧）；清理先 `claim`（事务内复核+领 CLEANUP lease）再按固定顺序逐步执行、`DB_ROWS` 最后、失败处停止下次续做；8 种 EXIF 方向表；1° 旋转下最大居中裁切（输入守卫、<1px 拒绝）；UI 锁状态机：每次进后台都加锁并 epoch++（使旧手势失效），本应用发起的系统往返只**推迟认证提示**而不豁免加锁 | 渲染/导出 `UploadJpegExporter` 契约（fail-closed）、`CleanupPort`；`AppLockContract` 是状态机，不是 BiometricPrompt 实现 |
| [ReferenceChecks.kt](<ReferenceChecks.kt>) | `main` 自检（含故障注入）：无时区/非法日期/亚秒；批内排序、幂等、删除后不复用、策略切换拒绝、FIRST_BARE、NeedsDecision、并发分配（**仅进程内演示**）；72h 边界/未知时间/负年龄；清理 claim 失败不执行、失败续做顺序；CRC32 碰撞(`plumless`/`buckeroo`=`4ddb0c25`) vs SHA-256；资产 journal：旧文件删除失败、提交已生效但抛异常、CAS 失败、指针误指原图时不删原图；上传：正常、冲突/无能力替换拒绝/CRC 二次冲突不叠加/跳过、受保护替换（快照不符再问、确认后目标被改拒绝、成功）、rename 确认丢失→重试判 `COMMITTED_TIME_UNKNOWN`、同内容异 fileId→`RECONCILIATION_REQUIRED`、缺能力/revision 变化在写远端前失败、过期手势忽略、取消上抛；方向/裁切守卫；锁 epoch/推迟提示 | 内含 FakeFiles/FakeCatalog/FakeShare/FakeStore/FakeCleanup 测试替身，不模拟 SMB/SQLite/Android 语义 |

## 运行方式（不经 Gradle；作者未执行，见上方验证状态）

```bash
# 需要 Kotlin 编译器（不经 Gradle、不涉及 Android）
kotlinc docs/reference-code/*.kt -include-runtime -d /tmp/shutter-down-ref.jar
java -cp /tmp/shutter-down-ref.jar shutterdown.reference.ReferenceChecksKt   # 期望末行 ALL PASS
python3 -c "import sqlite3; sqlite3.connect(':memory:').executescript(open('docs/reference-code/schema.sql').read())"
```

## 接入 Android/Room/Hilt 的映射（落地时）

- `NameLedgerPort` → Room DAO + `RoomDatabase.withTransaction`；**唯一性靠 DDL 的 unique/trigger，不靠 Kotlin 锁**。Room 注解不生成 `CREATE TRIGGER`，需在 `RoomDatabase.Callback.onCreate` 与迁移中执行 SQL；Room 事务的加锁模式（IMMEDIATE/EXCLUSIVE）落地时核实。**禁止**用 `OnConflictStrategy.REPLACE` / `INSERT OR REPLACE` 写 `naming_namespace`、`name_high_water`、`photo_upload_name`（REPLACE 是先删后插，会绕开"禁删/禁减"语义），必须按 schema.sql 注释中的 UPSERT + 事务示例。示例 DDL 防的是本应用代码的误用，不是对任意 SQL 的防篡改沙箱。
- `CatalogPort`/`UploadStorePort`/`CleanupPort` → 同一 Room DB 的 DAO；注释写 "ONE transaction" 处必须是单个 DB 事务。
- `PrivateFilesPort` → `filesDir` 下同卷目录；`FileOutputStream.fd.sync()`；同卷原子 rename 且目标不存在（目录 fsync 在 Java 层不可直接做，接受该边界并依赖 journal 恢复）。
- `ImportedMetadataPort` → `androidx.exifinterface`，只读私有原图；不读上传 JPEG。
- `SourcePort` → `ContentResolver` + `MediaStore.setRequireOriginal` + `ACCESS_MEDIA_LOCATION`（PoC-2）；删除走 `MediaStore.createDeleteRequest`（PoC-1）。**不存在跨 App 的"hash 匹配才删"原子能力**，见 AssetJournal 注释。
- `RemoteTargetPort` → SMBJ 适配（PoC-4）：独占创建候选 FILE_CREATE disposition、无覆盖重命名候选 `FileRenameInformation` ReplaceIfExists=false、`STABLE_FILE_ID`：SMB2 CREATE 响应里的 FileId 是**每次打开的句柄标识**，通常不能当跨 close/reopen 的稳定对象身份；候选为经该 NAS PoC 验证的 `FileInternalInformation.IndexNumber` + 卷标识（有则加 generation），须验证跨重开与同目录 rename 不变，否则该 NAS 不满足必需能力、上传 fail-closed；`deleteOwnPart` 须在同一打开句柄上核对 fileId 后删除；`GUARDED_REPLACE` 默认**不声明**，PoC 证明某 NAS 有等价服务器端保护前一律 `UNSUPPORTED`。
- `UploadJpegExporter` → 全分辨率解码 + 像素变换 + 色彩转换 + JPEG q80 编码（PoC-3/6）；任何会降采样、只改 profile 标签、写 EXIF 的路径都必须返回 `Unsupported`。
- `AppLockContract` → `BiometricPrompt`（`BIOMETRIC_STRONG` 优先 + 设备凭证兜底）与进程生命周期；适配层须校验回调属于当前 prompt/requestId 才调用 `onAuthResult`；Hilt 只负责注入端口实现。
- `SOURCE_DELETE_UI` lease：不因进程死亡或超时释放；持久化系统删除请求 token/在途状态，恢复 ActivityResult 或逐项 probe 确定后才释放，不明则保留私有副本并阻止清理（见 core-architecture §6）。

## 明确的限制

- 不是完整实现：没有 UI、Worker、Room 实体、SMBJ 调用、图像解码/编码。
- 内存分配器的并发自检**不证明**生产唯一性；跨进程/崩溃安全来自 SQLite 事务 + 约束。
- 时钟可疑检测不能发现跨重启的前跳；72h 不依赖可信时间源。
- 名字唯一性只在**本机本库**成立；重装、多设备、他人写入同目录时由远端冲突流程兜底。
- 后缀策略已确认为 `ALWAYS_SUFFIX`（单张 `-1`，见 ADR-0001 Accepted）；`FIRST_BARE`/`ONLY_WHEN_MULTIPLE` 仅作已否决备选的对比自检，生产只调用 `ALWAYS_SUFFIX`，schema.sql 也只允许存它。
- 上传 JPEG 去除了 EXIF，但**文件名本身暴露拍摄日期时间**（秒级）。
