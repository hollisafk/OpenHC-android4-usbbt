# 衍生版速查

本仓库为 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) `android4-support` 分支（基线 `0.3.2-android4`）的衍生版，GPL-3.0。

- 参考来源与主要修改点：见仓库根目录 [FORK_NOTES.md](../FORK_NOTES.md)
- 外置蓝牙：CSR8510 A10 dongle，应用层自建 HCI / L2CAP / RFCOMM / SDP
- 扫码直连：不误开热点；横屏：地图卡片可拖动、双指缩放

## 构建

```sh
# local.properties 需指定 SDK、openhc.identity.dir、openhc.signing
JAVA_HOME="<JDK 17>" ./gradlew.bat :app:assembleRelease --offline -I aliyun-mirror.init.gradle
```

只构建 `:app:assembleRelease`；全量 `assembleDebug` 会因 `:tools:btprobe` 缺离线依赖失败。

## 安装提示

- 开发签名 `CN=OpenHC Dev`，不能覆盖官方版，需先卸载
- 装包后首次拉起外置蓝牙可能需重启应用两次
- 直连模式请用「开始连接」（扫码），「快速连接」走主动回连
