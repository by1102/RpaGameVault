# 拆包游戏管家 (RpaGameVault)

专为安卓端 Ren'Py 等拆包视觉小说/SLG 游戏打造的一键安装与彻底卸载工具。

## 核心功能
- **导入 ZIP 压缩包**：直接扫描下载目录，自动读取包内 `README / Install notes.txt` 解析 `Documents/...` 目标路径，边解压边归位（防息屏限速），自动记账并拉起安装 APK，可选自动删除原压缩包释放空间。
- **导入零散 APK + RPA**：适配启动器和 `.rpa` 分开下载的游戏，同分区毫秒级瞬间移动大文件，不占双倍存储空间。
- **一键彻底卸载**：在托管列表点“彻底卸载”，一键拉起系统卸载 APK 并同步清空 `Documents` 下几个 GB 的数据目录及缓存，不留垃圾。
- **一键清残留**：扫描下载目录中超过 50MB 的历史 `.zip / .apk / .rpa` 大文件残留。

## 零环境云端编译 APK（GitHub Actions）
1. 在 GitHub 新建一个仓库（公开或私有均可，建议选 **Private** 私人仓库）。
2. 将本项目解压后的全部文件上传到仓库根目录（包含隐藏文件夹 `.github/workflows/build-apk.yml`）。
3. 打开仓库顶部的 **Actions** 标签页，等待约 2~3 分钟编译完成（也可点击右侧 **Run workflow** 手动触发）。
4. 点进绿色勾号的构建记录，在页面底部 **Artifacts** 处点击下载 **`RpaGameVault-APK`**，解压出 `app-debug.apk` 发到手机安装即可。
