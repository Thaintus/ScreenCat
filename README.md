<div align="center">

<img src="app/src/main/res/drawable-xhdpi/ic_launcher.png" width="84" height="84" alt="ScreenCat 图标" />

# ScreenCat · 本地投屏

**面向老旧 Android 4.4 电视的极简零依赖 DLNA / UPnP 投屏接收端**

纯 **Java 8** 编写 · 零 AndroidX / ExoPlayer / FFmpeg 运行时依赖 · 原生硬件解码 · 实测内存约 **8.6 MiB PSS**

[![Android](https://img.shields.io/badge/Android-4.4%2B_(API_19)-3ddc84?logo=android&logoColor=white)](#适用范围与能力边界)
[![Java](https://img.shields.io/badge/Java-8_(Zero_Deps)-f89820?logo=openjdk&logoColor=white)](#技术架构)
[![Protocol](https://img.shields.io/badge/Protocol-DLNA_%2F_UPnP-2563eb)](#适用范围与能力边界)
[![Memory](https://img.shields.io/badge/PSS-~8.6_MiB_(实测)-22c55e)](#实测表现与已知边界)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[适用范围](#适用范围与能力边界) · [技术架构](#技术架构) · [安装与使用](#安装与使用) · [遥控器按键](#遥控器操作) · [源码构建](#从源码构建) · [回归测试](#回归测试与实机验收) · [已知边界](#实测表现与已知边界)

</div>

---

## 简介

**ScreenCat（本地投屏）** 是一款专为老旧 Android 电视 / 机顶盒打造的轻量级 **DLNA / UPnP MediaRenderer**。手机在视频播放页点击「投屏」后，电视端接收媒体地址，通过本地流式代理与 Android 原生 `MediaPlayer` 硬件解码直接播放。

全项目仅用纯 Java 8 实现协议栈、本地代理与电视端界面，不引入 AndroidX、ExoPlayer 或 FFmpeg 等重型运行时，在低内存老设备上依然保持克制的常驻占用与稳定的播放生命周期。

---

## 适用范围与能力边界

### 支持的能力
- **标准 DLNA / UPnP 投屏链路**：SSDP 局域网设备发现、SOAP 投屏控制、GENA 播放状态订阅；支持播放、暂停、停止、进度拖动、音量调节与排队连播。
- **常见流媒体格式**：支持 **HLS**（含 AES-128 加密与密钥轮换）、支持 HTTP Range 的 **MP4**，以及已在实测设备验证通过的 **FLV 直播**。
- **老系统安全传输**：在 Android 4.4（API 19）主动启用 **TLS 1.2**，严格遵循系统证书校验，不静默降级为 HTTP、不跳过证书校验。
- **轻量无侵入**：`minSdk 19`、`targetSdk 19`、`compileSdk 34`，纯 Java 无第三方运行时依赖；无需替换当贝桌面、系统默认桌面或设备设置。

### 不包含的范围
- **不包含** AirPlay、Miracast、整屏镜像、乐播私有协议或本地视频转码。

> [!NOTE]
> - 手机与电视需处于同一局域网，且路由器/网络允许 **UDP 组播**。
> - 当前实测机型为 **海信 VIDAA_TV / Hi3751 / Android 4.4.2（API 19）**。不同电视的 DLNA、TLS 与硬件解码能力差异较大，单型号的验证结果不能直接推广到全部机型。

---

## 技术架构

```mermaid
flowchart LR
    Phone["手机视频 App (DLNA 控制端)"] <-->|"SSDP 组播发现"| SSDP["SsdpServer"]
    Phone <-->|"SOAP 控制 / GENA 订阅"| Web["WebServer / Xml"]

    subgraph TV["ScreenCat (Android 4.4 TV · 纯 Java 8)"]
        SSDP --> Svc["CastService 前台服务"]
        Web --> Svc
        Svc --> Ren["Renderer / Playback* (主线程代次隔离)"]
        Ren --> Relay["Relay* / HlsPlaylist / PlaylistCache (选档 · AES-128 · Range)"]
        Relay --> MP["Android 原生 MediaPlayer (硬件解码)"]
        Ren --> UI["MainActivity / CastUi* (全屏与遥控输入)"]
    end

    Relay <-->|"HTTP / HTTPS (TLS 1.2)"| Source["上游媒体源 (HLS / MP4 / FLV)"]
```

### 核心模块

| 模块 | 职责说明 |
| :--- | :--- |
| `MainActivity`、`CastUi*`、`SeekProgressView` | 电视全屏界面、遥控器按键处理与按需刷新的播放信息浮层 |
| `Renderer`、`Playback*` | 原生 `MediaPlayer` 生命周期管理、代次隔离、状态快照与限次恢复 |
| `Relay*`、`HlsPlaylist`、`PlaylistCache` | 本地流式代理、HLS 清单解析与选档、AES-128 解密、有界缓存与 Range 转发 |
| `WebServer`、`Xml`、`SsdpServer` | UPnP 设备描述、SOAP 指令分发、GENA 事件订阅与局域网发现 |
| `CastService`、`Boot*` | 前台服务托管、网络变化响应与退出时资源清理 |
| `Background` | 有界后台线程与合并状态通知 |

### 关键工程约束与稳定性设计
- **线程与代次隔离**：播放器控制统一在主线程执行，协议线程仅读取只读快照；停止或切换片源后自动丢弃过期回调。
- **克制的直播重连策略**：仅在有效时间轴曾推进后持续停滞达到阈值时触发限次重连，无时间戳的直播流不误判卡顿。
- **严格内存上限**：后台线程、请求队列、清单缓存与 AES 缓存均有界；当前 AES 分片缓存上限为 **24 MiB / 8 段**，播放信息浮层隐藏后自动停止界面刷新。
- **传输与隐私安全**：HTTPS 严格校验系统证书（证书失败不重试、不降级 HTTP）；局域网诊断接口脱敏，不输出原始投屏 URL、签名参数、密钥地址或完整播放清单。

---

## 安装与使用

1. 参考下方 [从源码构建](#从源码构建) 编译 APK，通过 ADB 安装到你明确授权的电视设备：
   ```sh
   adb connect <电视地址>:5555
   adb -s <电视地址>:5555 install -r app/build/outputs/apk/release/app-release.apk
   ```
2. 在电视上启动一次「**本地投屏**」（默认投屏设备名为 **`客厅电视`**，可在应用内设置查看）。
3. 打开手机端视频播放页，点击「TV / 投屏」并选择该设备，电视即自动切入全屏播放。

### 遥控器操作

| 遥控器按键 | 对应行为 |
| :--- | :--- |
| **OK / Enter** | 暂停或继续播放 |
| **左 / 右键** | 点播快退 / 快进 5 秒；直播仅显示状态，不执行拖动 |
| **菜单键** | 唤出当前播放信息浮层 |
| **返回键（播放中）** | 结束本次投屏，返回等待页 |
| **返回键（等待页）** | 2 秒内连按两次，退出应用并停止后台服务 |

- **续播与连播**：直播暂停后继续会刷新至最新直播窗口；点播从原暂停位置恢复。队列中有下一集时自动连播，无下一集时播完停留在末帧、不自动退出。

> [!NOTE]
> **关于开机自启**：实测目标海信固件不会向该第三方包投递标准 `BOOT_COMPLETED` 广播。项目保留兼容广播接收器作为补充，但**不承诺开机自启**；设备重启后手动打开一次应用即可。

---

## 从源码构建

### 环境要求
- **JDK 17**
- **Android SDK Platform 34** 与 **Build Tools 34**
- **Gradle Wrapper**（仓库已内置，首次构建自动下载 Gradle 8.9 与构建插件）

### 构建命令

```sh
# 首次构建（含 Lint 检查与 Release 打包）
./gradlew :app:lintRelease :app:assembleRelease

# 已有本地缓存时的离线构建
./gradlew --offline :app:lintRelease :app:assembleRelease
```

- Windows 环境请将 `./gradlew` 替换为 `.\gradlew.bat`。
- 应用包名为 `com.dubbo.cast`，版本信息维护在 [`app/build.gradle`](app/build.gradle)，默认产物位于 `app/build/outputs/apk/release/app-release.apk`（`dist/` 仅作本地归档，不入库）。

<details>
<summary><b>展开查看：签名策略与覆盖安装说明</b></summary>

- 当前构建配置沿用本机默认 debug 签名，用于保持与既有侧载安装包的签名一致，方便本地覆盖安装。**它并非应用商店发布签名，仓库内不包含也不上传任何私钥或 keystore。**
- 在另一台电脑重新构建会生成不同证书，无法直接覆盖原机上的安装包；如需跨机保持签名一致，请私下妥善保管签名文件并在本地单独配置。
- 首次安装到未知设备前建议先备份原 APK 并核对包名与签名，回退优先使用本地备份而非清除应用数据。

构建完成后可用 `apksigner` 核验签名证书：

```sh
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --print-certs app/build/outputs/apk/release/app-release.apk
```

</details>

---

## 回归测试与实机验收

### 主机自动化回归测试（无需电视 / 无需外网）

测试套件由 Python 驱动本地 JVM 与内置 HTTP 模拟源执行，部分模块通过 Android 桩校验时序与边界条件。配置好 `JAVA_HOME` 与 `ANDROID_HOME`（或 `ANDROID_JAR`）后运行：

```sh
# 一键运行全部主机回归测试
python qa/run_all.py

# 或按模块单独执行
python qa/playback/run.py
python qa/relay/run.py
python qa/service/run.py
python qa/ui/check.py --integration
```

覆盖范围包括：过期回调隔离、直播/点播状态流转、限次重连与超时、HLS 相对地址与码率选档、异常重试、HTTP Range、AES 轮换密钥、**48 MiB 堆限制下流式转发 64 MiB TS**、缓存与队列上限、GENA 订阅生命周期及 UI 联编校验。

<details>
<summary><b>展开查看：可选真实电视验收测试（qa/tv_acceptance.py）</b></summary>

[`qa/tv_acceptance.py`](qa/tv_acceptance.py) 用于针对你明确控制的真实电视执行端到端验收，包含静音 1080p60 滚动 HLS、可控 503 恢复、直播最新窗口、点播拖动/连播/末帧、GENA 与 AES 用例。

> [!WARNING]
> 该脚本会向目标电视发起投屏操作，且在主动传入 `--replace-session` 时**会中断正在进行的投屏会话**（不会卸载应用或修改默认桌面）。

前置依赖：Python `cryptography` 包，以及 `FFMPEG` 环境变量或 `PATH` 中的 FFmpeg。

```sh
python qa/make_fixtures.py
python qa/tv_acceptance.py --tv <电视地址> --adb <ADB路径> --media <测试片目录> --case full
```

</details>

---

## 实测表现与已知边界

- **实机验收覆盖（7.0.1 / `versionCode 62`）**：已在海信 Android 4.4.2 实测设备上通过局域网发现、静音 1080p60 HLS、可控 503 恢复、直播最新窗口、点播暂停/拖动/连播/末帧、GENA 订阅与 AES-128 播放验证。
- **内存对比参考**：同片源约 32 秒采样中，6.9 与 7.0.1 的 PSS 内存占用中位数分别为 `9,531 KiB` 与 **`8,808 KiB`（约 8.6 MiB）**（该数据仅代表此场景实测结果，不作为所有片源与设备的承诺）。
- **外部片源差异**：未承诺全部外部 HTTPS 源均能正常播放，实际 CDN、证书链、编码规格及弱网表现因源而异。
- **硬件视频层截图限制**：老旧电视的硬件解码视频层可能无法被系统截屏捕获，实机排查与验收以实际播放进度、服务输出状态及实测窗口数据为准，不应仅凭截图黑屏判定故障。

---

## 开源许可

本项目基于 [MIT License](LICENSE) 开源。
