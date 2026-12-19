# Fcitx5 Android 剪贴板同步插件 (SyncClipboard)

这是一个为 [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) 开发的插件，用于实现与 [SyncClipboard](https://github.com/Jeric-X/SyncClipboard) 服务的剪贴板同步功能。

注意：fcitx5-android目前只允许同签名插件注入并运行，请到 [Fcitx5-Android-ResignforSyncclipboard](https://github.com/qh7574/Fcitx5-Android-ResignforSyncclipboard) 下载重新签名后的主程序以及插件APK并安装，注意备份数据！

## 功能特性

*   **双向同步**：支持将手机剪贴板推送到服务器，以及从服务器拉取最新剪贴板内容到手机。
*   **智能防抖**：避免本地与远程内容的循环更新。
*   **功耗优化**：省电模式下降频到 60 秒；“锁屏后继续同步”默认开启，可手动关闭以省电；WebDAV 服务器会使用 ETag 减少流量。
*   **格式支持**：支持文本上下行；可下载服务器上的图片/文件并复制 uri 到剪贴板。手机端本地复制的图片/文件暂不支持自动上传（Phase 1 限制）。
*   **断网重试**：本地待上传文本和远端拉取失败都会保留并按指数退避重试（上限 60 秒）。
*   **控制磁贴**：提供磁贴开关，可在通知中心控制同步开启/关闭。

## 编译指南

本项目为独立的 Android Studio 项目。

1.  使用 Android Studio 打开 `fcitx5-syncclipboard` 文件夹。
2.  等待 Gradle 同步完成。
3.  点击菜单栏 `Build` -> `Build Bundle(s) / APK(s)` -> `Build APK(s)`。
4.  编译生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk` (调试版) 或 `release` 目录下。

命令行编译与单测（需要 JDK 17+ 和 Android SDK 34）：

```powershell
$env:JAVA_HOME='D:\Tools\jdk-21'
$env:ANDROID_HOME='D:\Android\Sdk'
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --console=plain
```

## 安装与配置

1.  **安装插件**：
    *   将编译好的 APK 安装到已安装 Fcitx5 Android 的设备上。
2.  **启用插件**：
    *   打开 Fcitx5 设置 -> 插件 -> 确保 "Clipboard Sync" 已启用。
3.  **配置服务**：
    *   在应用列表找到 "Clipboard Sync" (或通过 Fcitx5 插件设置进入)。
    *   **服务器地址**：输入 SyncClipboard 服务器地址（兼容 WebDAV，例如 `http://192.168.1.50:5033`）。如果通过反向代理增加了路径前缀，请一并填写。
    *   **用户名/密码**：输入 Basic Auth 认证信息。
    *   **同步间隔**：设置后台轮询间隔（默认为 3 秒）。
    *   **下载目录**：设置同步非文本文件（如图片、文件）时的保存目录。
    *   点击“测试连接”按钮验证配置是否正确。
    *   **开启同步**：确保“开启同步”开关处于打开状态。
    *   **锁屏后继续同步**：默认开启；关闭后屏幕熄灭时停止轮询以节省电量。

## 兼容性说明

*   已在 SyncClipboard 服务端 **v3.3.5** 上验证文本和文件的 HTTP/JSON 协议。
*   官方服务端不提供 ETag；插件会回退到 profile hash 判重，不会因此报错。
*   服务端 v3.3.0+ 的 `transferDataHash` 是可选字段；插件能解析并兼容该字段，当前文本上传无需提供。

## 升级注意

旧版插件（<= 0.1.3）上传的中文/emoji 文本可能已在服务端历史中留下损坏记录（`hasData=true, dataName=null`）。新版插件收到这类 Text profile 时会降级为内联文本并写警告日志，但服务端按 hash 复用旧记录，**重新上传同一文本不会自动修复这些已存在的记录**，PC 端仍可能收不到。

升级插件后请删除受影响的服务端历史记录，再用新版插件或桌面端重新上传；无法操作服务端历史时，可由服务端管理员清理对应记录/当前 `SyncClipboard.json`。

## Phase 1 已知限制

*   手机端本地复制的图片/文件不会自动上传，因为 Fcitx 的 transformer 只传递字符串。
*   长时间锁屏/Doze 下，轮询仍可能被系统网络限制；Phase 2 计划增加可选前台服务与实时推送。
*   后台常驻依赖 Fcitx 进程存活；Fcitx 断开后插件会退避重连，但进程被系统完全回收时仍需重新启动 Fcitx。
      
**提示：插件启用后若未正确同步，请进入fcitx5设置➡️右上角➡️开发者➡️重启Fcitx实例**  


## 技术架构

*   **语言**：Kotlin
*   **通信**：AIDL (与 Fcitx5 交互), HTTP/JSON (与服务器交互)
*   **依赖**：OkHttp, Kotlinx Serialization, AndroidX Preference

## 日志调试

使用 Logcat 查看插件运行状态：
```bash
adb logcat -s FcitxClipboardSync
```
日志将包含连接状态、上传/下载进度及错误信息。


## 感谢

*   [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) 项目提供了输入法框架。
*   [SyncClipboard](https://github.com/Jeric-X/SyncClipboard) 项目提供了剪贴板同步 API。
