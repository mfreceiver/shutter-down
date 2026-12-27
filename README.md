# Shutter-Down

把 Android 照片按拍摄时间整理并上传到自己的 SMB/NAS。手机原件保留，上传副本仅保留拍摄时间元数据。

[下载 Release](https://github.com/mfreceiver/shutter-down/releases) · [版本变化](docs/CHANGELOG.md) · [安全与隐私](SECURITY.md)

需要 Android 14 或更高版本，发布包支持 arm64-v8a。

## 第一次使用

1. 从 Release 页面下载并安装 APK。
2. 在应用中设置 SMB 服务器、共享和目标目录。
3. 导入照片，在待上传列表中确认后上传；完成后可在 NAS 目标目录查看照片。

## 主要功能与安全边界

- 导入时原样保留原件；按 EXIF 拍摄时间命名，缺失时使用导入时刻，同秒照片续接序号。
- 上传的 JPEG 仅保留拍摄时间、亚秒与 UTC 偏移，剔除 GPS 等其他元数据，方向落实到像素。
- 后台上传先写临时文件，读回校验后不覆盖已有文件地提交；同名冲突由用户决定。
- SMB 凭证经 Android Keystore 加密保存；可启用应用锁。删除相册原片需用户触发并经系统授权。

安全边界、已知限制与漏洞报告方式见 [SECURITY.md](SECURITY.md)。提交 Issue 时请勿包含服务器地址、账号、密码、照片或未经脱敏的日志。

## 构建与维护

需要 JDK 21 和 Android SDK（compileSdk 37）。设置 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT`；首次构建需联网下载依赖。

```bash
./gradlew :app:assembleDebug
GRADLE_OFFLINE=0 ./scripts/verify.sh  # 首次运行；之后可省略环境变量离线验证
```

主机检查不代替真机验证，参见 [冒烟测试](docs/SMOKE_TESTS.md)。发布验证和签名流程见 [发版指南](docs/RELEASE.md)，架构及其他文档见 [文档索引](docs/README.md)。

贡献时请遵循 `<type>(<scope>): <subject>` 提交格式；修复缺陷先补充可复现的测试，依赖变更后按冒烟测试指南刷新离线许可资产。

## 许可

项目代码采用 [GPL-3.0-only](LICENSE)。第三方许可与版权声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，应用内也可离线查看。
