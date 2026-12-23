# 衍生版修改说明

## 参考来源与许可

- **上游**：[LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) `android4-support` 分支
- **基线**：`0.3.9-android4`（上游 `280e052`，2026-12-22；此前已于 2026-12-15 同步至 `0.3.8-android4`）
- **许可**：GPL-3.0，沿用上游 `LICENSE`。本文件仅记录相对基线的修改，不替代上游文档。

本仓库不是官方发行版。所有协议行为参照上游源码以及 CarUp 逆向结果推断，仅供学习研究。

### 上游 0.3.9 中转模式同步说明（2026-12-22）

本次合入上游中转模式（relay），保留衍生版已有的外置 USB 蓝牙、扫码直连和横屏地图修复：

- 设置页新增车机、中转、接收三种运行模式。
- 中转端通过 `39100/39101` 向接收端转发视频和音频，通过发现端口 `39199` 扫描局域网接收端。
- 接收端回传触摸输入，并支持远程停止投屏和回桌面。
- 接收端可向中转端协商分辨率、帧率、清晰度、DPI 和 density。
- 衍生版修复了 Wi-Fi Direct 建组失败：建组前唤醒射频、`BUSY/ERROR` 时拆组重试、记住成功频率。

### 上游 0.3.3 → 0.3.8 同步说明（2026-12-15）

本次同步合入上游 8 个版本（106 文件、约 9000 行）：用户态 TCP 协议栈、通话音频（虚拟 Modem）、
音量键与语音助手音量档、自动连接四选一、通道号失效清理、软解帧率上限、崩溃处理与诊断日志开关。

合并时保留的本仓库定制：

- 外置 USB 蓝牙全套（`platform/usbbt`、`app/usb`、外置 Dongle 广播、强制加密链路）
- 扫码不发广播、快速回连发广播（外置 Dongle 上手机不配合被拨，必须靠广播唤醒）
- WiFi 直连组不误开热点（`keepHotspotWarm`）
- 横屏地图卡片手势（`LANDSCAPE_MAP_CARD_MIN_INCHES`）
- 扫码等待时车机主动拨号握手超时 → 回到扫码监听（移植到上游新会话机制上）

上游把日志从 `Log` 统一迁到 `AppLog`，本仓库残留调用已一并迁移；单元测试 app 241 + platform 446 + core:session 140 全绿。

## 主要修改点

### 1. 外置 USB 蓝牙（CSR8510 A10）

车机内置蓝牙能力受限，本衍生版在应用层实现了一套独立协议栈，直接驱动 USB dongle：

- `platform/src/main/kotlin/io/github/gcbond/openhc/platform/usbbt/`
  - `UsbBtDongle` / `UsbHciTransport`：USB 端点读写与 HCI 传输
  - `UsbBtController`：控制器初始化、扫描策略、链路密钥、加密
  - `L2capLayer` / `RfcommLayer` / `SdpClient` / `SdpServer`：自建 L2CAP、RFCOMM、SDP
  - `AttGattServer`：快速连接广播用的 GATT 服务
- `app/src/main/kotlin/io/github/gcbond/openhc/usb/`：外置蓝牙引导、链路密钥持久化

关键行为：

- 手机主动连入时，控制器 `LINK_KEY_REQUEST` 回 Negative Reply，触发 SSP 重新配对（Just Works），保存 Combination Key。
- 车机主动拨手机前必须开链路加密，否则手机不回 RFCOMM UA。
- SDP 动态查询手机侧 FE35 通道；控制通道与认证子通道复用同一条 L2CAP / RFCOMM mux，以不同 DLCI 承载。
- 两端都要发 MSC 命令与响应，否则 AOSP 端口只入队不发数据。
- `awaitControllerReady()` 先用 `READ_BD_ADDR` 探活，规避固件回执迟到导致的初始化失败。

### 2. 扫码直连不误开热点

上游 `syncHotspotStandby()` 只排除了「车机自带热点」，漏了「WiFi 直连组」，导致选择「扫码连接（直连）」时仍然预开本地热点；
开热点会停掉车机 WiFi，直连组反而建不起来。

- 判定抽成纯函数 `WirelessNetworkPlan.keepHotspotWarm(...)`，明确排除 `directGroup`
- 新增 `WirelessHotspotStandbyTest.kt`（6 个用例）

### 3. 横屏地图卡片手势

HiCar 按「声明画布宽度 ÷ 声明 DPI」计算车机屏幕物理宽度，决定首页地图卡片能否直接操作：

| 物理宽度 | HiCar 行为 |
| --- | --- |
| < 5.6 英寸 | 只显示卡片桌面 |
| 5.6～7.5 英寸 | 地图卡片内不能操作，点击直接跳地图应用 |
| > 7.5 英寸 | 地图卡片内可拖动、双指缩放 |

车机横屏时声明 `1440x720 dpi 293`，物理宽度仅 4.9 英寸，落入「点击跳转」档。

- `DisplayPlan.kt` 新增 `LANDSCAPE_MAP_CARD_MIN_INCHES = 7.6`：仅在**车机屏幕与画布都横屏**时把声明 DPI 压到 `width / 7.6`
  （本机 1440 → 189，物理宽度 7.62 英寸）
- 竖屏画布不动；只是把分辨率设成横屏、屏幕仍竖着的情况也不动（避免字被缩得看不清）
- 新增 `DisplayPlanTest.kt` 4 个用例

### 4. 其他修复与工程整理

- 广播策略：扫码「开始连接」不发广播，只有快速连接（`Kind.RECONNECT`）发广播
- `scan enable` 永不写 0：关闭可发现时保留 page scan（否则手机经典连接 `Page Timeout`）
- 控制器按 opcode 的 FIFO waiter / orphan 记账，处理迟到 HCI 回执
- 设置页纵向布局误用横向 weight 导致大片空白，已修正
- `SocketRunner.close()` 恢复 `terminated.countDown()` 守卫，避免僵死 attempt
- 清理临时探测代码、每次拨号 fork `getprop` 的 DLCI 开关、重复 SDP API
- 签名配置外置到 `local.properties` 指向的本机目录；仓库内不含任何密钥

## 实车验证记录（2026-12-05）

- 扫码（直连）与快速连接两条链路均走到 `PROJECTING`，`VideoNegotiated(720x1440@59)` / `1440x720@59`
- 直连模式实测：点「开始连接」→ 建 P2P 组 `192.168.49.1`（5180 MHz / p2p0）→ 手机加入 `192.168.49.2` → 投屏
- 横屏地图卡片：100% 界面大小（dpi 293）时滑动直接跳高德地图；改成 65%（dpi 190）后卡片内可拖动；
  装上本修复包并恢复 100% 后声明 dpi 自动变 189，卡片内拖动成功

## 测试

- `:app:testDebugUnitTest`：新增的 `WirelessHotspotStandbyTest`、`DisplayPlanTest` 全绿
- `:platform:testDebugUnitTest`：375 个测试全绿
- `core:session` 有 7 个既有测试期望过时导致的失败，与本次修改无关

## 构建提示

```bash
# local.properties 示例（不入库）
sdk.dir=C\:\\Java\\Android\\android-sdk-windows
openhc.identity.dir=<本机身份资产目录>
openhc.signing=<本机 signing.properties 路径>

JAVA_HOME="C:\Program Files\Android\Android Studio\jbr" \
  ./gradlew.bat :app:assembleRelease --offline -I aliyun-mirror.init.gradle
```

只构建 `:app:assembleRelease`；全量 `assembleDebug` 会挂在 `:tools:btprobe`（缺离线依赖）。
注意本仓库签名与官方版不同，不能覆盖安装官方版。
