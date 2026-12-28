# 变更记录

本文件记录公开源码版本的变更。每个版本一个 `## vX.Y.Z` 小节；发版脚本以对应小节作为 Release 说明来源（见 [RELEASE.md](RELEASE.md)）。

## v0.15.1

- 更新 SMB 上传、目录浏览和连接测试使用的 SMBJ 库至 0.15.0，同步更新应用内的开源许可和版本清单。
- 更新 AndroidX Core、Activity 和 Fragment 组件，最低系统要求仍为 Android 14。

## v0.15.0

- 放大后拖动更顺滑：支持惯性滑动，触碰可立即停住，双指缩放和慢拖时画面更稳。
- 在主页、图库和待上传间滑动时，底栏高亮随页面移动，反向拖动也会跟随。

## v0.14.1（公开源码基线）

首个公开源码版本，`versionCode` 65。

### 功能

- 图库导入：原件字节原样保留；计划上传名按 EXIF 拍摄时间分配，缺失时取导入时刻，同秒照片续接序号。
- 上传产出仅保留拍摄时间 EXIF（`DateTimeOriginal` / `SubSecTimeOriginal` / `OffsetTimeOriginal`），剔除 GPS、机型、拍摄参数、XMP 与缩略图，方向落实到像素。
- SMB 后台上传：字节进度、读回 SHA-256 与长度校验、无覆盖提交、中断恢复；同名冲突可对比本地与远端后由用户决定替换或改名（追加 CRC32）。
- 应用锁：强生物识别或系统凭证解锁，回到前台立即重锁，系统分享面板 60 秒豁免。
- SMB 凭证经 Android Keystore（AES-GCM）加密保存；通知与操作日志脱敏。
- 应用内离线许可页；删源操作交由系统相册授权。

### 依赖基线

- Gradle 9.9.4、AGP 9.5.3、Kotlin 2.5.0、KSP 2.3.15、Compose BOM 2026.12.00、Room 2.8.5、Coil 3.7.0、SMBJ 0.14.0。
- minSdk / targetSdk 34，compileSdk 37；release APK 仅含 arm64-v8a。
