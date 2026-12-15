import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 OPENHC_SIGNING 或 local.properties 里的 openhc.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("OPENHC_SIGNING").orNull
        ?: localProperties.getProperty("openhc.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

// 连接参数（openhc-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 OPENHC_IDENTITY_DIR 优先，其次 local.properties 的 openhc.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "openhc-identity.json"
val identityDir: File? = (
    providers.environmentVariable("OPENHC_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("openhc.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

android {
    namespace = "io.github.gcbond.openhc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.gcbond.openhc"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // 这个分支是上游 0.3.0 的全套协议/音频能力 + 安卓 4.1～7.x 车机适配（minSdk 16）。
        // 主线（main）是 0.3.0-android6（minSdk 23，versionCode 400）。
        //
        // versionCode 用三位数：首位 3 = 安卓 4 分支，后两位跟主次版本号走 —— 0.3.2 就是 302。
        // 日常打包（没发 Release）这个号不变；只有正式发 GitHub Release、版本号往上走时才跟着改。
        // 0.3.2 起：「首页显示『快速连接』」做成设置项、默认开着（之前按钮一直在，没有开关），
        // 首页两个按钮照上面两张连法卡片的宽度排：宽屏并排各占一半、左右边线和中间缝隙都压在卡片上，
        // 窄屏（卡片上下排）按钮也上下排、各自满宽。
        // 0.3.3：数据口备用设置号从描述符里数出来（安卓 4.x 上 getAlternateSetting 不可用，
        // 以前写死成 0，把数据口切到没有端点的设置，bulkTransfer 一直立刻返回 -1）；
        // 用户态协议栈的断链判定补上启动宽限和持续时长，判死前先试一次把接口抢回来。
        // 0.3.3（306）：USB 写挪到独立线程（bulkTransfer 同步、原来占着协议线程，OUT 端点一忙就把
        // 读帧和保活全堵住 → 画面卡、保活判死自己断）；读缓冲改成复用（以前每帧新建 64KB）；
        // 断开时记下原因（RST / 重传耗尽 / 挥手 / TIME_WAIT）。
        // 0.3.3（305）：设置里加「记录连接日志」开关（默认开）。关掉后文件不写、logcat 也不打，
        // 协议线程上每秒几十上百条日志的开销全免；顺手把逐帧日志改成只打前 20 帧、
        // 诊断日志复用同一个输出流（以前每行 open/close 一次文件）。
        // 0.3.3（313）：HandlerThread.quitSafely 是 API 18 才有的方法，安卓 4.2.2 车机上直接调会
        // NoSuchMethodError 闪退；统一收进 PlatformCompat.quitThread（低版本退化成 quit()），
        // 补上 CarHotspot、WifiDirectGroup 两处漏掉的版本判断。
        // 0.3.3（315）：首页「快速回连」默认改成关闭（不少车机拨不通，留着容易被误点）。
        // 0.3.3（316）：文案「快速连接」→「快速回连」（拨的是上次连成功过的那台，叫回连才准）。
        // 0.3.4（317）：版本名跟主线对齐成 0.3.4-android4（这一版的内容就是 0.3.4 那一套）。
        // 0.3.4（318）：修「总是 TUN」档点「授权 VPN（必须）」不弹系统授权页（continueStart 里补上
        // VpnConsent.request）；认证失败 NotTrusted 不再被「这次插入已经用过，要拔线重插」盖住。
        // 314：设置里加「有线连接方式」三档——自动（默认，有 VPN 授权走 TUN，没有降级到用户态协议栈）/
        // 总是 TUN / 总是用户态协议栈。车机上常开代理（Clash 之类）时选「用户态协议栈」，两者不抢 VPN。
        // 0.3.5（320）：微信语音期间控制连接和数据连接在送同一份声音，两个播放器各放一遍（糊、闷、像被压住），
        // 数据连接在送时丢掉控制连接那一路（ControlAudioSupersede）；播放器放空恢复时补 flush，
        // 修「同一句话重复播好几遍 / 抢拍」。
        // 0.3.6（321）：「自动连接手机」从开关改成四选一——自动 / 车机客户端模式（默认）/ BLE 广播 / 关闭。
        // 「自动」按车机是否支持 BLE 广播分流；车机客户端模式＝应用启动/回前台就按记住的通道号拨上次那台手机；
        // 关掉正在等广播的 AUTO 会立刻收手。旧布尔键 connect_on_bluetooth 保留做迁移（开→车机客户端，关→关闭）。
        // 首页「快速回连」默认改成开。另修：GM-W（5.1 / API 22）点快速回连闪退（getAchievableFrameRatesFor 是
        // API 23 才有，抛 NoSuchMethodError 把连接线程带崩）。
        // 0.3.7（322）：打通 HiCar 虚拟 Modem 的车机侧通话音频。手机判定「车机能不能接通话音频」只看
        // 服务声明里有没有 256（virmodemmic1）和 512（virmodemspeaker1），两个都有它才把通话声音从
        // 手机本体挪到车机。车机侧补齐了三块：服务声明、虚拟 Modem 的双方向数据会话（523 应答 errorCode
        // 必须 100000）、以及音频编解码链路。
        //   下行（手机 → 车机）：UDP 每包是 `AB ‖ BE16 长度 ‖ IV16 ‖ AES-128-CTR 密文`，解开是 RTP +
        //     12 字节载荷头 + AAC-LC，复用 AudioDepacketizer 拆包，标 route=CALL 走通话音轨播放。
        //   上行（车机 → 手机）：OPTIONS 里 Codec 头写 compressedFlag（1=压缩），手机回的
        //     `AudioParameter: ...;Codec=0` 用的是另一套编号（paraValue：0=AAC、1=PCM），
        //     按 paraValue 解析才知道要发 AAC——早先当成 PCM 发裸数据，手机按 AAC 解，对方一直听不到。
        //   上行端口：车机的 UDP 是 bind 出来的监听口，手机不会先发包，所以回完 SETUP 的 200 就得开始送，
        //     目标地址取手机 SETUP 里 client_port 给的那个口，逐包指定。
        // 0.3.8（323）：三处修正。
        //   1) 通话中车机音量键不起作用：通话那一路按 USAGE_VOICE_COMMUNICATION 建音轨，系统把它算在
        //      STREAM_VOICE_CALL 上；但我们没走通话模式（不调 setMode），车机以为在放媒体，音量键只调
        //      STREAM_MUSIC。rk3399 实测：通话中按三次音量加，STREAM_MUSIC 1→3，STREAM_VOICE_CALL 一直是 1。
        //      现在通话声音在响时前台窗口把音量键接住，改成调 STREAM_VOICE_CALL。
        //   2) 语音助手回答声音偏小：低版本（安卓 7.x 及以下）原来退回 USAGE_ASSISTANCE_SONIFICATION，
        //      被系统映射成 STREAM_SYSTEM（rk3399 是 5/15，而 STREAM_MUSIC 是 11/15）。改为退回 USAGE_MEDIA，
        //      跟音乐同一个音量档；安卓 5.0 以下按 streamType 建音轨那条路径本来就走 STREAM_MUSIC，不受影响。
        //   3) 快速回连记住的通道号连上后没走通握手就被手机关掉（撞上 PBAP/MAP 这类系统服务通道）时，
        //      现在会发 RememberedChannelStale 让调用方清号，免得下次回连又先在那个错号上白撞一次。
        //   4) 不分流的手机（鸿蒙 4.2 实测）把小艺的声音混在媒体那一路里，原来「语音助手在用就压低媒体」
        //      等于把小艺自己压到三成；现在只在助手的声音另有单独一路时才压低。
        versionCode = 324
        versionName = "0.3.8-android4"
        // 方法数超过 64K，安卓 4.x 要用 MultiDex 分包（5.0 起系统自带）。
        multiDexEnabled = true
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        signingProperties?.let { props ->
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // 调试包换个包名，能和已装的正式版并存：车机上装调试包时不用先卸正式版，
            // 也就不会把正式版里配好的连接参数一起清掉。
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        release {
            // 代码压缩等协议层稳定后再开；开之前要先补齐保留规则。
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            // BouncyCastle（core:auth 用）和 jspecify 都带了这份 OSGi 清单，打包时重名；安卓用不到 OSGi 清单。
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":core:session"))
    implementation(project(":platform"))
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // Dispatchers.Main 的实现。只引 core 的话 Main 调度器是 missing，
    // launch(Dispatchers.Main) 会抛 IllegalStateException 直接闪退（安卓 5.1 上实测）。
    // 主线靠 Compose 的传递依赖带进来；本分支不用 Compose，必须显式声明。
    implementation(libs.kotlinx.coroutines.android)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    // android4-support 分支：不用 Compose（最低 API 21），界面用传统 View。
    // core-ktx 1.12.0 的 minSdk 是 14，能在安卓 4.1 上跑；activity 用系统 Activity + startActivityForResult。
    implementation("androidx.core:core-ktx:1.12.0")
    // 安卓 4.1～4.4 上支持 MultiDex 分包（72k 方法超过单 dex 上限）。5.0 起系统自带，这个库会自动跳过。
    implementation("androidx.multidex:multidex:2.0.1")

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
