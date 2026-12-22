package io.github.gcbond.openhc.relay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.RelayPreferences

/**
 * 车机瘦客户端（接收端）界面。交互对齐原生车机投屏：
 * - 收到画面 → 全屏显示画面（隐藏控制层，不黑屏）；
 * - 投屏中按返回 → 显示「停止 / 回到投屏画面」控制层（不直接退出）；
 * - 控制层再按返回 / 点停止 → 断开并回到「接收等待页」；
 * - 还没收到画面时，显示“等待投屏输入…”+停止（也不黑屏）。
 */
class RelayClientActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var view: SurfaceView
    private lateinit var overlay: LinearLayout
    private lateinit var overlayText: TextView
    private lateinit var resumeBtn: Button
    private lateinit var decoder: VideoDecoder
    private lateinit var client: RelayClient
    /** 按渠道（RelayProtocol.ROUTE_*）各一个播放器：媒体/导航/通话/提示/铃声分开出声，音量档各走各的。 */
    private val players = HashMap<Int, AudioPlayer>()
    private val codecByRoute = HashMap<Int, Int>()
    private var prepared = false
    private var videoW = 0
    private var videoH = 0
    private var startedHost: String? = null
    private var showingFrame = false
    private var userWantsControl = false

    /** 中转端停止/断开时由 MainActivity 广播过来，让本页立刻退出（兜底：STOP 控制帧可能因连接关闭丢失）。 */
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_RELAY_STOPPED -> finish()
                ACTION_RELAY_HOME -> goReceiverHome()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        val prefs = RelayPreferences(this)

        val root = FrameLayout(this)
        view = SurfaceView(this)
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF0121318.toInt())
            setPadding(48, 48, 48, 48)
        }
        overlayText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            text = "等待投屏输入…"
        }
        overlay.addView(overlayText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        resumeBtn = Button(this).apply {
            text = "回到投屏画面"
            visibility = View.GONE
            setOnClickListener { userWantsControl = false; showFrameInternal() }
        }
        val stopBtn = Button(this).apply {
            text = "停止"
            setOnClickListener { stopAndExit() }
        }
        btnRow.addView(resumeBtn)
        btnRow.addView(stopBtn)
        overlay.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = 24; gravity = Gravity.CENTER_HORIZONTAL
        })
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        registerReceiver(stopReceiver, IntentFilter().apply {
            addAction(ACTION_RELAY_STOPPED)
            addAction(ACTION_RELAY_HOME)
        })

        decoder = VideoDecoder(object : VideoDecoder.Listener {
            override fun onVideoSizeChanged(width: Int, height: Int) {
                main.post {
                    videoW = width; videoH = height
                    if (width > 0 && height > 0) {
                        fitVideo(width, height)
                        if (!userWantsControl) showFrameInternal()
                    }
                }
            }
            override fun onDecoderUnavailable(detail: String) {
                main.post { overlayText.text = "解码不可用：$detail" }
            }
        })
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = decoder.setSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = decoder.setSurface(holder.surface)
            override fun surfaceDestroyed(holder: SurfaceHolder) = decoder.setSurface(null)
        })
        view.setOnTouchListener { _, e -> handleTouch(e); true }

        val host = intent.getStringExtra("relay_ip") ?: prefs.serverIp
        startClient(host.ifEmpty { "192.168.43.1" })
    }

    /** 按视频原始比例铺满屏幕（center-crop：放大到填满，超出部分裁掉，不变形、不留黑边）。 */
    private fun fitVideo(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0) return
        val dm = resources.displayMetrics
        val scale = maxOf(dm.widthPixels.toFloat() / vw, dm.heightPixels.toFloat() / vh)
        val w = (vw * scale).toInt().coerceAtLeast(1)
        val h = (vh * scale).toInt().coerceAtLeast(1)
        view.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    /** 有画面：隐藏控制层，显示全屏画面。 */
    private fun showFrameInternal() {
        showingFrame = true
        overlay.visibility = View.GONE
    }

    /** 投屏中按返回：显示「停止 / 回到投屏画面」控制层。 */
    private fun showControl() {
        showingFrame = false
        overlay.visibility = View.VISIBLE
        overlayText.text = "投屏中"
        resumeBtn.visibility = View.VISIBLE
    }

    private fun stopAndExit() {
        if (::client.isInitialized) client.stopRemoteAndClose()
        finish()
    }

    /** 中转端点了「车机」图标：接收端回到本机桌面，并让中转端重启一次投屏（手机暂停后只能靠重新连接恢复画面）。 */
    private fun goReceiverHome() {
        sendBroadcast(Intent(ACTION_RELAY_PAUSED).setPackage(packageName))
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            moveTaskToBack(true)
        }
        finish()
    }

    @Suppress("DEPRECATION")
    override fun onResume() {
        super.onResume()
        // 从桌面回来时重新铺满：沉浸式标记在退后台后会丢，否则上下露出系统栏。
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    private fun startClient(host: String) {
        if (host.isEmpty()) return
        if (startedHost == host && ::client.isInitialized) return
        if (::client.isInitialized) client.close()
        startedHost = host
        val port = RelayPreferences(this).port
        main.post { overlayText.text = "已连接中转设备 $host，等待投屏输入…" }
        client = RelayClient(
            host, port,
            onVideo = { bytes, ptsUs ->
                if (!prepared) { decoder.prepare(1920, 1080, 60); prepared = true }
                decoder.queueAccessUnit(bytes, 0, bytes.size, ptsUs)
                if (!userWantsControl && !showingFrame) main.post { showFrameInternal() } // 用户主动看控制页时不被帧打断
            },
            onAudioConfig = { route, codec, sr, ch, _ ->
                players.remove(route)?.close()
                val enc = if (codec == 1) AudioPlayer.Encoding.AAC else AudioPlayer.Encoding.PCM_16
                // 网络音频到达抖动大：不用本地低延迟小缓冲，改成大缓冲吸收抖动（否则 40ms 音轨一抖就放空卡顿）。
                val base = AudioPreferences(this).playbackTuning()
                val tuning = AudioTuning(
                    startMillis = base.startMillis,
                    targetMillis = base.targetMillis,
                    maxMillis = base.maxMillis,
                    trimHoldMillis = base.trimHoldMillis,
                    trimSpacingMillis = base.trimSpacingMillis,
                    trimStepMillis = base.trimStepMillis,
                    startWindowMillis = base.startWindowMillis,
                    trackMillis = RELAY_AUDIO_TRACK_MILLIS,
                    extraDelayMillis = base.extraDelayMillis,
                    cushionMillis = RELAY_AUDIO_CUSHION_MILLIS,
                    lowLatency = false,
                    mediaStream = base.mediaStream,
                    navigationStream = base.navigationStream,
                )
                players[route] = AudioPlayer(
                    AudioPlayer.Format(sr, ch.coerceIn(1, 2), enc),
                    tuning = tuning,
                    usage = usageOfRoute(route),
                )
                codecByRoute[route] = codec
                Log.i(TAG, "建立渠道播放器：${RelayProtocol.routeFromCode(route).label}，${sr}Hz/${ch}声道/$enc")
            },
            onAudio = { route, bytes, _ ->
                val p = players[route]
                if (p != null) {
                    if (codecByRoute[route] == 1) p.queueAac(bytes, 0, bytes.size) else p.queuePcm(bytes, 0, bytes.size, false)
                }
            },
            onRemoteControl = { cmd ->
                when (cmd) {
                    // 中转端点了停止：退出投屏、回到接收首页，不卡在最后一帧。
                    RelayProtocol.CMD_REMOTE_STOP -> main.post { finish() }
                    // 中转端点了「车机」图标：接收端回到本机桌面，连接保持。
                    RelayProtocol.CMD_REMOTE_HOME -> main.post { goReceiverHome() }
                }
            },
            log = { Log.i(TAG, it) },
        )
        client.start()
    }

    private fun handleTouch(e: MotionEvent) {
        if (!::client.isInitialized || videoW <= 0 || videoH <= 0 || view.width <= 0 || view.height <= 0) return
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> HiSightInput.Touch.Action.DOWN
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> HiSightInput.Touch.Action.UP
            else -> HiSightInput.Touch.Action.MOVE
        }
        val x = (e.x / view.width * videoW).toInt().coerceIn(0, videoW - 1)
        val y = (e.y / view.height * videoH).toInt().coerceIn(0, videoH - 1)
        client.sendInput(HiSightInput.Touch(action, listOf(HiSightInput.Point(0, x, y)), videoW, videoH))
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(stopReceiver) } catch (_: IllegalArgumentException) {}
        if (::client.isInitialized) client.close()
        decoder.close()
        for (p in players.values) p.close()
        players.clear()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 画面中 → 显示控制层（不退出）；控制层/等待中 → 停止并回到接收等待页。
        if (showingFrame) { userWantsControl = true; showControl() } else stopAndExit()
    }

    /** 渠道 → 音轨用途：决定播放器按哪一档音量/输出路径出声（与普通车机模式一致）。 */
    private fun usageOfRoute(route: Int): AudioUsage = when (route) {
        RelayProtocol.ROUTE_NAVIGATION -> AudioUsage.NAVIGATION
        RelayProtocol.ROUTE_VOICE -> AudioUsage.ASSISTANT
        RelayProtocol.ROUTE_CALL -> AudioUsage.CALL
        RelayProtocol.ROUTE_RINGTONE -> AudioUsage.RINGTONE
        else -> AudioUsage.MEDIA
    }

    companion object {
        const val TAG = "OpenHC-RelayClient"

        /** 中转端停止/断开时发给接收端投屏页的广播，让它在 STOP 帧丢失时也能退出。 */
        const val ACTION_RELAY_STOPPED = "io.github.gcbond.openhc.relay.RELAY_STOPPED"

        /** 点「车机」图标时发给接收端投屏页的广播：回设备桌面。 */
        const val ACTION_RELAY_HOME = "io.github.gcbond.openhc.relay.RELAY_HOME"

        /** 点「车机」回桌面：通知主界面标记投屏已暂停，等回前台时再重启投屏恢复画面。 */
        const val ACTION_RELAY_PAUSED = "io.github.gcbond.openhc.relay.RELAY_PAUSED"

        /** 网络中转多垫一点，抗抖动不放空（同普通模式无线垫底）。 */
        const val RELAY_AUDIO_CUSHION_MILLIS = 300

        /** 网络音频的 AudioTrack 自身缓冲：比本地低延迟的 40ms 大，吸收到达抖动。 */
        const val RELAY_AUDIO_TRACK_MILLIS = 160
    }
}