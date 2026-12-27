# Shutter-Down

Shutter-Down 是一款 Android 照片归档工具：把手机上的照片按拍摄时间命名后，经 SMB 上传到自己的 NAS 共享目录。照片只在本机与你的服务器之间传输，不经过任何第三方服务。

当前公开源码版本为 **v0.15.0**。版本变更见 [CHANGELOG](docs/CHANGELOG.md)，发版流程见 [RELEASE.md](docs/RELEASE.md)。

## 主要功能

- **导入不改原片**。导入应用私有图库时原样保留原件字节。
- **按拍摄时间定名**。计划上传名由 EXIF 拍摄时间分配，缺失时取导入时刻；同秒照片续接序号。
- **上传件只带拍摄时间**。上传产出的 JPEG 仅保留 `DateTimeOriginal`、亚秒与 UTC 偏移三项 EXIF，不含 GPS、机型、拍摄参数、XMP 与缩略图，方向落实到像素。
- **图库与预览**。Material 3 图库、照片查看器、待上传列表，服务器与目标目录设置。
- **凭证保护**。SMB 凭证经 Android Keystore（AES-GCM）加密后保存；通知与操作日志脱敏。
- **后台上传**。前台服务后台传输，显示字节进度；先写临时文件、读回校验 SHA-256 与长度后以不覆盖方式提交，支持中断恢复。同名冲突可对比本地与远端后由用户决定。
- **应用锁**。强生物识别或系统凭证解锁；回到前台立即重锁，分享到系统面板时有 60 秒豁免。
- **离线许可页**。应用内即可查看第三方许可与版权声明。

## 安全与隐私设计

- 上传件只携带拍摄时间三类 EXIF 字段，其余元数据一律剔除（见 [ADR-0002](docs/architecture/adr-0002-upload-exif-capture-time.md)）。
- 上传先写入 `.part` 临时对象，完整读回并校验后改名提交，不覆盖远端已有文件；无法证明归属时保留本机副本等待人工核对。
- 删除相册原片由用户触发并交由系统相册授权。
- 启用应用锁后，受保护界面在解锁前不会显示。

安全边界、已知限制与漏洞报告方式见 [SECURITY.md](SECURITY.md)，实现层面的不变量见 [ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 环境要求

- JDK 21
- Android SDK：compileSdk 37，minSdk / targetSdk 34
- 首次构建需联网下载 Gradle 与依赖。`scripts/verify.sh` 默认离线复用本机缓存，首次请用 `GRADLE_OFFLINE=0` 联网运行。

通过 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 环境变量指向 SDK。`local.properties` 已被 `.gitignore` 忽略，请勿提交。

## 构建与测试

```bash
./gradlew :app:assembleDebug        # Debug APK：app/build/outputs/apk/debug/
./scripts/verify.sh                 # 单元测试、Lint、Python 约束测试与架构边界检查
./scripts/verify.sh --release       # 追加 release APK 构建（签名配置见 RELEASE.md）
```

主机检查不代替真机验证。装包后的自测步骤见 [SMOKE_TESTS.md](docs/SMOKE_TESTS.md)。

## 参与贡献

- 提交信息格式为 `<type>(<scope>): <subject>`，type 限 `feat/fix/to/docs/style/refactor/perf/test/chore/revert/merge/sync`，scope 可选；发版提交为 `X.Y.Z: 摘要`。
- 修复缺陷前先补充能稳定复现失败的测试；测试不得手抄生产类替身，也不得 mock 被测对象。
- 依赖版本集中在 `gradle/libs.versions.toml`；变更依赖后按 [SMOKE_TESTS.md](docs/SMOKE_TESTS.md) 刷新离线许可资产。

## 提交 Issue

提交 Issue 前请先脱敏：**不要**贴出 NAS 地址、主机名、内网 IP、共享名与账号、SMB 日志原文、照片、token 或密码。请把这些内容替换为占位符。

## 许可

项目自有代码采用 [GPL-3.0-only](LICENSE)。第三方依赖保留原始许可与版权声明，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，应用内亦提供离线许可页。

发布产物见仓库的 Releases 页面。首个公开 Release 将基于本仓库的干净历史重新构建，以保证产物与源码对应。

## 文档

| 文档 | 内容 |
|---|---|
| [ARCHITECTURE.md](docs/ARCHITECTURE.md) | 模块边界、上传安全与锁不变量 |
| [DECISIONS.md](docs/DECISIONS.md) | 已确认的架构与工程决策 |
| [CHANGELOG.md](docs/CHANGELOG.md) | 版本变更记录 |
| [SMOKE_TESTS.md](docs/SMOKE_TESTS.md) | 主机校验与真机冒烟清单 |
| [RELEASE.md](docs/RELEASE.md) | 发版流程 |
| [SECURITY.md](SECURITY.md) | 安全边界与漏洞报告 |
| [docs/README.md](docs/README.md) | 全部文档索引 |
