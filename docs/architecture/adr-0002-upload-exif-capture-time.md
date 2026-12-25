# ADR-0002 上传 JPEG 保留拍摄时间 EXIF（白名单）

- 状态：**Accepted（已确认，2026-12-13）**。取代早期“上传产出无任何 EXIF”的旧表述；导入原图“原件不改、EXIF 原样保留”不受影响。

## 背景

问题：“本应用在导出/上传时是否抹除了照片的拍摄时间”。决定：**保留拍摄时间，但禁止 GPS、机型、拍摄参数等泄露**。旧实现上传/分享 JPG 不写任何 EXIF，拍摄时间只存在于文件名与本地 DB，导出文件本身丢失拍摄时间。

## 决策

上传与分享共用的 JPEG 渲染输出写入**恰好一个 APP1（Exif）段**，内容为最小白名单：

| 位置 | 允许 | 说明 |
|---|---|---|
| IFD0 | 仅 `ExifIFD`(0x8769) 指针 | 不写 Make/Model/Software/Artist 等 |
| Exif IFD | `DateTimeOriginal`(0x9003)、`SubSecTimeOriginal`(0x9291，可选)、`OffsetTimeOriginal`(0x9011，可选) | ASCII；时间取导入时保存的拍摄时间（DB `photo.captureTime`，即导入原图 EXIF 解析出的相机墙钟文字 + 亚秒 + 相机时区偏移；EXIF 缺失时为导入时刻） |
| GPS IFD | 禁止 | GPS 泄露 |
| IFD1 缩略图 | 禁止 | 缩略图可能携带额外信息 |
| APP2..APP15（ICC/XMP 等） | 禁止 | 既有“上传产物不带其它元数据段”边界不变 |

补充决定：**写入 `OffsetTimeOriginal`**（相机时区偏移），使远端文件可还原拍摄当地时刻。

实现要点：

- `platform/imaging/UploadExif.kt`：`MinimalExifWriter` 手工构造大端 TIFF（`MM`+42，IFD0 单条 EXIF 指针，Exif IFD 按 tag 升序），流式重写输出：SOI 后写入 APP1，丢弃输入的所有 APP0..APP15 与 COM 段（含平台编码器可能写入的 sRGB ICC APP2），熵数据与 EOI 后尾部逐字节复制，原子替换原文件；`ExifAllowlistReader` 防御式解析（字节序/边界/重复 tag/NUL 终止/控制字符/指针越界/内联 padding/外置值区间重叠/尾随未消费字节/**TIFF 块内未引用空洞**均 fail closed，空洞仅允许 writer 为字对齐生成的单个零字节）。亚秒超出 APP1 预算时 writer 截取前 32 位；`OffsetTimeOriginal` 用 `Locale.ROOT` 格式化，不受系统区域设置影响。
- `JpegInspector.requireUploadFormat` 从“EXIF 缺席”改为白名单校验：`app1Count == 1`、`app0Count == 0`、`comCount == 0`、无 APP2+ 段、EXIF 可解析且 `conformsUploadAllowlist()`，任一不满足即拒绝自家输出。
- `AndroidImageRenderer.exportJpeg(input, output, captureTime: CaptureTime)` 在 q80 编码并 fsync 后写入白名单 APP1，再走既有 `requireUploadFormat` 与重解码尺寸校验；缺少 `captureTime` 时 fail closed。`OffsetTimeOriginal` 以 `±HH:mm` 写出（UTC 为 `+00:00`）。
- 上传：`VaultRepository.uploadRenderInput` 一并返回 `CaptureTime`（DB `photo.captureTime` 行），`UploadQueueHost.renderUploadJpeg` 缺失即 `Rejected`；分享：`ShareFiles` 逐张读取 `photo.captureTime`，缺失则计失败并跳过。
- 升级迁移：暂存 JPEG 名称携带 `-exif.jpg` 标记；升级前渲染的暂存字节（无标记）在 `phase == NONE` 时于下次推进前丢弃并重新渲染，避免把旧“无 EXIF”字节继续上传。`UploadCommit.preflight` 对任何无标记暂存字节拒绝提交（唯一例外：`RENAME_ISSUED` 已发出改名请求，保留原字节与指纹以核对可能已完成的远端提交），冲突改名/替换与 `PART_VERIFIED` 缺 part 重传均无法绕过重渲染。迁移中途崩溃（旧文件已删、行未改 `QUEUED`）在恢复分支按允许无暂存的状态收尾；若旧字节已确认过 CRC32 改名，重渲染后回到计划名重新上传，由用户重新确认改名。
- `UploadJpegExporter` 契约注释同步为白名单语义。

## 被放弃的方案

1. **继续移除全部 EXIF**：导出/上传文件丢失拍摄时间，与本决定冲突。
2. **复制原图 EXIF 整段（含 GPS/机型/拍摄参数/XMP/缩略图）**：直接泄露隐私，否决。
3. **依赖 `ExifInterface.saveAttributes` 写回原 EXIF 副本**：会带入无关 tag 且难以保证白名单完整性；改为手工最小 TIFF + 自有校验器，行为可测试、可 fail closed。

## 影响与残余风险

- 上传/分享 JPG 文件名（`yyyy-MM-dd HHmmss-n.jpg`）与 EXIF `DateTimeOriginal` 同时暴露拍摄日期与秒级时间，属已接受披露；GPS、机型、拍摄参数不再出现在上传产物中。
- 升级前已进入 `PART_VERIFIED` / `RENAME_ISSUED` 的在途项会按原暂存字节完成提交（不含拍摄时间 EXIF，但同样无隐私段），仅在升级当次会话内存在；`phase == NONE` 的暂存项会重新渲染。`RENAME_ISSUED` 若尚未确认远端已完成，重试时仍沿用旧字节——这是保留提交核对能力的代价；升级前已发布、能证明归属的终稿仍可能缺少拍摄时间 EXIF，作为历史产物兼容边界记录。
- 白名单校验仅覆盖本应用写出的 APP1 结构；不承诺识别 JPEG 内其它非标准元数据容器（如私有 APP 段已按 `app1Count`/`app0Count`/`comCount`/`foreignApp` 拒绝 APP0、APP2+ 与 COM）。
- 编码器色彩管理依赖既有渲染管线输出 sRGB；writer 会丢弃编码器追加的 ICC APP2，不再依赖该段。
- 设备端 androidTest 仅完成源码同步，未在真机执行；主机 JVM 测试与门禁以 `scripts/verify.sh` 的结果为准。
