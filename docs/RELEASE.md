# 发版流程

执行入口为 [`scripts/release.sh`](<../scripts/release.sh>)。脚本只在本机运行：校验版本与 tag、构建并门禁、提交、推送，然后经 GitHub Releases API 创建 Release 并上传 APK。

## 前置条件

- 在发版分支上，工作区干净；`origin` 的读取与推送地址指向同一 GitHub 仓库（`https://github.com/owner/name` 或 `git@github.com:owner/name`）。脚本从 `origin` 解析目标仓库，不写死地址。
- 发版凭证：设置环境变量 `GITHUB_TOKEN`，或已通过 `gh auth login` 登录有该仓库权限的账号。凭证仅传给 `curl`，不写入仓库。
- 签名：release 构建读取仓库根目录未跟踪的 `keystore.properties`（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`），该文件与密钥库均已被 `.gitignore` 忽略。缺少该文件时不配置 release 签名，产物无法安装或发布。

## 构建与验证

使用 JDK 21 和 Android SDK 构建。`scripts/verify.sh` 默认离线复用依赖缓存，首次运行可设 `GRADLE_OFFLINE=0`。发版门禁可单独运行 `./scripts/verify.sh --release`，该命令包含单元测试、Lint、Python 约束测试、架构边界检查与 release APK 构建；签名配置见上述前置条件。主机验证不代替 [真机冒烟测试](SMOKE_TESTS.md)。

## 步骤

1. 更新 [`app/build.gradle.kts`](<../app/build.gradle.kts>) 的 `versionName` 与 `versionCode`，或保持不动由脚本写入目标版本并把 `versionCode` 加一。
2. 在 [`CHANGELOG.md`](CHANGELOG.md) 新增恰好一个 `## vX.Y.Z` 小节；如需覆盖 Release 正文，可用 `--note-file PATH`，但仍须保留该版本小节。正文应写已核实的用户可见变化，空内容和占位文字会被拒绝。
3. 预览：`scripts/release.sh --dry-run X.Y.Z "一句话摘要"`。只做本地校验，不访问远端。
4. 执行：`scripts/release.sh X.Y.Z "一句话摘要"`。脚本会依次：
   - 运行 `scripts/verify.sh --release`（单元测试、Lint、release 构建），并用 `apksigner` 校验签名产物；
   - 以 `X.Y.Z: 摘要` 提交版本文件与 CHANGELOG，并创建附注 tag；
   - 原子推送分支与 tag；
   - 创建 GitHub Release，上传 `ShutterDown-vX.Y.Z.apk` 并核对附件摘要。
5. 发布后按 [SMOKE_TESTS.md](SMOKE_TESTS.md) 做一次真机核心冒烟。

## 续传

发版中断后以相同参数重跑。脚本以本地 tag、`app/build/release-artifacts/` 下的回执和远端 Release 记录判断已完成的阶段：已提交则不重复提交，已推送则不重复推送，Release 已存在则只补齐缺失附件。

## 约束

- 新版本只允许版本文件与 CHANGELOG 有待提交改动；续传要求工作区干净。
- 版本号须为 `X.Y.Z`，且与 HEAD 与工作区的 `versionName` 一致。
- 脚本不会改写远端历史，也不会覆盖已存在的 Release 附件。
