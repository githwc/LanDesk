<div align="center">

# 🖥️ LanDesk — 极速开源局域网远程桌面（Windows + Android）

**4K / 2K 120~144fps GPU 零拷贝硬件编码 · Glisse 零马赛克液态玻璃 UI · 虚拟 Xbox 360 手柄 · 系统服务锁屏解锁**

[![License: MIT](https://img.shields.io/badge/License-MIT-2563EB.svg)](LICENSE)
[![Windows PC](https://img.shields.io/badge/Windows_Host-.NET_8_WPF_x64-0891B2.svg)](pc-host/)
[![Android Client](https://img.shields.io/badge/Android_Client-Kotlin_API_26+-10B981.svg)](android-client/)
[![Release](https://img.shields.io/badge/Version-v5.9.0-7C3AED.svg)](https://github.com/HeroShenLong/LanDesk/releases)

*局域网零配置开箱即用 · 无内置私有服务器 · 可选留空自建公网信令/中继入口*

</div>

---

## ✨ 开源版说明（纯局域网开箱即用）

- **纯局域网默认零依赖**：本开源仓库仅包含 **Windows PC 被控端** 与 **Android 手机 / 平板控制端**，不含任何私有中继服务器地址、密钥或个人配置。手机与电脑处于同一 Wi-Fi / 局域网即可通过 **UDP 广播 + 组播 + `/24` TCP 探测**三通道自动发现，一键免密极速直连。
- **可选自建公网入口（默认留空）**：若希望在 5G / 异地网络下通过自建服务器进行信令打洞或中继，PC 端（`设置 → 网络`）与 Android 端（`我的 → 自建公网信令 / 中继服务器（可选）`）均已预留**空白配置表单**，按需自行填写即可启用；留空则保持纯粹的局域网直连模式。

---

## 💎 Glisse 液态玻璃动效与光学交互设计

LanDesk 移动端借鉴 [Glisse](https://glisse.kelvinzhang.com/) 与 Apple 液态玻璃光学语言，在 Android 13+ 上基于原生 **GPU AGSL `RuntimeShader`** 实现了**零马赛克、高帧率实时折射液态玻璃**：

- **13-Tap 双环高斯模糊 + 双线性采样**：显式启用 `BitmapShader.FILTER_MODE_LINEAR` 并配合 640p Choreographer VSync 同步采样，彻底消除 Android AGSL 常见的块状马赛克锯齿。
- **球面弯月折射 + RGB 色散 + 双层高光边**：边缘依据解析圆角 SDF 计算内收折射与微弱三原色色散，左上主光 + 右下反光勾勒立体水晶轮廓。
- **WCAG 4.5:1 壁纸自适应墨色**：实时采样玻璃背后的电脑画面亮度与纹理，亮色背景自动切换通透浅色玻璃 + 深色图标，暗色画面自动切换流光深色玻璃 + 纯白图标。
- **非对称人体工学布局**：左侧快捷键胶囊在仅配置 2 个快捷键时自动收窄并对准前置挖孔下方（避免遮挡）；右侧为全高功能条；呼出输入法/键盘时两侧液态玻璃自动优雅隐藏，收起键盘后自动弹回。

<div align="center">

| 远控双侧液态玻璃收起 / 展开动效（向右上角缩入悬浮液滴） | 首页底部液态玻璃导航栏（Jetpack 弹簧物理拉伸胶囊） |
| :---: | :---: |
| <img src="docs/screenshots/anim-liquid-glass-rail.gif" alt="Glisse 液态玻璃双侧栏收起展开动效" width="540"/> | <img src="docs/screenshots/anim-liquid-glass-dock.gif" alt="液态玻璃底部导航栏弹簧切页动效" width="270"/> |

</div>

---

## 📱 Android 手机端 & 平板端真实 UI 展示

### 1. 首页设备列表 · 二级详情页 · 留空自建服务器入口

<div align="center">

| 可控设备首页（实时电脑壁纸卡片 + 液态玻璃底栏） | 设备详情页（全景壁纸 + 4 项快捷操作 + 记忆画质） | 我的页面 & 可选自建公网服务器配置（默认留空） |
| :---: | :---: | :---: |
| <img src="docs/screenshots/android-home.png" alt="Android 首页可控设备列表" width="260"/> | <img src="docs/screenshots/android-detail.png" alt="Android 设备详情页" width="260"/> | <img src="docs/screenshots/android-mine-relay.png" alt="Android 我的页面与自建服务器留空配置" width="260"/> |

</div>

- **真实电脑壁纸缩略图**：自动读取并本地缓存每台 Windows 电脑的真实桌面壁纸（离线仍保留显示），点击左侧壁纸图一键直达桌面，点击右侧信息区进入详情页。
- **Wake-on-LAN 局域网唤醒**：离线卡片自动显示 `⚡ 开机` 按钮，支持局域网魔术包远程唤醒电脑。
- **独立设备配置记忆**：为每台电脑分别记住分辨率、帧率、码率、编码格式、触控模式与灵敏度。

---

### 2. 横屏实时远控 · 操作抽屉 · 三标签键盘 · 虚拟 Xbox 360 手柄

<div align="center">

| 4K / 2K 120fps 实时远控 + Glisse 双侧液态玻璃快捷栏 | 旗舰侧滑操作抽屉（操控方式 / 画质帧率 / 声音 / 防窥 / 手柄） |
| :---: | :---: |
| <img src="docs/screenshots/android-remote-desktop.png" alt="Android 横屏实时远控与双侧液态玻璃" width="430"/> | <img src="docs/screenshots/android-remote-drawer.png" alt="Android 侧滑操作抽屉" width="430"/> |

| 三标签电脑键盘（呼出时双侧玻璃栏智能自动隐藏、零遮挡） | 内置半透明虚拟 Xbox 360 手柄（联动 PC 端 ViGEmBus 原生映射） |
| :---: | :---: |
| <img src="docs/screenshots/android-remote-keyboard.png" alt="Android 三标签电脑键盘面板" width="430"/> | <img src="docs/screenshots/android-remote-gamepad.png" alt="Android 虚拟 Xbox 360 手柄覆盖层" width="430"/> |

</div>

- **抗误触双指矢量手势引擎**：基于夹角余弦与位移比精确区分「双指滚轮」与「双指捏合缩放」，杜绝缩放与滚动互相打架；支持相对触控板、虚拟鼠标（自动隐藏 PC 真光标防重影）、屏幕直触三种操控模式。
- **三标签键盘面板**：集成「系统输入法（支持中文直输 + 画面智能上抬防遮挡）」「双排常用快捷键网格（可自定义）」「双页全功能电脑键盘（含 `Ctrl / Alt / Shift / Win` 组合键锁 + F1~F12 + 方向键 + 震动反馈）」。
- **虚拟 Xbox 360 手柄 + 实体手柄透传**：内置半透明双摇杆 / 十字键 / ABXY / 扳机键，亦支持蓝牙/USB 实体手柄与外接蓝牙键盘（含无障碍模式系统快捷键拦截）。

---

### 3. 平板横屏原生适配（如 Xiaomi Pad / 大屏平板）

<div align="center">

<img src="docs/screenshots/android-tablet-home.png" alt="Android 平板横屏自适应界面" width="760"/>

</div>

自动识别 `smallestScreenWidthDp >= 600` 的平板设备，开放横竖屏自适应布局、居中悬浮液态玻璃底栏，并在远控时支持外接键盘（`Win / Alt+Tab / Esc / Cmd→Ctrl` 重映射）与蓝牙鼠标指针锁定。

---

## 💻 Windows PC 被控端真实 WPF 界面展示

PC 端采用 **.NET 8 WPF** 现代浅色轻拟态设计，支持 Windows 11 原生圆角、硬件编码自动探测、单文件轻量部署与 **Windows SYSTEM 系统服务**。

<div align="center">

| 首页仪表盘（真实桌面壁纸卡片 · 实时 FPS/码率遥测 · 一键隐私防窥） | 常规设置（Windows 系统服务重启锁屏前即在线 · 管理员全窗口） |
| :---: | :---: |
| <img src="docs/screenshots/pc-home.png" alt="Windows PC 被控端首页仪表盘" width="430"/> | <img src="docs/screenshots/pc-settings-general.png" alt="Windows PC 常规设置与系统服务" width="430"/> |

| 画面与性能（GPU 零拷贝 4K 120/144fps · WASAPI 48kHz · 扩展副屏） | 网络设置（纯局域网三通道直连 · 留空可选自建服务器配置卡） |
| :---: | :---: |
| <img src="docs/screenshots/pc-settings-perf.png" alt="Windows PC 画面与性能设置" width="430"/> | <img src="docs/screenshots/pc-settings-network.png" alt="Windows PC 网络与留空自定义服务器设置" width="430"/> |

</div>

---

## 🚀 核心功能特性一览

| 模块 | 核心特性 |
|---|---|
| **超低延迟视频管线** | DXGI Desktop Duplication 采集 + **AMD Native AMF / NVIDIA NVENC / Intel QSV** 硬件零拷贝编码（H.265 HEVC / H.264 / JPEG），双线程异步采集与排水，支持 **4K / 2K 120~144fps** 智能 VBR 动态码率。 |
| **高保真低延迟音频** | 48kHz 立体声 WASAPI 回环采集与 Android `AudioTrack` 低延迟播放；支持虚拟音频隔离与「被控端静音（仅手机出声）」，异常断开自动恢复电脑扬声器。 |
| **系统级权限与安全** | 内置 Windows SYSTEM 后台服务（`LanDeskService`），**电脑重启到达锁屏界面前即自动上线**，手机可直接输入密码解锁、操控任务管理器与 UAC 弹窗；支持 6 位安全 PIN 码（SHA-256 质询）或局域网免密一键直连。 |
| **隐私防窥屏** | 基于 `SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE)` 实现物理屏幕黑屏防窥、手机远控画面不受影响，断开连接自动安全恢复桌面。 |
| **多显示器 & 无线副屏** | 支持物理多屏切换、虚拟显示器扩展副屏、按手机/平板分辨率自动匹配及断开自动还原。 |
| **双向断点续传文件传输** | 内置电脑目录浏览与批量上传/下载，支持 `.part` 断点续传与冲突策略（跳过/覆盖/重命名）。 |
| **局域网零配置穿透** | UDP 广播 (`21119`) + 组播 (`239.255.211.19`) + `/24` 并发 TCP (`21118`) 三通道自动发现，主动绑定物理网卡绕过 Clash / VPN TUN 虚拟代理；支持一键放行 Windows 防火墙与 WOL 远程开机。 |
| **可选自建公网架构** | 代码内置统一 `ITransport` / `RemoteTransport` 抽象与 STUN + UDP P2P 打洞引擎；默认留空不连任何外部服务器，有需要可自行接入自定义信令/中继服务。 |

---

## 🏗️ 系统架构

```mermaid
flowchart LR
    subgraph PC["Windows PC 被控端 (.NET 8 WPF + Core)"]
        CAP["DXGI 桌面复制 / WASAPI 48kHz"] --> ENC["GPU 零拷贝编码 (AMF / NVENC / QSV)"]
        ENC --> SRV["RemoteHostServer (TCP 21118)"]
        DISC_PC["三通道 LAN 发现 (UDP 21119 / 组播)"]
        INJ["Win32 SendInput + ViGEmBus Xbox 360"]
        SRV --> INJ
    end

    subgraph NET["局域网直连（默认） / 可选自建服务器"]
        LAN["物理局域网极速直连 (TCP 21118 · 1~3ms)"]
        OPT["可选自定义信令/中继 (默认留空关闭)"]
    end

    subgraph ANDROID["Android 控制端 (Kotlin + AGSL)"]
        CLI["RemoteSessionClient"] --> DEC["MediaCodec 硬件解码 (HEVC / H.264)"]
        DEC --> UI["Glisse 液态玻璃 UI + 触控 / 键盘 / 虚拟手柄"]
        DISC_AND["LanDiscoveryScanner"]
    end

    SRV <--> LAN
    LAN <--> CLI
    DISC_PC <--> DISC_AND
    SRV -. "可选配置" .-> OPT
    CLI -. "可选配置" .-> OPT
```

---

## ⚡ 快速开始（局域网 3 步即连）

1. **安装 Windows 被控端**：前往 [Releases](https://github.com/HeroShenLong/LanDesk/releases) 下载 `LanDeskHost-Setup-5.9.0.exe` 并安装（自动配置防火墙与锁屏前系统服务）。
2. **安装 Android 控制端**：在手机或平板上安装 `LanDesk-Client-5.9.0.apk`。
3. **同局域网一键直连**：确保手机与电脑连接同一路由器 / 局域网，打开手机端 LanDesk，首页将自动发现电脑并加载真实桌面壁纸，点击卡片即可进入 120fps 远程桌面！

> **提示（自定义公网服务器）**：如需跨网 / 5G 远程控制，可在 PC 端 `设置 → 网络 → 启用自建公网信令 / P2P 穿透服务` 与 Android 端 `我的 → 公网信令 / 中继服务器（可选）` 中填入您自建服务器的地址、端口与 Token。详细二进制帧协议请查阅 [docs/PROTOCOL.md](docs/PROTOCOL.md)。

---

## 🛠️ 从源码构建

### 环境要求
- **Windows PC 端**：Windows 10 / 11 (x64)、[.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0)、（可选）[Inno Setup 6](https://jrsoftware.org/isinfo.php) 用于打包安装包。
- **Android 端**：JDK 17、Android SDK (API 36)。

### 仓库结构
```text
LanDesk/
├── pc-host/
│   ├── LanDesk.Core/        # 采集、GPU 零拷贝编码、音频、输入/手柄注入、文件传输、LAN/P2P 传输层
│   ├── LanDesk.Host/        # Windows WPF 现代桌面端 + Windows System Service 锁屏代理
│   └── LanDesk.Tests/       # 端到端自动化验证套件（25 项核心测试）
├── android-client/          # Android Kotlin 客户端（Glisse AGSL 液态玻璃、MediaCodec、手势/键盘/手柄）
├── installer/               # Inno Setup 6 安装包脚本
├── docs/
│   ├── PROTOCOL.md          # LanDesk v5.9 二进制协议规范
│   └── screenshots/         # 真实 UI 截图与动效 GIF
└── build-all.ps1            # 一键测试、发布 PC 安装包与 Android APK
```

### 编译与测试命令

```powershell
# 1. 运行 PC 端 25 项端到端测试（采集 / GPU 编码 / 音频 / 文件传输 / 手柄 / 传输层）
dotnet run --project pc-host/LanDesk.Tests/LanDesk.Tests.csproj -c Release

# 2. 编译 PC 端单文件自包含可执行程序
dotnet publish pc-host/LanDesk.Host/LanDesk.Host.csproj -c Release -r win-x64 --self-contained true `
  -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true `
  -o publish/pc-host

# 3. 运行 Android 单元测试并构建 Release APK
cd android-client
.\gradlew.bat testDebugUnitTest assembleRelease --no-daemon

# 或直接运行一键全量构建脚本（输出至 dist/）
.\build-all.ps1
```

---

## 📄 开源协议

本项目基于 [MIT License](LICENSE) 开源，欢迎 Star、Fork 与提交 Pull Request！
