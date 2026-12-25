# 当前架构

本文记录当前生产代码的边界与不变量。持久化以代码中的 Room schema v13 和现有迁移为准。设计取舍见 [决策记录](DECISIONS.md)。

## 模块依赖

- `:app → {:core, :storage, :platform}`。组装应用、Compose 界面和各平台适配器。
- `:storage → :core`。通过 Room 管理私有图库、上传队列、回执和恢复记录。
- `:platform → :core`。提供 Android 图像、MediaStore、生物认证及 SMB 适配。
- `:core` 为纯 Kotlin/JVM，定义领域规则、上传调度与端口契约。`:storage` 与 `:platform` 互不引用，依赖图无环。

## 进程与界面所有权

| 所有者 | 职责 |
|---|---|
| `SharedVaultRepository` | 进程唯一 `VaultRepository`，统一持有 Room v13 与图库、上传数据访问。 |
| `UploadQueueHost` | 进程唯一 `SingleWriterUploadQueue`，统一调度并持有单写者 `pump`。冲突手势向当前会话核验。 |
| `UploadRunHost` | 持有进程级后台运行态、停止请求和运行反馈，跨 Activity 重建继续。 |
| `SmbConnectionManager.process`、`OpDebugLog` | 分别持有进程级 SMB 认证连接池与操作日志。 |
| `MainActivity`、`SessionViewModel`、各功能 ViewModel | 管理 Activity 生命周期、会话锁、界面状态和用户操作。 |
| `UploadService` | `dataSync` 前台通知适配器，观察运行态并显示脱敏通知。 |

## 图库与上传

- 导入原样保留原件字节。计划上传名在本地按 EXIF 拍摄时间分配，缺失时用导入时刻。同秒序号始终保留后缀并续接高水位。用户主动选择冲突改名时才追加 CRC32。
- 每批恰好一个 Target。上传产出为 JPEG q80、仅拍摄时间 EXIF（`DateTimeOriginal`/亚秒/offset；GPS、机型、拍摄参数、XMP、缩略图禁止）、方向落实到像素、sRGB 8-bit SDR、透明区域合成白底。图像在渲染预算内保持可视尺寸，超预算按现行规则降采样。

上传安全有三道防线。

1. **本地单写者。** 一个 `pump` 互斥协调运行、恢复及冲突决议。同批不同上传项可并发，每项只由一个 worker 推进。Room 以事务、lease、CAS 和 epoch fencing 校验写入归属，journal 持久化进度。
2. **远端安全提交。** `RealSmbRemoteTarget` 经进程连接池调用 SMB。独占创建 `.part` 时取得同一对象的 `fileId`，按完整 SHA-256 与长度读回校验，常规提交使用无覆盖 rename。显式替换受用户确认和远端身份、内容再校验约束。目标与凭证版本也参与校验。
3. **回执与恢复。** 先持久化 rename 意图，提交后再次验证最终对象的 `fileId` 和完整 SHA-256、长度，再持久化回执并归档。启动按已记录的阶段恢复。哈希相同不足以证明归属，无法证明时留待人工核对。完整核实且 `uploadedAt` 已知后即可清理本机副本。`CommittedTimeUnknown` 保留本机副本供人工处理。

## 删源与应用锁

- 删源经用户触发并交由系统相册授权。`SOURCE_DELETE_UI` lease 保护准备到请求发出的窗口，发出即收尾并释放 lease。应用到此结束流程，无删除结果跟踪或跟进出口。启动时静默收尾残留请求，结果记为未知，只释放匹配的 lease。
- 启用应用锁时，冷启动和从后台回前台均在受保护界面首帧前锁定，宽限为零。认证优先使用强生物识别，系统凭证兜底。`LockGate` 在锁定或配置未知时只组合锁定或加载界面，受保护树仅在解锁态组合。
- 唯一重锁豁免是应用在前台已解锁时登记的系统分享面板。按单调时钟，自登记起 60 秒内返回可免重锁，退后台仍递增锁 epoch 并使旧手势失效。超时在返回首帧前锁定，收到熄屏事件即取消豁免。其他系统面板只推迟认证弹窗。
- 锁与后台上传独立。冲突决议需要当前已解锁前台会话的有效手势，绑定会话 nonce 与锁 epoch。
