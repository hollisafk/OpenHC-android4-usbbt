# OpenHC（android4-support 外置 USB 蓝牙衍生版）

**OpenHC 是运行在安卓车机上的开源 HiCar 接收端。** 华为 / 荣耀手机可通过 USB 有线或无线方式连接车机并投屏。

> 本项目衍生自 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) 的 `android4-support` 分支，基线为 `0.3.2-android4`。本仓库在上游基础上增加外置 USB 蓝牙支持，并包含扫码直连、横屏地图手势等修复。项目按 GPL-3.0 发布；来源与修改详情见 [FORK_NOTES.md](FORK_NOTES.md)。感谢上游作者 LinkeZhang 和 GGBondLab。
>
> 本项目不是华为或任何车企的官方产品，HiCar 为华为技术有限公司商标。仅供学习与研究使用。

[下载本仓库版本](https://github.com/hollisafk/OpenHC-android4-usbbt/releases/latest) · [更新记录](CHANGELOG.md) · [报告问题](https://github.com/hollisafk/OpenHC-android4-usbbt/issues) · [从源码构建](#从源码构建)

## 版本与主要改动

本仓库是适配安卓 4.1 起车机的独立分支（`minSdk 16`），不是上游主线的安卓 6.0 版本。相较于上游 `android4-support` 基线，主要改动如下：

- **无线连接支持外置 USB 蓝牙**：针对 CSR8510 A10 适配器，在应用层实现 USB HCI、L2CAP、RFCOMM 和 SDP 协议栈，可作为车机内置蓝牙之外的无线连接方案。当前不是对所有 USB 蓝牙适配器的通用支持。
- **改善无线连接流程**：扫码直连时不再错误预开车机热点；扫码连接与快速回连采用各自对应的广播策略。
- **修复横屏地图卡片手势**：满足横屏条件时，HiCar 首页地图卡片支持单指拖动和双指缩放。
- **其他稳定性修复**：包括 USB 蓝牙控制器探活、HCI 回执处理、设置页布局等。完整修改与验证记录见 [FORK_NOTES.md](FORK_NOTES.md)。

## 适用范围与连接方式

应用安装在**安卓车机**上，不需要 root、ADB、系统签名、车机自带 HiCar、账号或云端服务；车机需要允许安装 APK。手机需为支持 HiCar 的华为或荣耀手机。作者主要使用比亚迪车机和纯血鸿蒙手机测试，其他品牌和机型的兼容性未保证。

- **有线连接**：使用 USB 数据线连接手机和车机。手机需关闭「USB 调试」。
- **无线连接**：使用车机 Wi-Fi 热点或无线直连，首次通过二维码配对；成功连接过的手机可按设置自动回连。
- **外置 USB 蓝牙**：目前重点适配 CSR8510 A10。将适配器接入车机 USB 主机接口，并在系统弹出的 USB 授权提示中允许 OpenHC 访问。蓝牙适配器用于无线连接所需的蓝牙链路；投屏数据仍通过无线网络传输。不同适配器、车机 USB 供电或 Android 系统的兼容性可能不同。

> 安卓 4.4 及更早版本的车机，其系统蓝牙可能不允许第三方应用创建 RFCOMM 服务端。外置 USB 蓝牙方案用于绕开部分内置蓝牙限制，但其兼容性取决于适配器和车机环境；如无法建立无线连接，可尝试有线连接。

## 开始使用

1. 从[本仓库的 Releases](https://github.com/hollisafk/OpenHC-android4-usbbt/releases/latest)下载并安装 APK。此版本使用开发签名 `CN=OpenHC Dev`，不能直接覆盖安装签名为 `CN=LinkeZhang` 的上游版本；如需切换，请先卸载旧版本。
2. 使用有线连接时，在首页点击「开始」，再连接手机并按提示完成首次配对。
3. 使用无线扫码连接时，在首页点击「开始连接」并扫描车机显示的二维码。若使用外置 USB 蓝牙，请连接适配器并允许 USB 访问。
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

请在[本仓库 Issues](https://github.com/hollisafk/OpenHC-android4-usbbt/issues)中说明车机型号与 Android 版本、手机型号与系统版本、连接方式（有线 / 无线 / 外置蓝牙）、操作步骤，以及预期和实际结果。若可使用 ADB，也请附上相关 `logcat` 日志。

## 从源码构建

需要 JDK 17 和 Android SDK 36：

```sh
./gradlew check assembleDebug
```

安装包位于 `app/build/outputs/apk/debug/`。构建还需要本机的 Android SDK、身份资产和签名配置；身份资产格式见 [`docs/identity.example.json`](docs/identity.example.json)。请勿将 `.jks`、`signing.properties` 或身份资产提交到仓库。

更多实现说明见 [架构文档](docs/ARCHITECTURE.md)。

## 许可证与致谢

本项目采用 [GPL-3.0-only](LICENSE)。HiCar 是华为技术有限公司的商标；本项目与华为及任何车企无关，未获得其授权或认可，按现状提供，使用风险自负。

- 感谢 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) 与 GGBondLab 的上游工作。
- 感谢 [DiPlay](https://github.com/shihabal3amri/DiPlay) 的开源分享。
- 配对认证部分移植自 OpenHarmony `security_device_auth`；第三方组件许可见[第三方声明](docs/THIRD_PARTY_NOTICES.md)。
