# Shutter-Down 文档索引

项目概览、构建与贡献约定见 [README](../README.md)。

| 文档 | 内容 |
|---|---|
| [ARCHITECTURE.md](ARCHITECTURE.md) | 生产模块、进程与界面所有权、安全不变量 |
| [DECISIONS.md](DECISIONS.md) | 已确认的架构与工程决策 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更记录 |
| [SMOKE_TESTS.md](SMOKE_TESTS.md) | 主机命令、报告位置与装包自测清单 |
| [RELEASE.md](RELEASE.md) | 发版、续传与交付校验 |

## 设计背景

- [ADR-0001：按拍摄时间定名](architecture/adr-0001-capture-time-upload-names.md) 与 [ADR-0002：上传件保留拍摄时间 EXIF](architecture/adr-0002-upload-exif-capture-time.md)。
- [架构设计草案](architecture/core-architecture.md) 与 [参考代码](reference-code/README.md) 提供设计背景和独立验证样例。
- [术语与文案基准](design/terminology.md)。

## 其他

- [安全策略](../SECURITY.md)：安全边界、漏洞报告与 Issue 脱敏要求。
- [第三方许可](../THIRD_PARTY_NOTICES.md)：依赖来源、固定版本与 APK 内离线许可。
