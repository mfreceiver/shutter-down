# 主机校验与真机冒烟

## 主机日常校验

在仓库根目录执行。准备 JDK 21、Android SDK API 37，以及 Gradle 和 Robolectric 所需的本机缓存。

日常门禁运行 `./scripts/verify.sh`，离线执行四模块 JVM/Robolectric 单测、三个 Android 模块的 Lint、Python SQLite 约束测试，以及模块依赖方向与敏感文件/测试隔离检查。两个参数可以合用。

```bash
./scripts/verify.sh --release
./scripts/verify.sh --with-android-test-compile
```

`--release` 追加 release APK 构建。`--with-android-test-compile` 追加三个 Android 模块的 instrumentation 测试源码编译。需要 Debug APK 时可单独运行 `./gradlew --offline :app:assembleDebug`。离线构建缓存不含 `org.jacoco`，按需的 `hostCoverageReport` 暂未接线。

| 检查 | 报告或产物（相对仓库根目录） | 证明范围与盲区 |
|---|---|---|
| `:app:assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` | 证明 Debug APK 编译、打包通过。安装、发布签名和运行表现需独立查验。 |
| `:core:test` | `core/build/reports/tests/test/index.html`，XML 在 `core/build/test-results/test/` | 覆盖命名、锁契约、上传状态机和故障恢复。远端交互使用测试替身。 |
| 三个 Android 模块的 `testDebugUnitTest` | 各模块的 `build/reports/tests/testDebugUnitTest/index.html`，XML 在 `build/test-results/testDebugUnitTest/` | 覆盖界面与会话逻辑、主机端 Room 迁移及事务、平台适配器契约。Robolectric、主机 SQLite 与 SMB 替身只覆盖已编写的场景。 |
| 三个 Android 模块的 `lintDebug` | 各模块的 `build/reports/lint-results-debug.html` 与 `.xml` | 执行 Android 静态分析。设备行为仍须装包观察。 |
| Python SQLite 约束测试 | 终端 `unittest` 输出 | 将生产触发器 SQL 装到最小测试库，检查约束和并发。Room 迁移和 Android 文件系统行为由独立检查覆盖。 |

依赖变更时先执行 `./gradlew :app:writeDebugLicenseInventory --rerun-tasks --console=plain`，再运行 `python3 app/tools/refresh_license_assets.py`。运行时依赖清单写到 `app/build/reports/licenses/debug-runtime-inputs.tsv`，离线许可刷新到 `app/src/main/assets/licenses/`。依赖**版本**变更后须先联网解析一次（该任务会触发编译，纯离线会因本机缓存没有新制品而失败）：设置 `GRADLE_OFFLINE=0` 运行一遍 verify 即可，之后再恢复离线门禁。

主机检查不代替实际 NAS 的 SMB 提交语义、设备 MediaStore 授权或系统 BiometricPrompt 的实机验证。发版流程见 [RELEASE.md](RELEASE.md)。

## 5 分钟真机核心冒烟

供用户装包后自测。提前准备已设置系统凭证的手机、几张可丢弃的照片，以及一个可写的 SMB 测试目录。准备两张同秒拍摄的照片和一张没有 EXIF 拍摄时间的样本。为冲突步骤预留一张待上传照片，在测试目录放入与其计划名相同、内容不同的 JPEG。

观察背景时，在浅色和深色主题下分别旋转屏幕，检查图库间隙、查看器留白、文档页和玻璃顶栏。渐变应铺满窗口且没有突变或透明缝隙，文字保持清晰。

1. **冷启动锁。** 开启应用锁后冷启动，确认解锁前看不到图库。验证强生物识别或系统凭证可进入，按 Home 返回立即重锁。
2. **导入定名。** 导入样本，打开照片查看器核对标题中的计划名。该秒首次导入时，同秒样本依次为 `-1`、`-2`，缺拍摄时间的样本用导入时刻。取消删源提示可独立检查上传。
3. **上传与中断恢复。** 在图库选图并点发送，下滑关闭「发送到」面板后确认选图仍在。再次打开，点选一个测试目标，确认面板关闭、张数和目标提示仅出现一次，照片进入待上传。点「去上传」确认尚未开始传输，再手动启动该批上传，在传输中短暂断网，再恢复连接并重新打开应用。对界面仍提示中断或失败的项目手动继续或重试。确认已成功项目无重复终稿，待核对项保留人工处理。若断开前已传完，用较大的样本重试此步。上传成功后用 `exiftool`（或等价工具）检查远端 JPEG：恰好一个 APP1，仅含 `DateTimeOriginal`/`SubSecTimeOriginal`/`OffsetTimeOriginal`，无 GPS、Make/Model、拍摄参数、XMP、缩略图与 APP0/APP2+ 段；`OffsetTimeOriginal` 为 `±HH:mm`（UTC 为 `+00:00`）。
4. **冲突对比与改名。** 上传准备好的同名样本，确认系统等待决定，打开冲突页对比本地与远端，点「改名」。在 SMB 测试目录确认原同名文件仍在，新文件名在计划名末尾追加 CRC32。
5. **删源授权。** 导入另一张可丢弃照片并触发删除相册原片。看到系统授权即验证请求已发出，可先取消授权。回应用后确认无待处理删源项，私有图库中的样本仍可查看。
6. **分享豁免。** 解锁后分享一张照片，立即关闭系统分享面板，确认无需重锁。再分享一次，保持面板打开超过 60 秒后返回，确认图库出现前先锁定。
