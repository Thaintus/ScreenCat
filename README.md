# ScreenCat · 本地投屏

面向老旧 Android TV 的轻量 **DLNA / UPnP MediaRenderer**。手机在视频播放页选择「投屏」，电视接收视频地址并通过原生硬件解码播放。当前版本为 **7.0.1（versionCode 62）**。

## 适用范围

- 当前实测设备：**海信 VIDAA_TV / Hi3751 / Android 4.4.2（API 19）**。
- `minSdk 19`、`targetSdk 19`、`compileSdk 34`，纯 Java，无 AndroidX 或其他运行时依赖。
- 支持 HLS（含 AES-128 分片）、HTTP Range 的 MP4，以及已在实测设备验证过的 FLV 直播。
- 支持设备发现、手机投屏控制、播放状态订阅、播放/暂停、停止、拖动、音量及连播。
- **不包含** AirPlay、Miracast、整屏镜像、乐播私有协议或本地视频转码。

手机与电视须处于同一局域网，并允许 UDP 组播。不同电视的 DLNA、TLS、硬件解码能力不同，不能把一台设备的验证结果推广到全部型号。

## 使用

1. 构建 APK，用 ADB 安装到你明确授权的电视：
   ```sh
   adb connect <电视地址>:5555
   adb -s <电视地址>:5555 install -r app/build/outputs/apk/release/app-release.apk
   ```
2. 电视上启动一次「本地投屏」。当前默认设备名为 **客厅电视**，可在设备设置中查看。
3. 手机播放页点击「TV / 投屏」，选择此设备。电视会自动进入播放界面。
4. 当贝桌面、电视默认桌面和设备设置无需替换。

### 遥控器

| 按键 | 行为 |
|---|---|
| OK / Enter | 暂停或继续 |
| 左右键 | 点播前进/后退 5 秒；直播只显示状态，不执行拖动 |
| 菜单 | 唤出播放信息 |
| 返回（播放中） | 结束投屏，回到等待页 |
| 返回（等待页） | 2 秒内按两次，退出应用并停止服务 |

直播暂停后继续会刷新直播窗口，回到最新位置；点播从暂停位置恢复。排队中的下一集可自动连播；没有下一集时，播完停在末帧，不自动退出。

### 自启动限制

这台海信固件不会在开机后把 `BOOT_COMPLETED` 投递给该第三方包。项目保留兼容接收器作为补充，但**不承诺开机自启**；首次开机后手动启动应用即可。它不是默认桌面，也不修改系统启动设置。

## 技术结构

| 模块 | 职责 |
|---|---|
| `MainActivity`、`CastUi*` | 电视界面、遥控输入、按需刷新的播放信息 |
| `Renderer`、`Playback*` | 原生播放器生命周期、代次隔离、状态与限次恢复 |
| `Relay*`、`HlsPlaylist`、`PlaylistCache` | HLS 清单、选档、AES 解密、缓存、Range 与流式转发 |
| `WebServer`、`Xml`、`SsdpServer` | SOAP/GENA、设备描述和局域网发现 |
| `CastService`、`Boot*` | 前台服务、网络变化与资源释放 |
| `Background` | 有界后台任务与合并通知 |

关键限制：

- 播放器操作在主线程，快照供协议线程读取，停止或切源后拒绝过期回调。
- 直播仅在有效时轴曾推进后持续停滞达到阈值才限次重连，无时间戳的流不以此判卡。
- 后台线程、请求队列、播放清单和 AES 缓存均有上限；当前 AES 缓存最大 **24 MiB、8 段**。
- 播放信息自动隐藏后停止界面刷新；服务关闭时取消连接与任务并释放锁。
- 视频使用原生 `MediaPlayer`，没有引入 ExoPlayer/FFmpeg 运行时。
- HTTPS 使用系统证书校验，API 19 启用 TLS 1.2；不重试证书校验失败，不把 HTTPS 降级为 HTTP。
- 局域网诊断接口不输出原始投屏 URL、签名参数、密钥地址或完整播放清单。

## 构建

### 要求

- JDK 17
- Android SDK Platform 34、Build Tools 34
- Gradle Wrapper（仓库已包含；首次构建会下载 Gradle 8.9 和构建依赖）

```sh
# 首次构建：需要下载依赖，确保已安装 SDK Platform 34。
./gradlew :app:lintRelease :app:assembleRelease

# 已有缓存的重复构建：
./gradlew --offline :app:lintRelease :app:assembleRelease
```

Windows 使用 `./gradlew.bat`。应用 ID 为 `com.dubbo.cast`，版本定义在 `app/build.gradle`。发布产物为 `app/build/outputs/apk/release/app-release.apk`。`dist/` 仅用于本地归档，不纳入版本控制。

### 签名与覆盖安装

当前项目沿用本机默认 debug 签名，保持与既有安装包的签名兼容，便于用户应用覆盖安装。**它不是上架发布签名，也不提供或上传任何私钥。**

在另一台机器构建会得到不同证书，不能覆盖安装原机上的应用。若需迁移签名，应私下保存原签名文件、单独配置签名，不得把 keystore 或密码提交到仓库。未知设备首次安装前请先备份原 APK、确认包名和签名。回退可用本地备份，避免直接清除应用数据。

构建后可校验：

```sh
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --print-certs app/build/outputs/apk/release/app-release.apk
```

## 回归测试

主机测试不需要电视，也不访问外部服务。Python 负责启动 JVM 测试和本地 HTTP 假源，部分模块使用 Android 桩来验证时序。

设置 `JAVA_HOME` 与 `ANDROID_HOME`（或 `ANDROID_JAR`）后执行：

```sh
python qa/run_all.py
```

也可逐项执行：

```sh
python qa/playback/run.py
python qa/relay/run.py
python qa/service/run.py
python qa/ui/check.py --integration
```

包括：旧回调隔离、直播/点播状态、限次恢复、超时、HLS 相对地址与选档、异常重试、Range、AES 轮换密钥、48MiB 堆下流式传输 64MiB TS、缓存与队列上限、订阅生命周期及 UI 联编。

`qa/tv_acceptance.py` 是可选的真实电视测试，包含静音高清滚动 HLS、一次可控 503、直播恢复、点播拖动/连播/末帧、GENA 和 AES。它**会中断正在投屏的内容**，仅针对你明确控制的设备执行：

```sh
python qa/make_fixtures.py
python qa/tv_acceptance.py --tv <电视地址> --adb <ADB路径> --media <测试片目录> --case full
```

依赖 Python 的 `cryptography` 包，以及 `FFMPEG` 环境变量或 PATH 中的 FFmpeg。仅在主动添加 `--replace-session` 时，脚本才会替换已有投屏会话；不会卸载应用或改默认桌面。

## 验证范围与已知边界

- 7.0.1 已在目标海信电视上验证局域网发现、静音 1080p60 HLS、一次 503 恢复、直播最新窗口、点播暂停/拖动/连播/末帧、GENA 和 AES。
- 同源约 32 秒采样中，6.9 与 7.0.1 的 PSS 中位数分别为 9531 KiB 与 8808 KiB；这是该场景的结果，不是所有片源或设备的保证。
- 未承诺所有外部 HTTPS 源都能播放。实际 CDN、证书链、码流及弱网表现需要继续验证。
- 电视硬件视频层可能无法被系统截图捕获，因此验收以真实进度、输出状态和实测窗口数据为准，不以截图黑屏判故障。
- 本仓库保留当前源码与测试，不把个人设备、历史 APK 或本机 SDK/JDK 路径纳入发布。

## 许可证

沿用仓库根目录的 `LICENSE`。
