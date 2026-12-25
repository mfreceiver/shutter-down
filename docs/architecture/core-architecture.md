# Shutter-Down 核心架构（草案）

> **本文档已转为历史架构草案。** 现行架构与不变量以 [docs/ARCHITECTURE.md](<../ARCHITECTURE.md>) 和 [docs/DECISIONS.md](<../DECISIONS.md>) 为准。以下章节保留了早期设计，用现行规则解读时请参照这些变更。
>
> - §2 的 `:core:domain` 和 `:core:data` 在现行模块划分中分别对应 `:core` 和 `:storage`，平台适配集中于 `:platform`。`:app` 未采用 Hilt。
> - §5.2（FR-3）的编辑界面已于 2026-11-04 取消。历史处理版仍保持兼容。
> - §4、§5.1、§5.6、§6 和 §7 的删源四态与逐项 `probe` 已于 2026-11-04 取代。发出系统删源请求即完成本应用流程并释放 lease，启动时静默收尾残留 lease，结果记为未知。
> - §8 的六项 PoC 门槛已于 2026-12-01 取消，现行决定见 [DECISIONS.md](<../DECISIONS.md>)。
>
> 正文中的【已确认】【建议】【待确认】【PoC】沿用原稿标注。真实设备、照片、删源及 NAS 副作用仍须当次明确目标授权。
> 难点参考代码见 [reference-code/](<../reference-code/README.md>)（纯 JVM 样例，编译/自检状态见其 README；未在设备/真实 SMB 上运行）。上传命名决定见 [ADR-0001](<adr-0001-capture-time-upload-names.md>)（Accepted 2026-10-31）。

## 1. 架构原则

1. **DB 是唯一真相**：哪个文件是当前版本、上传到哪一步、何时成功，只看数据库行；文件系统只存字节。
2. **文件先、DB 后，靠 journal 收尾**：不声称文件系统与 DB 跨事务原子；每个多步动作先写 journal 意图行，启动时按 journal 补偿。
3. **字节不可变**：原图只读；处理版每次保存写新 UUID 文件；上传暂存 JPEG 一旦生成即冻结，重试复用。
4. **单写者 per photo**：编辑、上传冻结、删源对话框、清理、恢复、逻辑删除通过 `photo_lease` 互斥（DB 主键保证）。
5. **默认 fail-closed**：能力缺失（无法取得原件、无法全分辨率渲染、服务器无法保护替换、时间未知）时停下并保留数据，不降级、不猜测。
6. **用户决定不代答**：远端冲突、缺失拍摄时间等只接受前台已解锁的用户手势。

## 2. 模块划分【建议】

| 模块 | 内容 | 依赖 |
|---|---|---|
| `:core:domain`（纯 Kotlin/JVM） | 状态机、策略与端口接口：拍摄时间解析、命名分配、上传提交、保留期判定、锁状态机、渲染规格（即参考代码所在层） | 无 Android；JVM 单测 |
| `:core:data` | Room 实体/DAO、迁移（含触发器 SQL）、journal、lease、私有文件存储实现 | domain |
| `:platform:media` | Photo Picker / MediaStore 导入、`setRequireOriginal`、`createDeleteRequest`、EXIF 读取 | domain |
| `:platform:imaging` | 全分辨率解码、方向/旋转/翻转/裁切、色彩转换、PNG 处理版、JPEG q80 拍摄时间白名单 EXIF 编码 | domain |
| `:platform:smb` | SMBJ 适配 `RemoteTargetPort`、连接测试、凭证解密 | domain |
| `:app` | Compose UI、导航、Hilt 装配、WorkManager/前台服务、生物锁 | 全部 |

首版也可先用单 `:app` 模块 + 包分层，但 `domain` 应保持无 Android 依赖以便 JVM 测试。依赖基线见需求 §8。

## 3. 存储布局【建议】

- `filesDir/assets/<assetUuid>`：原图（原样字节、原扩展名/MIME 记在 DB）、处理版（PNG 建议）。
- `filesDir/tmp/`：导入/保存临时文件（与 assets 同卷，便于原子 rename）。
- `noBackupFilesDir/upload/<jobId>/<itemId>.jpg`：冻结的上传 JPEG。
- `cacheDir/thumbs/`：可再生缩略图、远端冲突预览缓存（受锁保护、纳入清理）。
- 备份：数据提取规则排除全部私有数据与 DB；凭证仅存 Keystore AES-GCM 密文引用。

## 4. 数据模型要点

以 [schema.sql](<../reference-code/schema.sql>) 为参考（列集合为示意，Room 落地时可调整，但约束必须保留）：

- `photo`：UUID 身份、`revision`、`library_state`、`original_asset_id`、`processed_asset_id`（逻辑唯一处理版指针）、拍摄时间（墙钟/亚秒原文/offset 可空/来源/置信度）、`retention_from_utc_ms`（= 回执 uploadedAt 的副本；未知则为空）。
- `asset`、`asset_journal`、`photo_lease`、`import_item`（来源证据 + `source_delete_state`，未证明原件不能进入 PENDING_REQUEST/MOVED）。
- 命名（ADR-0001）：`naming_namespace`（策略一次固定为 `ALWAYS_SUFFIX`）、`name_high_water`（append-only）、`photo_upload_name`（photoId 主键、不可改）。
- `upload_job`（冻结 Target 快照）、`upload_item`（revision、plannedName、finalOutputName、staged sha256/length/crc32、state、commit_phase）、`upload_receipt`（`time_state` KNOWN⇔`uploaded_at` 非空）。
- `cleanup_journal`：逐步、可重试。

## 5. 关键流程

### 5.1 导入与安全移动（FR-1）
1. Picker/MediaStore 选择 → 通过 `SourcePort` 尝试读取**原始表示**（`setRequireOriginal` + `ACCESS_MEDIA_LOCATION`，【PoC-2】）。能证明是原件 → 证据 `MEDIASTORE_ORIGINAL_VERIFIED`；否则 `UNVERIFIED`（可导入，不可删源）。
2. 先写 journal（预分配临时名与新资产 UUID）→ 流式写 `tmp` → fsync → SHA-256 + 长度 + 可解码性（journal 记录 digest）→ 同卷原子发布为 `assets/<uuid>` → DB 事务插入 photo/asset/import_item（+ 拍摄时间解析结果；+ 命名分配，见 5.5）。
3. 删源：持有 `SOURCE_DELETE_UI` lease → `SourceDeletionGate.check`（证据、私有副本 hash、源重验 hash）→ `createDeleteRequest` → 结果逐项 `probe`：`RESULT_OK` 且探测到已不存在才 MOVED；仍在 → PENDING_REQUEST；无法判断 → UNAVAILABLE；拒绝 → DENIED。
4. **诚实边界**：重验与系统删除确认之间没有跨 App 原子锁，第三方仍可能修改同一 URI；这不是"hash 匹配才删"。缓解：尽量紧邻确认前重验、提示用户期间勿在相册编辑同项、PoC 评估 generation/修改时间变化检测（【PoC-1/2】）。

### 5.2 编辑与处理版（FR-3）
- `RenderSpec`：EXIF 方向（8 种全覆盖）→ 用户旋转（整数度 0..359）/水平/垂直翻转 → 裁切（16:9/9:16/4:3/3:4/3:2/2:3/原图比例及其倒数），裁切框限制在旋转后有效像素内。
- 保存：`EDIT` lease → journal（临时名、新资产 id、从 DB 读取的旧处理版 id）→ 渲染到 tmp → fsync → 可解码验证 → 发布为**新 UUID** → DB CAS（revision 未变、lease 仍持有、指针仍是旧 id）切换指针、revision+1 → 删旧处理版。崩溃时最多短暂存在两个文件，以 DB 指针为准恢复（[AssetJournal.kt](<../reference-code/AssetJournal.kt>)）。
- 提交结果未知（DB 抛异常）时重读指针：指向新资产即视为已提交；只有证明新资产未被引用才删除它。旧文件删除失败只让 journal 停在 `DB_COMMITTED`，下次启动续做。
- 删除旧处理版前再次确认它是 `PROCESSED` 角色、不是任何照片的原图、无指针/上传/journal 引用；否则留作孤儿而不删（调用方传入的任意字符串都不能成为删原图的能力；DDL 另有 `processed_asset_id <> original_asset_id`）。
- 全分辨率内存不足：返回 `Unsupported`/失败，不静默降采样【PoC-3：tiled/region 渲染】。

### 5.3 上传与远端提交（FR-6/7）
1. 用户选照片 + 1 个 Target【已确认】→ 创建 job（冻结 Target 快照）与 items（冻结 photo revision、plannedName）；对照片加 `UPLOAD` lease（上传期冻结编辑/撤销/删除【建议】）。
2. 转换：`UploadJpegExporter` 生成 JPEG q80 / sRGB 8bit SDR / 白底 / 仅拍摄时间 EXIF（`DateTimeOriginal`+亚秒+offset 白名单，GPS/机型/拍摄参数/XMP/缩略图禁止）/ 不额外缩放 → 计算 SHA-256 + length + CRC32 一次 → 冻结。任何不支持路径 `Unsupported`（fail-closed）。
3. 提交（[UploadCommit.kt](<../reference-code/UploadCommit.kt>)）：预检（适配器具备 `EXCLUSIVE_CREATE`/`NO_REPLACE_RENAME`/`READ_BACK`/`STABLE_FILE_ID`，照片 revision 与 `UPLOAD` lease 未变，staged 文件重算 hash 一致；任一不满足即在触碰远端前失败）→ 同名预检 → 新 attempt 独占创建 `.sd-<itemId>-<attempt>.part`，持久化**创建它的同一打开句柄**上查询到的稳定 fileId（不事后按路径认领；SMB2 句柄 FileId 不等于稳定身份，候选 IndexNumber+卷标识需【PoC-4】）→ 完整读回 SHA-256 + length → 持久化 `RENAME_ISSUED` → 无覆盖 rename → 记录 `uploadedAt = now` → **先**写回执，**后**归档。
4. 冲突：`CONFLICT_WAITING`，不归档、不计时；仅前台已解锁的用户手势可回答：CRC 改名（基于 plannedName stem，只追加一次）/ 替换 / 跳过；二次冲突再问。
5. 替换：只有适配器声明 `GUARDED_REPLACE`（服务器端绑定身份的替换，或经 PoC 证明的等价保护）才执行，且身份须与用户确认时的快照一致；否则 `UNSUPPORTED`，旧远端文件保留。禁止 `FILE_OVERWRITE_IF`、先删后写、stat 后 rename【PoC-4】。
6. 结果未知恢复（崩溃、rename 确认丢失、回执写入失败）：`RENAME_ISSUED` 时 `.part` 已消失，且最终名的 fileId == 本项记录的 part fileId **并且**内容 = 本项 SHA-256+length → `COMMITTED_TIME_UNKNOWN`：回执 `uploadedAt` 为空，归档但**不自动到期**，只能手动清理；不用恢复时的 now 或远端 mtime 冒充。仅内容相同而 fileId 不同（可能是他人写入的相同字节）不能证明归属 → `RECONCILIATION_REQUIRED`：不写回执、不归档、不计时，交用户核对。
7. 取消：`CancellationException` 一律上抛，不映射为成功；只删除 fileId 证明属于自己的 `.part`；创建响应丢失留下的未知 `.part` 不删，下次换新 attempt，列入远端孤儿供用户手动清理。
8. 单写者：每个 item 同时只由一个 worker 推进（单飞）；`UPLOAD` lease 记录 holder_ref=item id、fencing epoch 与到期时间，所有 item 写入按 epoch 条件更新，失效 worker 写入失败即停止，不得覆盖新持有者的状态。IOException 记为可重试失败，记录在最新持久化行上：`commit_phase` 不回退，已 `COMMITTED` 的行不降级。

### 5.4 归档、清理与恢复（FR-9；2026-11-02 移除 72h 保留期）
- 启动（冷启动/进程重建；【建议】含回前台解锁后）且锁验证通过后执行一次：时钟可疑检测 → 对候选逐张 `retentionVerdict`：仅 `ARCHIVED` + 回执已持久化 + uploadedAt 已知 + 无 lease + 年龄非负即具备清理资格（完整核实后即可清理，无 72h 等待；uploadedAt 未知 = CommittedTimeUnknown 永不自动清理）。
- 清理：先 `claim`——一个事务内复核判定条件、领取 `CLEANUP` lease、置 `DELETE_QUEUED`、写 cleanup_journal（领取失败如恢复抢先，则一步也不执行；已领取的可幂等续做）→ 按固定顺序删缩略图/缓存/处理版/原图 → 最后删 DB 行（tags 关联、回执、命名行随之级联）；`name_high_water` 不删。某步失败即停止，下次启动从该步续做。
- 恢复：一个事务内（无 lease 且仍 ARCHIVED）→ ACTIVE、清空 retention；再次上传成功以新回执重新具备清理资格。
- 时钟：只能发现墙钟回拨与同次开机内墙钟/单调时钟分歧；跨重启的前跳不可检测——不宣称可信时间。

### 5.5 上传命名（ADR-0001，【已确认】）
- 名字 `yyyy-MM-dd HHmmss-n.jpg`，始终带序号（单张 `-1`），取私有原图 EXIF `DateTimeOriginal` 墙钟文字；取代原 stem 保持规则。
- 导入 DB 事务内解析拍摄时间并分配；**（2026-11-04 起，取代本句旧语义）** EXIF 拍摄时间缺失/无效（原 `NeedsUserTime`）不再等待用户补录：以导入时刻为拍摄时间（IMPORT_TIME、设备本地时区墙钟、导入即定名），补录链路（confirmCaptureTime/候选表写入）已移除。分配走 `BEGIN IMMEDIATE` + 高水位 upsert + 唯一索引（禁止 `INSERT OR REPLACE`）。上传不计算序号，只复制已固定的 `plannedName`。
- 冲突分支：用户选 CRC 改名时最终名 = 计划名去 `.jpg` + `-CRC32.jpg`，CRC 来自最终上传 JPEG，故只在转换后才知道。
- 唯一性仅本机本库；其余同名由远端冲突流程兜底。文件名暴露拍摄时间、高水位账本删除后保留，须在设置/首次上传前披露。【2026-11-05 起撤销 UI 披露要求，应用内不再展示】

### 5.6 生物锁与后台（FR-10）
- UI 锁状态机：首帧 `MASKED_UNKNOWN` → 读配置 → LOCKED/UNLOCKED；0 宽限：**每次**进入后台（含熄屏、含本应用发起的 Picker/删除确认往返）都加锁并递增锁 epoch；认证取消/失败 = LOCKED（fail-closed）。【2026-11-04 起取代附注（保留上文原文）】唯一例外是系统分享面板往返：`beginExternalFlow(token, exemptsRelock=true)` 登记时用注入的单调时钟（app 侧 `SystemClock.elapsedRealtime`）记时，`SHARE_EXEMPTION_MS = 60_000` 内回前台不重锁；`onForegrounded()`（Activity.onStart，先于首帧与 onResume）发现豁免已超过 60 秒 → 视同补做被跳过的 `onBackgrounded`（作废豁免、epoch 再 +1、置 LOCKED），之后 onResume 结束外部流程不解锁、正常弹验证；熄屏（`onDeviceLocked`）立即取消豁免；其他外部流程不豁免。
- 系统往返防循环：本应用发起的外部流程（一次性令牌）期间只**推迟认证提示**，不豁免加锁；流程返回后提示一次。系统对话框返回的结果先暂存，解锁后再处理；删源结果仍逐项 probe。
- 后台上传与 UI 锁解耦：Worker 用凭证 key（不要求逐次用户验证【建议】）继续已授权任务，通知不含缩略图；冲突留在 `CONFLICT_WAITING` 等前台解锁。
- 认证回调：适配层必须校验回调属于**当前**发出的 prompt/requestId（且锁 epoch 未变）才调用 `onAuthResult(true)`；迟到/重复/旧 prompt 的回调丢弃。参考代码的 `AppLockContract` 只是状态机样例，不是现成 BiometricPrompt 实现【PoC-5】。
- `UnlockedUserGesture(lockEpoch, at)` 只由前台已解锁 UI 产生，是冲突决定与"确认拍摄时间"的必需参数；锁 epoch 变化后旧手势一律作废（锁屏期间不可能自动作答）。

## 6. 启动顺序【建议】

1. 显示遮罩（不渲染任何照片内容）。
2. 打开 DB；执行 asset journal 恢复；之后才释放属于已死 UI 会话的 `EDIT` lease（`UPLOAD` lease 随未结束 job 保留，`CLEANUP` 交由 cleanup_journal 续做）。
   - **`SOURCE_DELETE_UI` 不因"UI 进程已死"或 lease 超时而释放**：系统删除对话框/ActivityResult 可能在进程重建后仍在途，提前释放会让清理或逻辑删除先删掉私有副本、随后系统确认再删源。发起 `createDeleteRequest` 前持久化请求 token 与逐项在途状态（`PENDING_REQUEST`）；只有恢复到该请求的 ActivityResult 并逐项 `probe`，或逐项 probe 已能确定结果（GONE/STILL_PRESENT 且无在途请求）后才释放。结果或是否在途不明时保守保留私有副本，阻止该照片的清理/逻辑删除，交用户在前台处理。跨进程重建时序列为【PoC-1】。
3. 锁验证（启用时）。
4. 时钟可疑检测 → 到期清理（逐项，可失败重试；资格=完整核实上传，无 72h 等待）。
5. 恢复 UI；上传 Worker 自行按 `commit_phase` 续做。

## 7. 主要不变量清单（验收时对照）

| 不变量 | 落点 |
|---|---|
| 原图字节永不改写/改名 | PrivateFilesPort 无覆盖发布；`original_asset_id` UNIQUE |
| 同一时刻只有一个处理版被 DB 指向；原图不会被当作旧处理版删除 | `processed_asset_id` + revision/旧指针 CAS；`processed_asset_id <> original_asset_id`；删除前 `safeToDeleteOldProcessed` |
| 远端最终文件归属只凭 fileId + 内容证明，否则人工核对 | `part_file_id` + `RECONCILIATION_REQUIRED` |
| 未证明原件不删源；RESULT_OK ≠ MOVED | `import_item` CHECK + SourceDeletionGate |
| 上传字节/名字一经冻结重试不变 | `upload_item.staged_*`、`final_output_name` CHECK |
| 远端从不被覆盖，除非用户确认 + 服务器保护替换 | RemoteTargetPort 契约 |
| 回执先于归档；未知成功时间不自动清理 | `upload_receipt` CHECK + retentionVerdict |
| 删除照片不复用名字序号 | `name_high_water` 触发器 |
| 冲突只由前台解锁用户回答 | `UnlockedUserGesture` + 锁 epoch |

## 8. PoC 门槛映射

见需求 §9：PoC-1 删除请求、PoC-2 原始字节/位置脱敏、PoC-3 全分辨率渲染、PoC-4 SMB 独占/无覆盖/读回/受保护替换、PoC-5 生物锁时序、PoC-6 HDR→sRGB。参考代码中所有端口在对应 PoC 通过前视为未验证。
