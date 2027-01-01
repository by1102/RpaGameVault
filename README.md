# 路游 (LuYou / RpaGameVault)

专为安卓端 Ren'Py 等拆包视觉小说 / SLG 游戏打造的一键安装、彻底卸载与统一启动器。

## 核心功能
- **多格式压缩包导入（ZIP / 7z / RAR）**：自动扫描下载目录，双引擎兼容 Deflate64 / BZIP2 / LZMA / Zstd / 7z / RAR4 / RAR5 及加密压缩包，自动解析说明文档中的 `Documents/...` 目标路径，边解压边归位，自动记账并拉起安装 APK。
- **导入零散 APK + RPA**：适配启动器和 `.rpa` 分开下载的游戏，同分区毫秒级移动大文件，不占双倍存储空间。
- **统一游戏启动器**：展示真实游戏图标，轻点整张卡片直接启动，支持一键收录手机里已安装的游戏/应用、置顶、游玩次数与最近游玩时间统计、右侧 `⋮` 管理菜单。
- **一键彻底卸载与清残留**：按账本同步清空 `Documents` 外置数据目录、缓存 APK 并拉起系统卸载；支持扫描下载目录 `>50MB` 历史安装包残留。
- **固定正式签名 + App 内联网一键更新**：通过 GitHub Actions Secrets 使用固定 PKCS#12 正式签名构建 Release APK，并自动发布到 GitHub Releases；点击主界面版本号徽章即可检查更新、下载并校验 SHA-256 后直接覆盖升级（保留全部数据与权限）。

## 云端编译与自动发布（GitHub Actions）
推送到 `main` / `master` 分支或手动触发 `Build Android APK` 工作流后，自动完成：
1. 从 GitHub Actions Secrets 解密固定签名密钥（`ANDROID_KEYSTORE_BASE64` / `ANDROID_KEYSTORE_PASSWORD` / `ANDROID_KEY_ALIAS` / `ANDROID_KEY_PASSWORD`）。
2. 构建并校验已签名的正式版 APK（`LuYou-v<versionName>.apk`）。
3. 上传构建制品 `RpaGameVault-APK`，并自动创建/更新对应的 GitHub Release 供 App 内直接检查和下载更新。
