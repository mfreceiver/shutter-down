# 已确认决策

每次架构边界、门禁规则、依赖基线或重要工程取舍变化时追加一行（保留日期、变更内容、原因及放弃项）；版本变更见 [CHANGELOG](CHANGELOG.md)。

| 日期 | 事项 | 结论 |
|---|---|---|
| 2026-12-22 | 上传任务精简 | 目标摘要默认折叠普通批次。异常、操作中断和冻结路径不同的批次保持可见，同名目标显示路径。折叠不改变操作范围、任务状态和历史清理语义。 |
| 2026-12-22 | 背景与包体积 | 采用静态三色渐变、主题罩层和缓存的径向光斑，保留原玻璃采样边界。设计 PNG 仅作参考。同一程序化壁纸的未签名 Release 对照中，移除五条 Bouncy Castle 整包保留规则后 APK 从 8,344,473 降至 5,722,839 字节，R8 同时移除了 java.security.Provider 服务声明。SMBJ 0.14.0 直接调用轻量 API。经隔离验证后移除五条整包保留规则，保留依赖、名称规则和原连接配置。 |
| 2026-10-31、2026-11-04 | [ADR-0001](architecture/adr-0001-capture-time-upload-names.md) 上传命名 | Accepted。以原图 EXIF 拍摄时间生成 `yyyy-MM-dd HHmmss-n.jpg`，从 `-1` 起按本地高水位分配，序号不复用。11 月 4 日起 EXIF 缺失时使用导入时刻，取消补录。用户主动冲突改名可追加 CRC32。 |
| 2026-11-02 | 核实后清理 | SHA-256 与长度核实、回执持久化且 `uploadedAt` 已知后即可清理本机副本，移除 72 小时等待期。成功时间未知的项保留给人工处理。 |
| 2026-11-02 | EXIF 缺省方向 | 像素方向正确的相机输出，Orientation 缺失或为 0 时按 `NORMAL(1)` 解析。ICC、XMP 等段可正常存在。EXIF 详情只展示事实。 |
| 2026-11-03 | 标签（FR-4） | 移除标签、筛选和批量标签功能。 |
| 2026-11-04 | 编辑（FR-3） | 取消旋转、翻转和裁切编辑界面及编辑角标。保留历史处理版数据和渲染兼容性。 |
| 2026-11-04 | 分享返回 | 已解锁前台发起系统分享后，自登记起 60 秒内返回可免重锁。退后台仍使旧手势失效，超时或熄屏取消豁免。 |
| 2026-11-04 | 删源收尾 | 发出系统相册授权请求即完成并释放 lease。应用不跟踪删除结果，启动时静默收尾在途残留。 |
| 2026-12-01 | 验证待办 | 六项 PoC、实机验证与无障碍事项退出待办和阶段门槛。实机动作仍需当次明确授权。 |
| 2026-12-06 | Android SDK | `:storage`、`:platform` 的 `compileSdk` 向 `:app` 对齐到 37，应用 `targetSdk` 保持 34。 |
| 2026-12-06 | Compose 测试依赖 | `ui-test-junit4` 仅启用在主机单测配置，使用离线可用依赖。 |
| 2026-12-06 | 发版入口 | 统一到 [RELEASE.md](RELEASE.md) 和 [scripts/release.sh](../scripts/release.sh)。 |
| 2026-12-06 | 旧删源接口 | 移除无调用方的旧接口。 |
| 2026-12-06 | 覆盖率 | 按需生成 JaCoCo 报告，覆盖率不作为门禁。 |
| 2026-12-06 | 大文件拆分 | 集中承担多项职责的文件在阶段四按同包门面与协作者渐进拆分。 |
| 2026-12-06 | 统一主机门禁与离线工具取舍 | 落地 [scripts/verify.sh](../scripts/verify.sh) 并清零 Lint 警告/Hint（0/0/0）与生产编译警告；离线构建缓存不含 `org.jacoco`，且遵循锁定依赖原则不擅自引入 `detekt`/`ktlint`/`jscpd`，复杂度与重复代码暂由阶段重构与独立审阅把关。 |
| 2026-12-06 | UI/事务并发与宿主状态机加固 | 接入离线 `ui-test-junit4` 实现 `LockGate`、全局错误横幅与设置返回真实 Compose UI 测试；重构 `UploadQueueHost` 原子恢复与令牌会话解绑；在 `UploadQueueStoreRoom` 写事务内重验目标与照片版本防止竞态入队；消除 4 个 ViewModel 注入缝隙，放弃继续维护简化测试替身副本。 |
| 2026-12-06 | 四模块关键大文件拆分完成 | 完成 `ShutterDownApp`、`AppNavHost`、`SettingsEditScreens`、`TasksScreen`、`SingleWriterUploadQueue` 与 `VaultRepository` 同包门面+协作者拆分；保持现有公开签名、事务与并发边界，放弃跨模块重写或破坏现有引用。 |
| 2026-12-07 | 验收防退化规程 | 固化改前声明、两轮熔断、测试防自欺与抽样变异、验收样例防篡改、`verify.sh` 模块依赖方向/密钥隔离检查，以及定期文档-代码对账。 |
| 2026-12-13 | [ADR-0002](architecture/adr-0002-upload-exif-capture-time.md) 上传 EXIF | Accepted。上传/分享 JPEG 仅保留拍摄时间 EXIF（恰好一个 APP1；Exif IFD 白名单 `DateTimeOriginal`/`SubSecTimeOriginal`/`OffsetTimeOriginal`），GPS/机型/拍摄参数/XMP/缩略图禁止；取代“无任何 EXIF”旧不变量。导入原图字节原样不变。 |
| 2026-12-13 | 提交信息规范 | 固定 `<type>(<scope>): <subject>`；type 限 `feat/fix/to/docs/style/refactor/perf/test/chore/revert/merge/sync`，scope 可选（跨范围用 `*`），subject 不超过 50 字、使用中文。细则见 [README](../README.md#参与贡献)。发版提交沿用 [RELEASE.md](RELEASE.md) 的 `X.Y.Z: 摘要` 脚本格式。 |
| 2026-12-14 | 文件列表格子比例 | 图库/待上传网格格子统一为 9:16 竖版等高格子，图片 `ContentScale.Fit` 居中不裁剪；放弃按每张照片宽高比占位（横图格矮、被 `LazyVerticalGrid` 顶对齐到行首，无法竖直居中）。骨架同步该比例。 |
| 2026-12-14 | Coil 升级 | 决定“升级再发版”：coil 3.0.4 → 3.6.3，接受其传递依赖升级（androidx.annotation 1.10.0、AppCompat 与 appcompat-resources 1.7.1、ExifInterface 1.4.2、accompanist-drawablepainter 0.37.3、okio 3.18.1、kotlinx.coroutines 1.10.2），运行时组件数不变，离线许可清单已刷新。选 3.6.3 而非最新 3.7.0：3.6.x 与现有 Compose 1.12.0 / kotlin-stdlib 2.4.10 线一致，3.7.0 需 Kotlin 2.5.0 + Compose 1.13.0。版本目录中 AppCompat `1.7.0` 等共有库对齐声明不改，实际运行时版本以 [THIRD_PARTY_NOTICES](<../THIRD_PARTY_NOTICES.md>) 精确清单为准；`app/lint.xml` 中 Coil 的既有定点豁免由 3.0.4 改为 3.6.3（不关规则）。 |
| 2026-12-14 | Lint 基线定点豁免 | Lint 刷新索引后对已锁定基线报 Kotlin `2.4.21` → 2.5.0（`NewerVersionAvailable`）与 Compose `ui-test-junit4`/`ui-test-manifest` `1.12.1` → 1.13.1（`GradleDependency`）。定点豁免改为：`app/lint.xml` 增加按坐标与版本钉死的 ignore，不关整条规则、依赖不升级；理由见各条注释。 |
| 2026-12-19 | 发版脚本 GitHub Releases | `scripts/release.sh` 使用 GitHub Releases API 与 `uploads.github.com`，目标仓库从 `origin` 远端解析，凭证取 `GITHUB_TOKEN` 或本机 `gh` 登录态；推送前先确认凭证能访问仓库（无权访问与 Release 缺失同为 404）；附件核验优先 `digest`，缺失时经 API 取签名地址且不带凭证下载；`target_commitish` 为分支名时以远端 tag 剥离的提交为准。追加补发：发版记录已存在而 HEAD 已前进时，只要本地 tag 指向记录中的提交，脚本从当前分支沿用保留的 APK，只核对并补齐远端 Release 与附件（不构建、不提交、不推送分支）。 |
| 2026-12-22 | 图库发送目标选择 | 用户选定 Material3 底部面板，方便连续分批整理。取消保留选图，点一个目标仅加入待上传，由用户另行启动上传。独立页面会打断图库操作，直接沿用上次目标容易误发，只有一个目标时也须明确点选。 |
| 2026-12-22 | v0.13.1 依赖对齐 | 对齐 Gradle 9.9.4、AGP 9.5.3、Kotlin 2.5.0、KSP 2.3.15、Compose BOM 2026.12.00、Coil 3.7.0 和 compileSdk 37.2。沿用 JDK 21 和 min/target 34，Room 2.8.5 与 Navigation 2.10.2 保留原有 API 和迁移路径，避免补丁版跨代改造。移除已升级版本的 Lint 豁免。 |
