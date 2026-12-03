<div align="center">

# 🖥️ 逆向UU远程UI-LanDesk

**1:1 像素级还原网易 UU 远程桌面端 UI 与全套多级控制中心 · 4K/2K 120~144fps GPU 零拷贝硬件编码 · PC 互控 & Android/平板远控 · Glisse 零马赛克液态玻璃**

[![License: MIT](https://img.shields.io/badge/License-MIT-2563EB.svg)](LICENSE)
[![Windows PC](https://img.shields.io/badge/Windows_Host-.NET_8_WPF_x64-0891B2.svg)](pc-host/)
[![Android Client](https://img.shields.io/badge/Android_Client-Kotlin_API_26+-10B981.svg)](android-client/)
[![Release](https://img.shields.io/badge/Version-v6.3.0-7C3AED.svg)](https://github.com/HeroShenLong/LanDesk/releases)

*1:1 复刻网易 UU 远程视觉语言与交互细节 · 纯局域网零配置开箱即用 · 无内置私有服务器 · 留空支持自建公网信令/中继/OTA*

</div>

---

## 🎨 为什么要做「逆向UU远程UI-LanDesk」？

网易 UU 远程（GameViewer）拥有目前国内远程桌面软件中极其清爽、克制、符合直觉的现代浅色桌面交互语言，但其核心高帧率/高画质/真彩等特性逐步走向商业会员制。

**逆向UU远程UI-LanDesk** 从零基于 **.NET 8 WPF + Direct3D 11 + AMD AMF / NVIDIA NVENC / Intel QSV** 与 **Android Kotlin + AGSL RuntimeShader** 完整自研底层远控引擎，并在 **UI 视觉规范、窗体结构、浏览器式顶部标签栏、控制中心一级菜单及全部 8 组二级级联菜单、右下角实时网络遥测浮窗、扁平化启动参数面板** 上对网易 UU 远程进行了 **1:1 深度还原与细节精修**，同时完全开源、零收费、无任何私有云绑定。

### ✨ UU 远程 UI 还原亮点一览

- **主界面双栏布局还原**：左侧「我的设备」折叠分组（绿点在线指示 + 蓝色 Windows 图标 + 本机/局域网其他电脑无缝切换 + 底部网络就绪角标），右侧全景桌面壁纸卡片（「进入桌面 →」半透明悬浮胶囊 + 4 项横向快捷操作栏 + 实时硬件能力瓷砖 + 现代扁平化默认启动参数面板）。
- **PC 互控远控窗口 1:1 复刻**：浅灰磨砂浏览器式顶部标签栏（品牌 Logo + 被控端主机名 + 通道安全盾牌 + 白色圆角「显示屏 1」标签 + `+` 快捷新连接 + 4 格满格绿色信号与 `HH:MM:SS` 实时计时器 + 独立静音键 +「控制中心」磨砂胶囊 + 独立一键全屏按钮 + 原生窗控）。
- **全套多级级联「控制中心」菜单**：纯白圆角卡片 + 柔和阴影 + 蓝色激活圆点 `•` + 矢量线性图标 + 快捷键右对齐标注 + 悬停柔和灰底 + 完整 8 组二级/三级级联子菜单（含内嵌自定义码率滑块、小窗透明度滑块、独立远控音量滑块）。
- **超越原版的细节增强**：
  - **全屏自动收起顶部栏**：点击右上角全屏图标（或 `F11` / `Ctrl+Alt+F`）立即进入真全屏并自动隐藏顶部栏，鼠标移至屏幕最顶端即刻丝滑唤出。
  - **隐藏被控端鼠标（默认开启）**：PC 互控时仅保留控制端本机鼠标，彻底告别双光标重影；支持在「外设」菜单一键切换。
  - **绝不篡改系统音量**：安装与运行全程严禁修改 Windows 主音量，声音调节仅作用于本地远控播放流。
  - **D3D11 零冻结渲染**：窗口缩放/全屏切换自动重建 SwapChain，杜绝画面卡死 0 FPS。

---

## 💻 Windows PC 端整体 UI 展示（1:1 还原 UU 远程）

### 1. 主界面仪表盘 & 局域网远程其他电脑详情页

<div align="center">

| 本机设备首页（UU 远程同款双栏 · 实时壁纸大卡 · 120fps 硬件遥测） | 远程其他电脑页（「进入桌面 →」全景壁纸 · 扁平化默认启动参数面板） |
| :---: | :---: |
| <img src="docs/screenshots/pc-home.png" alt="逆向UU远程UI-LanDesk PC主界面仪表盘" width="460"/> | <img src="docs/screenshots/pc-remote-peer.png" alt="逆向UU远程UI-LanDesk 远程连接其他电脑详情页" width="460"/> |

</div>

---

### 2. PC 互控远控窗口主界面 & 控制中心一级菜单

<div align="center">

| 远控窗口主界面（浏览器式顶栏 · 绿色信号计时 · 一键全屏 · 右下角网络状态浮窗） | 控制中心 · 一级总菜单展开（11 项全功能 + 矢量图标 + 快捷键 + 红色退出远控） |
| :---: | :---: |
| <img src="docs/screenshots/pc-viewer-main.png" alt="PC互控远控窗口主界面 1:1 还原UU远程顶栏" width="460"/> | <img src="docs/screenshots/pc-viewer-menu-root.png" alt="控制中心一级菜单完整展开" width="460"/> |

</div>

---

### 3. 控制中心全套 8 组二级级联菜单全景展示

以下均为真实运行中的 WPF `RemoteViewerWindow` 实机渲染截图，完整还原 UU 远程「控制中心」的每一项二级菜单：

<div align="center">

| 二级菜单 ①：显示屏与分辨率（跟随当前/被控端 · 4K~720P 多档 · 多屏切换） | 二级菜单 ②：画质 · 帧率 · 编码 · 帧率优先（50M~200M/自定义 · 144~30 帧 · HEVC/真彩4:4:4） |
| :---: | :---: |
| <img src="docs/screenshots/pc-viewer-sub-display.png" alt="控制中心二级菜单-显示屏与分辨率" width="460"/> | <img src="docs/screenshots/pc-viewer-sub-quality.png" alt="控制中心二级菜单-画质帧率与硬件编码" width="460"/> |

| 二级菜单 ③：窗口与小窗模式（自适应 / 1:1 实际大小 / 小窗置顶 / 不透明度滑块） | 二级菜单 ④：声音控制（远程声音开关 · 独立远控音量滑块 · 严禁修改系统音量） |
| :---: | :---: |
| <img src="docs/screenshots/pc-viewer-sub-window.png" alt="控制中心二级菜单-窗口与小窗不透明度" width="460"/> | <img src="docs/screenshots/pc-viewer-sub-sound.png" alt="控制中心二级菜单-声音与独立增益调节" width="460"/> |

| 二级菜单 ⑤：安全与隐私防窥（结束自动锁屏 · 被控端静音运行 · WDA 防窥模式） | 二级菜单 ⑥：外设与鼠标模式（系统快捷键 · 双向剪贴板 · 隐藏被控端鼠标 · 3D游戏视角锁） |
| :---: | :---: |
| <img src="docs/screenshots/pc-viewer-sub-security.png" alt="控制中心二级菜单-安全与隐私防窥" width="460"/> | <img src="docs/screenshots/pc-viewer-sub-peripherals.png" alt="控制中心二级菜单-外设与鼠标模式" width="460"/> |

| 二级菜单 ⑦：工具快捷组合键（Ctrl+Alt+Del / 任务管理器 / Win+D / 防卡键 / 刷新关键帧） | 二级菜单 ⑧：更多与诊断日志（右下角网络状态浮窗 · 全屏自动隐藏顶栏 · 远控诊断日志） |
| :---: | :---: |
| <img src="docs/screenshots/pc-viewer-sub-tools.png" alt="控制中心二级菜单-工具快捷组合键" width="460"/> | <img src="docs/screenshots/pc-viewer-sub-more.png" alt="控制中心二级菜单-更多与远控诊断日志" width="460"/> |

</div>

---

### 4. PC 端完整 4 大设置标签页

<div align="center">

| 常规设置（Windows SYSTEM 系统服务 · 锁屏前即上线 · 文件下载目录） | 安全设置（6 位连接密码 · 免密一键直连 · 锁屏自动解锁 · 临时协助码） |
| :---: | :---: |
| <img src="docs/screenshots/pc-settings-general.png" alt="PC常规设置与系统服务" width="460"/> | <img src="docs/screenshots/pc-settings-security.png" alt="PC安全与锁屏自动解锁设置" width="460"/> |

| 画面与性能（GPU 零拷贝 4K 120/144fps · WASAPI 48kHz · 多屏与虚拟副屏探测） | 网络设置（纯局域网三通道直连 · 留空可选自建服务器配置卡） |
| :---: | :---: |
| <img src="docs/screenshots/pc-settings-perf.png" alt="PC画面与性能设置" width="460"/> | <img src="docs/screenshots/pc-settings-network.png" alt="PC网络与自建服务器设置" width="460"/> |

</div>

---

## 💎 Android 移动端：Glisse 液态玻璃动效与光学交互设计

LanDesk 移动端借鉴 [Glisse](https://glisse.kelvinzhang.com/) 与 Apple 液态玻璃光学语言，在 Android 13+ 上基于原生 **GPU AGSL `RuntimeShader`** 实现了**零马赛克、高帧率实时折射液态玻璃**：

- **13-Tap 双环高斯模糊 + 双线性采样**：显式启用 `BitmapShader.FILTER_MODE_LINEAR` 并配合 640p Choreographer VSync 同步采样，彻底消除 Android AGSL 常见的块状马赛克锯齿。
- **球面弯月折射 + RGB 色散 + 双层高光边**：边缘依据解析圆角 SDF 计算内收折射与微弱三原色色散，左上主光 + 右下反光勾勒立体水晶轮廓。
- **WCAG 4.5:1 壁纸自适应墨色**：实时采样玻璃背后的电脑画面亮度与纹理，亮色背景自动切换通透浅色玻璃 + 深色图标，暗色画面自动切换流光深色玻璃 + 纯白图标。
- **非对称人体工学布局**：左侧快捷键胶囊自动避让前置挖孔；呼出输入法/键盘时两侧液态玻璃自动优雅隐藏，收起键盘后自动弹回。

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

### 2. 横屏实时远控 · 操作抽屉 · 三标签键盘 · 虚拟 Xbox 360 手柄

<div align="center">

| 4K / 2K 120fps 实时远控 + Glisse 双侧液态玻璃快捷栏 | 旗舰侧滑操作抽屉（操控方式 / 画质帧率 / 匹配手机屏幕 / 帧率优先 / 防窥 / 手柄） |
| :---: | :---: |
| <img src="docs/screenshots/android-remote-desktop.png" alt="Android 横屏实时远控与双侧液态玻璃" width="430"/> | <img src="docs/screenshots/android-remote-drawer.png" alt="Android 侧滑操作抽屉" width="430"/> |

| 三标签电脑键盘（呼出时双侧玻璃栏智能自动隐藏、零遮挡） | 内置半透明虚拟 Xbox 360 手柄（联动 PC 端 ViGEmBus 原生映射） |
| :---: | :---: |
| <img src="docs/screenshots/android-remote-keyboard.png" alt="Android 三标签电脑键盘面板" width="430"/> | <img src="docs/screenshots/android-remote-gamepad.png" alt="Android 虚拟 Xbox 360 手柄覆盖层" width="430"/> |

</div>

### 3. 平板横屏原生适配（如 Xiaomi Pad / 大屏平板）

<div align="center">

<img src="docs/screenshots/android-tablet-home.png" alt="Android 平板横屏自适应界面" width="760"/>

</div>

---

## 🚀 v6.3.0 核心性能与架构亮点

| 模块 | 核心特性 |
|---|---|
| **4K/2K 120~144fps 零拷贝视频管线** | DXGI Desktop Duplication + **3D Shader GPU NV12 转换** + **AMD Native AMF / NVIDIA NVENC / Intel QSV** 硬件编码，双线程异步采集与排水；v6.3.0 新增 **30s 长 GOP 去关键帧尖刺**、**零浪费 NV12 帧缓存**、**队列忙碌自动跳过重复 4K 帧（防 VCN 拥堵）**、**手机端 90% 周期 VSync 防吞帧节拍** 与 **「匹配手机屏幕」同步对齐手机物理分辨率编码**。 |
| **1:1 复刻 UU 远程 PC 互控体验** | 完整支持 **PC ↔ PC 互控**（D3D11 + Media Foundation 硬件解码），复刻 UU 远程浅灰浏览器顶栏、控制中心全部 8 组二级级联菜单、一键全屏自动收起顶栏、默认隐藏被控端鼠标（仅显示本机光标）以及内置完整远控诊断日志。 |
| **低延迟音频（严禁修改系统音量）** | 48kHz 立体声 WASAPI 回环采集 + 10ms 低延迟音频包，全程绝不改动 Windows 系统主音量；支持虚拟音频隔离与「被控端静音运行（仅手机/控制端出声）」。 |
| **系统级权限与锁屏自动解锁** | 内置 Windows SYSTEM 后台服务（`LanDeskService`），**电脑重启到达锁屏界面前即自动上线**，支持 DPAPI 加密保存锁屏凭据自动解锁、操控任务管理器与 UAC 弹窗。 |
| **帧率优先 / 画质优先双策略** | 120/144fps 开启「帧率优先」自动保底 100fps（90fps 保底 80fps），并在性能日志握手包内置主机端实际编码器、全部物理显卡及后台录屏/即时回放（如 `AMDRSServ` / OBS）占用诊断遥测。 |
| **纯局域网开箱即用 + 可选自建公网** | 默认纯局域网零外部依赖（UDP 广播 `21119` + 组播 `239.255.211.19` + `/24` TCP `21118` 三通道自动发现，自动旁路 Clash/VPN TUN 虚拟网卡）；内置完整 STUN + UDP P2P 打洞与自建 OTA 接口（开源版默认留空，按需填写即可）。 |

---

## 🏗️ 系统架构

```mermaid
flowchart LR
    subgraph PC_HOST["Windows PC 被控端 / 互控控制端 (.NET 8 WPF + Core)"]
        CAP["DXGI 桌面复制 + 3D Shader NV12"] --> ENC["GPU 零拷贝编码 (AMF / NVENC / QSV)"]
        ENC --> SRV["RemoteHostServer (TCP 21118)"]
        VIEW["PC 互控窗口 (UU远程 1:1 UI + D3D11硬解)"]
        INJ["Win32 SendInput + ViGEmBus Xbox 360"]
        SRV --> INJ
    end

    subgraph NET["局域网直连（默认） / 可选自建服务器"]
        LAN["物理局域网极速直连 (TCP 21118 · 1~3ms)"]
        OPT["可选自定义信令 / 中继 / OTA (默认留空)"]
    end

    subgraph ANDROID["Android 控制端 (Kotlin + AGSL)"]
        CLI["RemoteSessionClient"] --> DEC["MediaCodec 硬件解码 + 90% VSync 节拍"]
        DEC --> UI["Glisse 液态玻璃 UI + 触控 / 键盘 / 虚拟手柄"]
    end

    SRV <--> LAN
    LAN <--> CLI
    LAN <--> VIEW
    SRV -. "可选配置" .-> OPT
    CLI -. "可选配置" .-> OPT
```

---

## ⚡ 快速开始与从源码构建

### 环境要求
- **PC 端**：Windows 10 / 11 (x64)、[.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0)、可选 [Inno Setup 6](https://jrsoftware.org/isinfo.php)
- **Android 端**：JDK 17+、Android SDK (compileSdk 35)

### 一键编译
```powershell
# 1. 编译并验证 Windows PC 端（含无头 WPF XAML 启动自检）
dotnet build .\pc-host\LanDesk.Host\LanDesk.Host.csproj -c Release
.\pc-host\LanDesk.Host\bin\Release\net8.0-windows\LanDeskHost.exe --verify-xaml

# 2. 运行 Android 单元测试并构建 Release APK
cd .\android-client
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

---

## 📄 开源协议与声明

- 本项目基于 [MIT License](LICENSE) 开源。
- 本项目为个人学习与开源局域网远程桌面实践项目，界面交互视觉参考网易 UU 远程设计风格独立使用 WPF / Kotlin 从零实现，未包含任何第三方闭源组件或私有服务地址。
