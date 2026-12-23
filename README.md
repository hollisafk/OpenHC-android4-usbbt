# OpenHC（android4-support 外置 USB 蓝牙衍生版）

**OpenHC 是运行在安卓车机上的开源 HiCar 接收端。** 华为 / 荣耀手机可通过 USB 有线或无线方式连接车机并投屏。

> **归档说明**：本仓库的外置 USB 蓝牙版已合并进上游 [LinkeZhang/OpenHC `android4-support` 分支](https://github.com/LinkeZhang/OpenHC/tree/android4-support)。后续更新请以上游为准；如无意外，**本仓库不再更新**，仅保留源码与已发布的 Release 供归档查阅。
>
> 本项目衍生自 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) 的 `android4-support` 分支，基线为 `0.3.9-android4`。本仓库在上游基础上增加外置 USB 蓝牙支持、扫码直连、中转模式、Wi-Fi Direct 直连自愈与横屏地图手势修复等改动。完整修改与验证记录见 [FORK_NOTES.md](FORK_NOTES.md)。本项目采用 GPL-3.0 许可证。
>
> 本项目不是华为或任何车企的官方产品，HiCar 为华为技术有限公司商标。仅供学习与研究使用。

[下载本仓库版本](https://github.com/hollisafk/OpenHC-android4-usbbt/releases/latest) · [更新记录](CHANGELOG.md) · [报告问题](https://github.com/hollisafk/OpenHC-android4-usbbt/issues)

## 版本与主要改动

本仓库是适配安卓 4.1 起车机的独立分支（`minSdk 16`），不是上游主线的安卓 6.0 版本。当前已同步上游 `0.3.9-android4`（用户态 TCP 协议栈、通话音频、音量键、通道号失效清理、中转模式等），并保留衍生版对旧车机和外置蓝牙的适配。相较于上游 `android4-support` 基线，主要改动如下（现已合并回上游）：

- **无线连接支持外置 USB 蓝牙**：针对 CSR8510 A10 适配器，在应用层实现 USB HCI、L2CAP、RFCOMM 和 SDP 协议栈，可作为车机内置蓝牙之外的无线连接方案。
- **支持中转与接收模式**：一台设备可作为中转端连接 HiCar 手机并通过局域网转发画面、声音与触摸，另一台设备可作为接收端显示画面。中转端和接收端支持局域网内自动发现、分辨率参数协商和远程停止 / 回桌面。
- **改善 Wi-Fi Direct 直连**：建组前检测 Wi-Fi 射频，遇到 BUSY / ERROR 时拆除残留组并重试；记住成功频率，下次优先尝试，降低安卓低版本车机扫码直连失败的概率。
- **改善无线连接流程**：扫码直连时不再错误预开车机热点；扫码连接与快速回连采用各自对应的广播策略。
- **修复横屏地图卡片手势**：满足横屏条件时，HiCar 首页地图卡片支持单指拖动和双指缩放。
- **其他稳定性修复**：包括 USB 蓝牙控制器探活、HCI 回执处理、设置页布局、WiFi 直连组建组自愈（主动开 WiFi / 清残留组重试 / 记住成功频率），以及 Android 14+ 动态广播导出标志与边到边安全区适配。完整修改与验证记录见 [FORK_NOTES.md](FORK_NOTES.md)。

## 适用范围与连接方式

应用安装在**安卓车机**上，不需要 root、ADB、系统签名、车机自带 HiCar、账号或云端服务；车机需要允许安装 APK。手机需为支持 HiCar 的华为或荣耀手机。

- **有线连接**：使用 USB 数据线连接手机和车机。手机需关闭「USB 调试」。
- **无线连接**：使用车机 Wi-Fi 热点或无线直连，首次通过二维码配对；成功连接过的手机可按设置自动回连。
- **外置 USB 蓝牙**：目前重点适配 CSR8510 A10。将适配器接入车机 USB 主机接口，并在系统弹出的 USB 授权提示中允许 OpenHC 访问。蓝牙适配器用于无线连接；**首次使用外置蓝牙前，请先在手机的系统蓝牙设置中手动与外置蓝牙适配器配对。**完成配对后，再使用应用扫码连接。

> 安卓 4.4 及更早版本的车机，其系统蓝牙可能不允许第三方应用创建 RFCOMM 服务端。外置 USB 蓝牙方案用于绕开部分内置蓝牙限制，但其兼容性取决于车机、USB 接口和适配器。

## 开始使用

1. 从[本仓库的 Releases](https://github.com/hollisafk/OpenHC-android4-usbbt/releases/latest)下载并安装 APK。此版本使用开发签名 `CN=OpenHC Dev`，不能直接覆盖安装签名不同的上游版本；如需切换，请先卸载旧版本。
2. 使用有线连接时，在首页点击「开始」，再连接手机并按提示完成首次配对。
3. 使用无线扫码连接时，在首页点击「开始连接」并扫描车机显示的二维码。若使用外置 USB 蓝牙，请先在手机系统蓝牙设置中手动配对外置蓝牙适配器，再连接适配器并允许 OpenHC 的 USB 访问。
4. 「快速连接」用于主动回连已配对手机，不等同于首次扫码连接。

外置蓝牙控制器首次初始化可能未能及时就绪；若连接失败，可退出并重新打开应用后再试。

## 功能

- 投屏画面支持全屏、清晰度选择和多指触摸；地图卡片支持双指缩放。
- 音乐与导航播报可分别设置车机音频声道。
- 支持方向盘上一首、下一首和播放 / 暂停按键。
- 支持首次配对后免码回连、自动连接手机，以及无线连接结束后恢复车机 Wi-Fi 等选项。

## 已知限制与验证范围

- 本项目目前主要在一台比亚迪安卓车机和一部纯血鸿蒙华为手机上开发、测试；不能据此保证其他车机、手机或蓝牙适配器均可用。
- 外置 USB 蓝牙当前以 CSR8510 A10 为适配目标，不代表任意 USB 蓝牙棒都受支持。USB 主机能力、适配器固件和系统授权都会影响结果。
- 使用过车机自带 HiCar 或类似应用的手机，首次连接失败时，可先在手机 HiCar 设置中删除旧车机记录，再重新扫码配对。
- 无线连接时车机热点可能使车机自身 Wi-Fi 暂时断开；连接结束后，部分系统需要手动重新开启 Wi-Fi，或启用应用内相应恢复选项。
- 通话和车机麦克风功能尚未完成全面验证。

## 报告问题

由于本仓库已停止更新，后续问题与建议请提交到[上游 Issues](https://github.com/LinkeZhang/OpenHC/issues)，并说明车机型号与 Android 版本、手机型号与系统版本、连接方式（有线 / 无线 / 外置蓝牙），附上复现步骤和相关日志（可使用 ADB 的 `logcat` 获取）。

## 从源码构建

需要 JDK 17 和 Android SDK 36：

```sh
./gradlew check assembleDebug
```

安装包位于 `app/build/outputs/apk/debug/`。构建还需要本机的 Android SDK、身份资产和签名配置；身份资产格式见 [`docs/identity.example.json`](docs/identity.example.json)，签名配置见 [`signing.properties`](signing.properties) 与相关构建说明。

更多实现说明见 [架构文档](docs/ARCHITECTURE.md)。

## 许可证与致谢

本项目采用 [GPL-3.0-only](LICENSE)。HiCar 是华为技术有限公司的商标；本项目与华为及任何车企无关，未获得其授权或认可，按现状提供，使用风险自负。

- 感谢 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) 与 GGBondLab 的上游工作。
- 感谢 [DiPlay](https://github.com/shihabal3amri/DiPlay) 的开源分享。
- 配对认证部分移植自 OpenHarmony `security_device_auth`；第三方组件许可见[第三方声明](docs/THIRD_PARTY_NOTICES.md)。
