package com.minitv.live.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.VideoSize
import com.minitv.live.App
import com.minitv.live.R
import com.minitv.live.data.Channel
import com.minitv.live.data.ChannelLine
import com.minitv.live.data.Repo
import com.minitv.live.player.PlayerEngine
import com.minitv.live.util.ProblemFeedback
import com.minitv.live.util.UiForm
import com.minitv.live.util.Sniffer
import com.minitv.live.util.StreamKind
import com.minitv.live.util.WsaHevc
import kotlin.math.roundToInt

private const val PICK_SOURCE_FILE = 1

/**
 * 唯一的界面：视频铺满全屏。
 *
 * 除了设置，没有第二个页面：
 *   ↑ / ↓   换台（等待首帧时在视频正中显示加载动画）
 *   ← / →   切换当前频道的线路
 *   OK      打开频道抽屉（列表里 OK 直接切台）
 *   空格    打开 OSD；OSD 里 ← → 选择、OK 执行、BACK 收起
 *   返回    退出应用；播放信息打开时先收信息卡
 *   其他键  一律不拦截，交给系统（音量、静音等）
 */
class PlayerActivity : Activity(), PlayerEngine.Callback {

    private lateinit var repo: Repo
    private lateinit var engine: PlayerEngine
    private lateinit var feedback: ProblemFeedback

    private lateinit var root: View
    private lateinit var surface: AspectSurfaceView
    private lateinit var zapFrame: ImageView
    private lateinit var videoLoading: ProgressBar
    private lateinit var feedbackTip: TextView
    private lateinit var osdPanel: View
    private var tvLogo: TextView? = null
    private var ivLogo: ImageView? = null
    private var tvChNum: TextView? = null
    private lateinit var tvChName: TextView
    private var tvChGroup: TextView? = null
    private lateinit var tvNow: TextView
    private lateinit var tvMeta: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvToast: TextView
    private lateinit var settingsLayer: View
    private lateinit var drawerLayer: View
    private lateinit var infoLayer: View
    private var landscapeStatus: View? = null
    private var statusHint: TextView? = null
    private var statusAction: TextView? = null
    private var bufferText: TextView? = null
    private var statusText: String? = null
    private var statusHidesVideo = false

    // 数字键换台时预览已输入的频道号。
    private lateinit var digitHud: View
    private lateinit var digitLogo: TextView
    private var ivDigitLogo: ImageView? = null
    private lateinit var digitName: TextView
    private var digitSub: TextView? = null

    private lateinit var drawer: ChannelDrawer
    private lateinit var info: PlayInfoPanel
    private lateinit var settings: SettingsPanel
    private var addSourceDialog: AddSourceDialog? = null

    private var isTv = false
    private var tvUiDensityDpi = 0
    private var isPortrait = false
    private var mobileLayer: View? = null
    private var portraitLayout: PortraitPlayerLayout? = null
    private var landscapeLayout: LandscapePlayerLayout? = null
    private var portraitSettingsScroll = 0
    private var defaultNavigationColor = Color.BLACK

    private val acts = ArrayList<View>()
    private var actIndex = 0

    private var channels: List<Channel> = emptyList()
    private var index = 0
    private var lineIndex = 0
    private val remainingLines = ArrayDeque<ChannelLine>()
    private var zapCandidate: Int? = null
    private var zapKeyAt = 0L
    private var tuneRequestedAt = 0L

    private var osdVisible = false
    private var started = false
    private var dataLoadGeneration = 0
    private var foreground = false
    private var reviewingInterruptedFeedback = false
    private var firstFrame = false
    private var currentKind: StreamKind = StreamKind.UNKNOWN

    /** 退出需连按两次返回；上一次按下的时刻，0 表示从未按过 */
    private var lastBackAt = 0L

    /** 上一次触发节目单过期检查的时间（毫秒，elapsedRealtime） */
    private var lastEpgNudge = 0L

    /** 换台定格帧：新台出画前盖在黑屏上，[hideFrozen] 时回收 */
    private var frozen: Bitmap? = null

    /** 有换台正在进行，定格帧还没到该收的时候 */
    private var zapPending = false
    private var freezeGeneration = 0

    /** surface buffer 尺寸是否已按首个频道定过（只定一次，换台不再改） */
    private var surfaceSized = false

    /** 设置是因为「没有播放源」自动弹出来的：导入成功后要自动收起来，别把画面挡着 */
    private var autoSettings = false

    private var logTick = 0

    private val main = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable { setOsd(false) }
    private val hideDigits = Runnable { digitHud.visibility = View.GONE }
    private val hideToast = Runnable { tvToast.visibility = View.GONE }
    private var channelRetryAttempts = 0
    private var pendingRetryChannelId: Long? = null
    private val channelRetry = Runnable {
        val channelId = pendingRetryChannelId ?: return@Runnable
        if (!foreground || currentChannel()?.id != channelId) {
            pendingRetryChannelId = null
            return@Runnable
        }
        pendingRetryChannelId = null
        playCurrent(preserveRetryCount = true)
    }
    private val firstFrameTimeout = Runnable {
        feedback.record { "首帧超时 频道=${currentChannel()?.num} 协议=$currentKind" }
        engine.stop()
        onError("等待首帧超时，频道可能暂时无信号。")
    }
    private val zapStart = Runnable {
        val target = zapCandidate ?: return@Runnable
        zapCandidate = null
        tuneTo(target, zapKeyAt)
    }

    /** 两次返回键之间算「连按」的最长间隔 */
    private val EXIT_DOUBLE_MS = 2000L

    /** 数字键换台：最多几位、停顿多久算输完 */
    private val DIGIT_MAX = 4
    private val DIGIT_WAIT_MS = 1200L

    private val sampleTick = object : Runnable {
        override fun run() {
            feedback.mainPulse()
            updateFeedbackTip()
            sample()
            main.postDelayed(this, 1000)
        }
    }

    private val infoTick = object : Runnable {
        override fun run() {
            if (!info.visible) return
            bindInfo()
            main.postDelayed(this, 1000)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        if (UiForm.isTv(newBase)) {
            tvUiDensityDpi = tvUiDensity(newBase)
            applyOverrideConfiguration(Configuration().apply { densityDpi = tvUiDensityDpi })
        }
    }

    private fun tvUiDensity(context: Context): Int {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val size = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = manager.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            Point().also { manager.defaultDisplay.getRealSize(it) }
        }
        val width = maxOf(size.x, size.y)
        val height = minOf(size.x, size.y)
        if (height <= 0) return context.resources.configuration.densityDpi
        // 按 800×450dp 横屏基准等比换算，让控件在不同比例的窗口内都放得下。
        val scale = minOf(width / 800f, height / 450f)
        return (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt().coerceAtLeast(1)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isTv) {
            if (tvUiDensityDpi != tvUiDensity(baseContext)) recreate()
            return
        }
        // 手机和平板旋转时只替换界面层，保留正在播放的 Surface。
        val portrait = newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
        if (isPortrait != portrait) {
            configureMobileWindow(portrait)
            bindMobileLayout(portrait)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // TV 锁定横屏并启用遥控器焦点，所有设备共用移动端响应式界面。
        isTv = UiForm.isTv(this)
        val portrait = !isTv && resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        if (isTv) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            // 竖屏用户可自由旋转到横屏看 16:9；平板横竖屏都支持。
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        configureMobileWindow(portrait)
        setContentView(R.layout.activity_player_mobile)

        root = findViewById(R.id.root)
        surface = findViewById(R.id.surfaceView)
        zapFrame = findViewById(R.id.zapFrame)
        videoLoading = findViewById(R.id.videoLoading)
        feedbackTip = findViewById(R.id.feedbackTip)
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) root.defaultFocusHighlightEnabled = false

        val app = application as App
        repo = app.repo
        feedback = app.feedback
        engine = PlayerEngine(this, repo, feedback)
        engine.callback = this
        engine.attachSurface(surface)

        defaultNavigationColor = window.navigationBarColor
        bindMobileLayout(portrait)
        surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            positionMobileDigitHud()
            portraitLayout?.positionOsd()
        }

        repo.onEpgChanged = {
            updateNowText()
            drawer.refresh()
            settings.refresh()
        }

        setStatus("正在载入频道…")
        loadData(first = true)
    }

    private fun configureMobileWindow(portrait: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = when {
                    portrait -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (portrait) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            bars.show(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isPortrait) {
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun bindMobileLayout(portrait: Boolean) {
        val oldLayer = mobileLayer
        val restoreOsd = oldLayer != null && osdVisible
        val restoreSettings = oldLayer != null && settings.visible && portraitLayout?.settingsDismissing != true &&
            landscapeLayout?.settingsDismissing != true
        val restoreInfo = oldLayer != null && info.visible && !restoreSettings && !isDismissing(infoLayer)
        val restoreDrawer = oldLayer != null && drawer.isOpen() && !restoreSettings && !isDismissing(drawerLayer)
        val restoreGroup = if (restoreDrawer) drawer.selectedGroup else null
        val restoreDigits = oldLayer != null && digitHud.visibility == View.VISIBLE && !restoreInfo
        if (oldLayer != null) {
            if (isPortrait && restoreSettings) portraitSettingsScroll = settings.scrollY
            portraitLayout?.detach()
            portraitLayout = null
            landscapeLayout?.detach()
            landscapeLayout = null
            main.removeCallbacks(infoTick)
            main.removeCallbacks(hideToast)
            hideDigitHud()
            setOsd(false, animate = false)
            settings.close()
            drawer.close()
            LogoLoader.detach(oldLayer)
            (root as ViewGroup).removeView(oldLayer)
        }

        isPortrait = portrait
        val layout = if (portrait) R.layout.player_mobile_portrait else R.layout.player_mobile_landscape
        val host = root as ViewGroup
        val layer = layoutInflater.inflate(layout, host, false)
        host.addView(layer)
        mobileLayer = layer
        bindPlayerUi(layer)
        val video = findViewById<FrameLayout>(R.id.mobileVideo)
        if (portrait) {
            portraitLayout = PortraitPlayerLayout(
                layer, video, surface, { setOsd(false) },
                { closeDrawer() }, { hideInfo() }, { closeSettings() }
            )
        } else {
            landscapeLayout = LandscapePlayerLayout(layer, surface, isTv, { closeDrawer() }, { hideInfo() }, { closeSettings() })
        }
        if (!isTv) installTouchUi()
        if (oldLayer == null) {
            updateSystemBars()
            return
        }

        renderStatus()
        currentChannel()?.let { bindChannelUi(it) }
        when {
            restoreSettings -> openSettings(if (portrait) portraitSettingsScroll else 0)
            restoreInfo -> showInfo(animate = false)
            restoreDrawer -> openDrawer(animate = false, group = restoreGroup)
            restoreOsd -> setOsd(true, animate = false)
        }
        if (restoreDigits && (!restoreDrawer || portrait) && digitBuf.isNotEmpty()) {
            val typed = digitBuf.toString()
            val no = typed.trimStart('0').ifEmpty { "0" }
            val preview = channels.firstOrNull { it.num.toString() == no }
                ?: channels.firstOrNull { it.num.toString().startsWith(no) }
            showDigitHud(typed, preview)
        }
        updateSystemBars()
    }

    private fun isDismissing(panel: View): Boolean = portraitLayout?.isDismissing(panel) == true ||
        landscapeLayout?.isDismissing(panel) == true

    private fun bindPlayerUi(layer: View) {
        osdPanel = layer.findViewById(R.id.osdPanel)
        // WSA 会把渐变遮罩合成为横贯视频的灰带。
        if (!isPortrait && WsaHevc.enabled) {
            osdPanel.setBackgroundColor(ContextCompat.getColor(this, R.color.landscape_overlay_edge))
        }
        tvLogo = layer.findViewById(R.id.tvLogo)
        ivLogo = layer.findViewById(R.id.ivLogo)
        tvChNum = layer.findViewById(R.id.tvChNum)
        tvChName = layer.findViewById(R.id.tvChName)
        tvChGroup = layer.findViewById(R.id.tvChGroup)
        tvNow = layer.findViewById(R.id.tvNow)
        tvMeta = layer.findViewById(R.id.tvMeta)
        tvStatus = layer.findViewById(R.id.tvStatus)
        tvToast = layer.findViewById(R.id.tvToast)
        landscapeStatus = layer.findViewById(R.id.landscapeStatus)
        statusHint = layer.findViewById(R.id.portraitStatusHint)
        statusAction = layer.findViewById(R.id.portraitStatusAction)
        bufferText = layer.findViewById(R.id.portraitBuffer)
        settingsLayer = layer.findViewById(R.id.settingsLayer)
        drawerLayer = layer.findViewById(R.id.drawer)
        infoLayer = layer.findViewById(R.id.infoPanel)
        // 面板拦截背景触摸，焦点留给可操作的控件。
        listOf(osdPanel, settingsLayer, drawerLayer, infoLayer).forEach { it.isFocusable = false }
        digitHud = layer.findViewById(R.id.digitHud)
        digitLogo = layer.findViewById(R.id.digitLogo)
        ivDigitLogo = layer.findViewById(R.id.ivDigitLogo)
        digitName = layer.findViewById(R.id.digitName)
        digitSub = layer.findViewById(R.id.digitSub)
        digitHud.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionMobileDigitHud() }

        acts.clear()
        acts.add(layer.findViewById(R.id.actList))
        acts.add(layer.findViewById(R.id.actFav))
        acts.add(layer.findViewById(R.id.actInfo))
        acts.add(layer.findViewById(R.id.actSettings))
        acts.forEachIndexed { i, action ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) action.defaultFocusHighlightEnabled = false
            action.setOnClickListener {
                actIndex = i
                if (i == 1) setOsd(true)
                execAct()
            }
            action.isFocusable = isTv
            if (isTv) action.isFocusableInTouchMode = true
        }
        drawer = ChannelDrawer(this, repo, drawerLayer, object : ChannelDrawer.Listener {
            override fun onPickChannel(channel: Channel) = onPick(channel)
            override fun onAddSource() = showAddSource()
        }, landscape = !isPortrait, isTv = isTv)
        info = PlayInfoPanel(layer)

        settings = SettingsPanel(
            this, repo, settingsLayer, feedback, ::startFeedback,
            onChanged = {
                // 网页配置可能在子线程改设置，重建播放器一律挪回主线程
                main.post {
                    if (foreground) engine.recreate()
                    // 渲染方式改变后立即刷新已打开的播放信息。
                    if (info.visible) bindInfo()
                }
            },
            onThemeColorChanged = ::applyThemeColor,
            onAddSource = { showAddSource() },
            onToast = { showToast(it) },
            // 网页端改了播放源：和弹窗导入走同一条重载路径
            onSourcesChanged = {
                settings.refresh()
                setStatus("正在载入频道…")
                loadData(first = false)
            },
            // 清台标缓存不要重建播放器（那会断流），只把当前台的台标位重新绑一次
            onCacheCleared = {
                currentChannel()?.let { ch ->
                    tvLogo?.let { applyChannelLogo(it, ivLogo, ch.name, ch.logo) }
                    if (info.visible) bindInfo()
                }
            },
            portrait = isPortrait,
            isTv = isTv
        )

        statusAction?.apply {
            setOnClickListener {
                if (channels.isEmpty()) openSettingsForNoSource()
                else tuneTo(index, SystemClock.elapsedRealtime(), retryCurrent = true)
            }
            isFocusable = isTv
            if (!isPortrait) {
                setBackgroundResource(R.drawable.bg_landscape_item)
                if (isTv) isFocusableInTouchMode = true
            }
        }
        applyThemeColor()
    }

    private fun applyThemeColor() {
        val theme = repo.themeColor
        val accent = theme.accent(this, isPortrait)
        videoLoading.indeterminateTintList = ColorStateList.valueOf(theme.accent(this, portrait = true))
        if (isPortrait) {
            statusAction?.backgroundTintList = ColorStateList.valueOf(accent)
            val ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 0x26))
            acts.forEach { (it.background as? RippleDrawable)?.setColor(ripple) }
        } else {
            tvChNum?.setTextColor(accent)
            digitName.setTextColor(accent)
            findViewById<TextView>(R.id.piName).setTextColor(accent)
            statusAction?.setTextColor(landscapeItemColors(this, accent))
        }
        updateActStates()
        drawer.applyThemeColor()
    }

    /**
     * 移动端触摸手势。把电视上的几个遥控器动作映射到屏幕手势，
     * 面板打开时手势层让位给面板自己的列表 / 按钮。
     */
    private fun installTouchUi() {
        val layer = mobileLayer
        TouchUi(this, object : TouchUi.Callback {
            override fun onTapToggleOsd() {
                // 轻触的语义是「回到观看态」：依次收起信息卡、抽屉，再切 OSD
                when {
                    info.visible -> hideInfo()
                    drawer.isOpen() -> closeDrawer()
                    channels.isEmpty() -> Unit
                    else -> if (osdVisible) setOsd(false) else showOsd()
                }
            }

            override fun onDoubleTapToggleDrawer() {
                if (channels.isEmpty()) return
                if (drawer.isOpen()) closeDrawer() else openDrawer()
            }

            override fun onSwipeNext() {
                if (drawer.isOpen() || info.visible || channels.isEmpty()) return
                zap(1)
            }

            override fun onSwipePrev() {
                if (drawer.isOpen() || info.visible || channels.isEmpty()) return
                zap(-1)
            }

            override fun onLongPressToggleInfo() {
                if (drawer.isOpen() || channels.isEmpty()) return
                if (info.visible) hideInfo() else showInfo()
            }
        }, blocked = {
            // 设置页是完全模态的，整页交给它自己的控件；其余面板由上面的回调按状态处理
            mobileLayer !== layer || settings.visible
        }, shortcuts = !isPortrait, verticalOnly = !isPortrait).attach(root)
    }

    // ------------------------------------------------------------ 数据

    private fun loadData(first: Boolean) {
        val generation = ++dataLoadGeneration
        val refreshSource = first && repo.autoRefreshSource
        Thread {
            val interrupted = first && feedback.recoverInterrupted()
            val onLoaded: () -> Unit = loaded@{
                if (isDestroyed || isFinishing) return@loaded
                if (interrupted) reviewingInterruptedFeedback = true
                if (generation != dataLoadGeneration) {
                    if (interrupted) showInterruptedFeedback()
                    return@loaded
                }
                clearTuneIntent()
                channels = repo.channels
                if (channels.isEmpty()) {
                    engine.stop()
                    firstFrame = false
                    stopWaitingForFirstFrame()
                    clearFrozen()
                    index = 0
                    if (drawer.isOpen()) closeDrawer(animate = false)
                    if (!isPortrait && info.visible) hideInfo(animate = false)
                    showEmptyState()
                } else {
                    // 开机直接回到上次看的频道
                    val lastId = repo.history().firstOrNull()
                    val last = if (lastId != null) channels.indexOfFirst { it.id == lastId } else -1
                    index = if (last >= 0) last else 0
                    setStatus(null)
                    if (drawer.isOpen()) closeDrawer(animate = false)
                    // 刚在设置里导完源：自动收起，让用户直接看到画面
                    if (autoSettings && !reviewingInterruptedFeedback) closeSettings(animate = false)
                    if (foreground) {
                        freezeCurrentFrame()
                        playCurrent()
                    }
                }
                if (interrupted) showInterruptedFeedback()
                if (!first) drawer.refresh()
                if (refreshSource) settings.refresh()
                // 缓存过期（或今天已经播完）才真的联网；没过期这里一次请求都不发
                repo.ensureEpg { ok, msg -> if (!ok) Log.i("MinitvEpg", msg) }
            }
            if (refreshSource) {
                repo.loadWithSourceRefresh(onLoaded)
            } else {
                repo.loadFromDisk()
                // 节目单和频道一起就位：首帧出来时 OSD 上的「正在播」就有内容
                repo.loadEpgFromDisk()
                main.post(onLoaded)
            }
        }.apply {
            name = "minitv-load"
            priority = Thread.NORM_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun currentChannel(): Channel? = channels.getOrNull(index)

    private fun onPick(channel: Channel) {
        val requestedAt = SystemClock.elapsedRealtime()
        clearTuneIntent()
        val i = channels.indexOfFirst { it.id == channel.id }
        if (i >= 0) tuneTo(i, requestedAt, retryCurrent = true)
    }

    private fun showAddSource() {
        if (addSourceDialog?.isShowing == true) return
        addSourceDialog = AddSourceDialog(this, repo, ::pickSourceFile) {
            settings.refresh()
            setStatus("正在载入频道…")
            loadData(first = false)
        }.also { it.show() }
    }

    @Suppress("DEPRECATION")
    private fun pickSourceFile() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        // Android TV 的 DocumentsStub 会直接关闭，无法让用户选择文件。
        if (isTv && picker.resolveActivity(packageManager)?.packageName == "com.android.tv.frameworkpackagestubs") {
            throw ActivityNotFoundException()
        }
        startActivityForResult(picker, PICK_SOURCE_FILE)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_SOURCE_FILE || resultCode != RESULT_OK) return
        showAddSource()
        addSourceDialog?.importFile(data?.data)
    }

    // ------------------------------------------------------------ 播放

    private fun bindChannelUi(ch: Channel) {
        tvLogo?.let { applyChannelLogo(it, ivLogo, ch.name, ch.logo) }
        tvChNum?.text = if (isPortrait) ch.num.toString() else ch.num.toString().padStart(3, '0')
        tvChName.text = ch.name
        tvChGroup?.apply {
            text = ch.group
            visibility = if (ch.group.isBlank()) View.GONE else View.VISIBLE
        }
        updateMeta()
        updateNowText()
        updateActStates()
        drawer.setNowChannel(ch)
    }

    private fun playCurrent(
        requestedAt: Long = SystemClock.elapsedRealtime(),
        preserveRetryCount: Boolean = false
    ) {
        if (!foreground || reviewingInterruptedFeedback) return
        if (!preserveRetryCount) resetChannelRetry()
        val ch = currentChannel() ?: run {
            showEmptyState()
            return
        }
        tuneRequestedAt = requestedAt
        remainingLines.clear()
        bindChannelUi(ch)
        repo.pushHistory(ch.id)
        if (ch.lines.size == 1) {
            playLine(ch, ch.lines.first())
            return
        }

        val preferred = ch.lines.sortedBy { it.responseTimeMs ?: Int.MAX_VALUE }
        lineIndex = ch.lines.indexOf(preferred.first())
        firstFrame = false
        main.removeCallbacks(firstFrameTimeout)
        videoLoading.visibility = View.VISIBLE
        setStatus(null)
        engine.selectLine(preferred) { line ->
            remainingLines.addAll(preferred)
            remainingLines.remove(line)
            playLine(ch, line)
        }
    }

    private fun playLine(ch: Channel, line: ChannelLine) {
        lineIndex = ch.lines.indexOf(line)
        val number = lineIndex + 1
        val kind = if (line.isHls) StreamKind.HLS else Sniffer.guessFromUrl(line.url)
        currentKind = kind
        setStatus(null)
        armFirstFrameTimeout()
        val waitMs = SystemClock.elapsedRealtime() - tuneRequestedAt
        feedback.record { "开始播放 频道=${ch.num} 线路=$number/${ch.lines.size} 协议=$kind 距操作=${waitMs}ms" }
        Log.i("MinitvZap", "tune channel=${ch.num} line=$number/${ch.lines.size} intent=${waitMs}ms")
        engine.start(line, kind)

        // 播放信息开着时换台：面板不收起，数字直接换成新台的
        if (info.visible) {
            main.removeCallbacks(infoTick)
            bindInfo()
            main.postDelayed(infoTick, 1000)
        }
    }

    private fun switchLine(delta: Int) {
        val ch = currentChannel() ?: return
        if (!foreground) return
        resetChannelRetry()
        clearTuneIntent()
        freezeCurrentFrame()
        remainingLines.clear()
        tuneRequestedAt = SystemClock.elapsedRealtime()
        val target = (lineIndex + delta + ch.lines.size) % ch.lines.size
        playLine(ch, ch.lines[target])
        showToast("线路 ${target + 1}/${ch.lines.size}")
    }

    private fun armFirstFrameTimeout() {
        firstFrame = false
        videoLoading.visibility = View.VISIBLE
        main.removeCallbacks(firstFrameTimeout)
        // RTSP 需允许建链和重连，HTTP/HLS 需等分片和常规缓冲。
        main.postDelayed(firstFrameTimeout, if (currentKind == StreamKind.RTSP) 17_000L else 14_000L)
    }

    private fun stopWaitingForFirstFrame() {
        main.removeCallbacks(firstFrameTimeout)
        videoLoading.visibility = View.GONE
    }

    // ------------------------------------------------------------ 回调

    override fun onFirstFrame(elapsedMs: Long) {
        currentKind = engine.streamKind
        remainingLines.clear()
        channelRetryAttempts = 0
        firstFrame = true
        stopWaitingForFirstFrame()
        setStatus(null)
        updateMeta()
        // 新画面上屏了，把盖在上面的定格帧收掉
        releaseFrozenSoon()
        feedback.record { "播出首帧 频道=${currentChannel()?.num} 解码器=${engine.decoderName} " +
            "起播=${elapsedMs}ms 距操作=${SystemClock.elapsedRealtime() - tuneRequestedAt}ms" }
        Log.i("MinitvZap", "first frame ${elapsedMs}ms channel=${currentChannel()?.num} " +
            "fromIntent=${SystemClock.elapsedRealtime() - tuneRequestedAt}ms")
    }

    override fun onVideoSize(size: VideoSize) {
        if (size.width <= 0 || size.height <= 0) return
        surface.videoAspect = size.width * size.pixelWidthHeightRatio / size.height
        // 只在本次启动的第一个频道定一次 surface buffer 尺寸。
        // 换台时再调 setFixedSize 会让 SurfaceView 重建、画面黑一帧 ——
        // 而 16:9 全屏下这个尺寸本来就和屏幕一致，没有收益。
        if (!surfaceSized) {
            surfaceSized = true
            surface.applySourceSize(size.width, size.height)
        }
        updateMeta()
    }

    override fun onError(message: String) {
        val ch = currentChannel()
        if (foreground && !firstFrame && ch != null && remainingLines.isNotEmpty()) {
            playLine(ch, remainingLines.removeFirst())
            return
        }
        val retryLimit = repo.channelRetryCount
        if (foreground && ch != null && channelRetryAttempts < retryLimit) {
            channelRetryAttempts++
            pendingRetryChannelId = ch.id
            feedback.record {
                "频道播放失败，安排重试=" + channelRetryAttempts + "/" + retryLimit + " 频道=" + ch.num
            }
            stopWaitingForFirstFrame()
            videoLoading.visibility = View.VISIBLE
            setStatus("频道播放失败，正在重试（" + channelRetryAttempts + "/" + retryLimit + "）")
            main.removeCallbacks(channelRetry)
            main.postDelayed(channelRetry, 1000L)
            return
        }
        feedback.record { "显示播放错误 频道=${currentChannel()?.num} 协议=$currentKind" }
        firstFrame = false
        stopWaitingForFirstFrame()
        clearFrozen()
        setStatus(message, hideVideo = true)
        updateMeta()
    }

    private fun resetChannelRetry() {
        main.removeCallbacks(channelRetry)
        pendingRetryChannelId = null
        channelRetryAttempts = 0
    }

    override fun onVideoOutputRestart() {
        freezeCurrentFrame()
        armFirstFrameTimeout()
    }

    // ------------------------------------------------------------ OSD

    private fun showOsd() {
        hideDigitHud()
        actIndex = 0
        setOsd(true)
    }

    // ------------------------------------------------------- 数字键输入浮层

    private fun positionMobileDigitHud() {
        landscapeLayout?.let { return it.positionDigitHud() }
        if (surface.width == 0 || surface.height == 0 || digitHud.width == 0 || digitHud.height == 0) return
        val density = resources.displayMetrics.density
        val referenceWidth = 360f * density
        val referenceHeight = referenceWidth * 9f / 16f
        val inset = 12f * density
        val scale = minOf(
            surface.width / referenceWidth,
            surface.height / referenceHeight,
            surface.width / (digitHud.width + 2 * inset),
            surface.height / (digitHud.height + 2 * inset)
        )
        // HUD 与 Surface 共用视频槽的坐标，按实际画面（扣掉黑边）对齐。
        digitHud.pivotX = 0f
        digitHud.pivotY = digitHud.height.toFloat()
        digitHud.scaleX = scale
        digitHud.scaleY = scale
        digitHud.translationX = surface.left + inset * scale - digitHud.left
        digitHud.translationY = surface.bottom - inset * scale - digitHud.bottom
    }

    private fun hideDigitHud() {
        main.removeCallbacks(hideDigits)
        digitHud.visibility = View.GONE
    }

    // ------------------------------------------------------- 换台定格帧（盖住黑屏）

    /** 系统能读取 Surface 时保留旧画面，空帧由 [looksBlank] 过滤。 */
    private fun freezeCurrentFrame() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        if (!firstFrame || zapPending || frozen != null) return
        val w = surface.width
        val h = surface.height
        if (w <= 0 || h <= 0) return
        val bmp = try {
            val scale = minOf(1f, 1920f / w, 1080f / h)
            Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            return
        }
        zapPending = true
        val generation = ++freezeGeneration
        feedback.record { "请求定格帧 ${w}x$h" }
        Log.i("MinitvZap", "freeze request ${w}x$h")
        try {
            PixelCopy.request(surface, bmp, { result ->
                if (result == PixelCopy.SUCCESS && generation == freezeGeneration) showFrozen(bmp)
                else {
                    feedback.record { "定格帧未使用 结果=$result 已失效=${generation != freezeGeneration}" }
                    Log.i("MinitvZap", "freeze failed: $result")
                    bmp.recycle()
                }
            }, main)
        } catch (e: Throwable) {
            feedback.record { "抓取定格帧失败 ${e.javaClass.simpleName}" }
            bmp.recycle()
        }
    }

    private fun showFrozen(bmp: Bitmap) {
        // 抓帧回来得太晚（这一串换台已经出新画面了）、已经有一张在挂着，
        // 或者抓回的是一张纯黑图，这几种情况都不用盖
        if (!zapPending || frozen != null || looksBlank(bmp)) {
            Log.i("MinitvZap", "freeze dropped pending=$zapPending holding=${frozen != null}")
            bmp.recycle()
            return
        }
        frozen = bmp
        zapFrame.setImageBitmap(bmp)
        zapFrame.visibility = View.VISIBLE
        feedback.record { "显示定格帧" }
        Log.i("MinitvZap", "freeze shown")
    }

    /** 抽样检查空帧，避免把空帧显示成换台定格。 */
    private fun looksBlank(bmp: Bitmap): Boolean {
        val stepX = maxOf(1, bmp.width / 12)
        val stepY = maxOf(1, bmp.height / 8)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r + g + b > 24) return false
                x += stepX
            }
            y += stepY
        }
        return true
    }

    private fun hideFrozen() {
        if (frozen == null && zapFrame.visibility != View.VISIBLE) return
        // 先摘引用再回收：ImageView 还拿着这张位图时 recycle 会直接崩
        zapFrame.setImageDrawable(null)
        zapFrame.visibility = View.GONE
        frozen?.recycle()
        frozen = null
        feedback.record { "撤下定格帧" }
        Log.i("MinitvZap", "freeze hidden")
    }

    private fun clearFrozen() {
        freezeGeneration++
        zapPending = false
        zapFrame.removeCallbacks(hideFrozenRun)
        hideFrozen()
    }

    /** 等下一个显示刷新再撤掉定格帧。 */
    private fun releaseFrozenSoon() {
        freezeGeneration++
        zapPending = false
        zapFrame.removeCallbacks(hideFrozenRun)
        zapFrame.postOnAnimationDelayed(hideFrozenRun, 16)
    }

    private val hideFrozenRun = Runnable {
        // 期间又换台了（firstFrame 已被置回 false），定格帧继续留着用
        if (firstFrame && !zapPending) hideFrozen()
    }

    private fun setOsd(show: Boolean, animate: Boolean = true) {
        osdVisible = show
        val portrait = portraitLayout
        if (portrait == null) osdPanel.visibility = if (show) View.VISIBLE else View.GONE
        else portrait.setOsd(show, animate)
        updateOsdTimeout()
        if (isTv && show) acts[actIndex].requestFocus()
        if (isPortrait) updateSystemBars()
    }

    private fun moveAct(delta: Int) {
        val nextIndex = (actIndex + delta).coerceIn(acts.indices)
        if (nextIndex != actIndex && acts[nextIndex].requestFocus()) actIndex = nextIndex
        updateOsdTimeout()
    }

    private fun updateOsdTimeout() {
        main.removeCallbacks(hideOsd)
        if (osdVisible) main.postDelayed(hideOsd, 5000)
    }

    private fun updateActStates() {
        val ch = currentChannel()
        val fav = ch != null && repo.isFavorite(ch.id)
        val textColor = ContextCompat.getColor(this, if (isPortrait) R.color.text_dim else R.color.landscape_text)
        val accent = repo.themeColor.accent(this, isPortrait)
        acts.forEachIndexed { i, action ->
            val box = action as ViewGroup
            val icon = box.getChildAt(0) as ImageView
            val label = box.getChildAt(1) as TextView
            if (i == 1) {
                icon.setImageResource(if (fav) R.drawable.ic_top_heart else R.drawable.ic_heart_outline)
                label.text = if (fav) "已收藏" else "收藏"
            }
            val color = if (i == 1 && fav) accent else textColor
            if (isPortrait) {
                icon.setColorFilter(color)
                label.setTextColor(textColor)
            } else {
                val colors = icon.tvFocusColors(color, focused = accent, selected = accent)
                action.isSelected = i == 1 && fav
                icon.imageTintList = colors
                label.setTextColor(colors)
            }
        }
    }

    private fun execAct() {
        when (actIndex) {
            0 -> openDrawer()
            1 -> toggleFav()
            2 -> showInfo()
            3 -> openSettings()
        }
    }

    private fun toggleFav() {
        val ch = currentChannel() ?: return
        val added = repo.toggleFavorite(ch.id)
        showToast(if (added) "已收藏：${ch.name}" else "已取消收藏")
        updateActStates()
        drawer.refresh()
    }

    private fun openDrawer(animate: Boolean = true, group: String? = null) {
        clearTuneIntent()
        setOsd(false, animate = false)
        if (info.visible) hideInfo(animate = false)
        drawer.setNowChannel(currentChannel())
        drawer.open(group)
        if (isPortrait) portraitLayout?.showSheet(drawerLayer, animate)
        landscapeLayout?.showPanel(drawerLayer, animate)
        if (!isPortrait) renderStatus()
        updateSystemBars()
    }

    private fun closeDrawer(animate: Boolean = true) {
        if (!drawer.isOpen()) return
        val finish = {
            drawer.close()
            if (!isPortrait) renderStatus()
            updateSystemBars()
        }
        when {
            portraitLayout != null -> portraitLayout?.hideSheet(drawerLayer, animate, finish)
            landscapeLayout != null -> landscapeLayout?.hidePanel(drawerLayer, animate, finish)
            else -> finish()
        }
    }

    /** OSD 上的「正在播」一行：没有节目单就整行隐藏，不占地方 */
    private fun updateNowText() {
        val ch = currentChannel()
        if (ch == null) {
            tvNow.visibility = View.GONE
            return
        }
        val p = repo.epg?.now(ch)
        if (p == null) {
            tvNow.text = if (repo.epg == null && repo.epgUrl != null) "节目单加载中…" else "暂无节目单"
            tvNow.visibility = View.VISIBLE
            return
        }
        tvNow.text = "正在播  %s · %s".format(hhmm(p.start), p.title)
        tvNow.visibility = View.VISIBLE
    }

    private fun openSettings(scrollY: Int = 0, device: Boolean = false) {
        clearTuneIntent()
        setOsd(false, animate = false)
        if (drawer.isOpen()) closeDrawer(animate = false)
        if (info.visible) hideInfo(animate = false)
        portraitLayout?.showSettings()
        landscapeLayout?.showSettings()
        settings.open(scrollY, device)
        if (!isPortrait) renderStatus()
        updateSystemBars()
    }

    /** 没有播放源时自动进设置：记一笔，导入成功后自动退出 */
    private fun openSettingsForNoSource() {
        autoSettings = true
        openSettings()
    }

    private fun closeSettings(animate: Boolean = true) {
        autoSettings = false
        when {
            animate && portraitLayout != null -> portraitLayout?.hideSettings { finishClosingSettings() }
            animate && landscapeLayout != null -> landscapeLayout?.hideSettings { finishClosingSettings() }
            else -> {
                portraitLayout?.resetSettingsAnimation()
                landscapeLayout?.showSettings()
                finishClosingSettings()
            }
        }
    }

    private fun finishClosingSettings() {
        settings.close()
        drawer.refresh()
        root.requestFocus()
        if (!isPortrait) renderStatus()
        updateSystemBars()
        if (reviewingInterruptedFeedback) {
            reviewingInterruptedFeedback = false
            playCurrent()
        }
    }

    private fun showInterruptedFeedback() {
        if (!foreground) return
        openSettings(device = true)
        settings.showFeedback(interrupted = true)
    }

    private fun startFeedback() {
        if (feedback.recording) {
            closeSettings(animate = false)
            return
        }
        val video = engine.player?.videoFormat
        val snapshot = "当前频道 ${currentChannel()?.num ?: "—"} · $currentKind\n" +
            "视频 ${video?.sampleMimeType ?: "—"} ${video?.width ?: 0}x${video?.height ?: 0}\n" +
            "当前解码器 ${engine.decoderName.ifEmpty { "—" }}\n" +
            "去隔行 ${repo.deinterlace} · 帧率匹配 ${repo.preferFrameRateMatch}"
        feedback.start(snapshot) { started ->
            if (isFinishing || isDestroyed) return@start
            if (started) {
                updateFeedbackTip()
                closeSettings(animate = false)
            } else showToast("无法开启问题记录")
        }
    }

    private fun updateFeedbackTip() {
        val visibility = if (feedback.recording) View.VISIBLE else View.GONE
        if (feedbackTip.visibility != visibility) feedbackTip.visibility = visibility
    }

    private fun showInfo(animate: Boolean = true) {
        hideDigitHud()
        setOsd(false, animate = false)
        if (drawer.isOpen()) closeDrawer(animate = false)
        bindInfo()
        info.show()
        portraitLayout?.showSheet(infoLayer, animate)
        landscapeLayout?.showPanel(infoLayer, animate)
        if (!isPortrait) renderStatus()
        main.removeCallbacks(infoTick)
        main.postDelayed(infoTick, 1000)
    }

    private fun hideInfo(animate: Boolean = true) {
        main.removeCallbacks(infoTick)
        val finish = {
            info.hide()
            if (!isPortrait) renderStatus()
            updateSystemBars()
        }
        when {
            portraitLayout != null -> portraitLayout?.hideSheet(infoLayer, animate, finish)
            landscapeLayout != null -> landscapeLayout?.hidePanel(infoLayer, animate, finish)
            else -> finish()
        }
    }

    private fun bindInfo() = info.bind(currentChannel(), engine, kindLabel(), statusText.takeIf { statusHidesVideo })

    private fun kindLabel(): String = when (currentKind) {
        StreamKind.HLS -> "HLS"
        StreamKind.TS -> "TS"
        StreamKind.FLV -> "FLV"
        StreamKind.MP4 -> "MP4"
        StreamKind.RTSP -> engine.transportLabel ?: "RTSP"
        StreamKind.UDP -> "UDP"
        StreamKind.RTMP -> "RTMP"
        else -> "—"
    }

    private fun sample() {
        engine.sampleStats()
        // 长时间挂着直播也要能跨天换一份节目单：10 分钟摸一次（没过期时只是读个缓存判断）
        if (SystemClock.elapsedRealtime() - lastEpgNudge > 10 * 60_000L) {
            lastEpgNudge = SystemClock.elapsedRealtime()
            repo.ensureEpg()
        }
        // 帧率 / 码率是每秒测出来的，OSD 开着就跟着刷新，不然要重开一次才看得到；
        // 「正在播」也会跨档，一起刷
        if (osdVisible) {
            updateMeta()
            updateNowText()
        }
        // 每 5 秒一行渲染帧率：画面「停住」时 rendered 会掉到 0，用它区分
        // 「节目本身就是静止画面」和「解码器还在出帧、只是没上屏」
        if (currentChannel() != null && ++logTick >= 5) {
            logTick = 0
            feedback.record { "播放采样 频道=${currentChannel()?.num} 首帧=$firstFrame " +
                "渲染帧率=${engine.measuredFps} 码率=${engine.measuredBitrateBps} 定格层=${frozen != null}" }
            Log.i(
                "MinitvFps",
                "rendered=%.1f stream=%.1f profile=%d ilace=%b audio=0x%02X/%d first=%b".format(
                    engine.measuredFps ?: 0f, engine.streamFps,
                    engine.probe?.profile ?: -1, engine.streamInterlaced,
                    engine.probe?.audioType ?: -1, engine.probe?.audioPid ?: -1, firstFrame
                )
            )
        }
    }

    private fun updateMeta() {
        val v = engine.player?.videoFormat
        val buffer = bufferText
        buffer?.visibility = View.GONE
        if (v == null || v.width <= 0) {
            tvMeta.text = "等待格式信息…"
            return
        }
        // 分辨率不在这一行重复（播放信息面板第一格就是它），这里只留
        // 帧率 / 编码 / 码率 / 缓冲；少一段也更不容易把 OSD 撑爆
        val sb = StringBuilder()
        // 帧率取视频流自己的（SPS timing info / 首片计数），拿不到就不显示
        val fps = engine.streamFps
        if (fps > 0.5f) sb.append("%.0f fps".format(fps))
        val codec = codecLabel(v.codecs)
        if (codec != "—") {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(codec)
        }
        val bps = if (v.bitrate > 0) v.bitrate.toLong() else engine.measuredBitrateBps
        if (bps > 0) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append("%.1f Mbps".format(bps / 1_000_000f))
        }
        val p = engine.player
        if (p != null) {
            val buf = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0L) / 1000f
            if (buf > 0f) {
                var value = "缓冲 %.1f s".format(buf)
                if (sb.isNotEmpty()) value = "· $value"
                if (buffer == null) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(value)
                } else {
                    buffer.text = value
                    buffer.visibility = View.VISIBLE
                }
            }
        }
        tvMeta.text = if (sb.isEmpty() && buffer?.visibility != View.VISIBLE) "—" else sb.toString()
    }

    private fun showToast(text: String) {
        tvToast.text = text
        tvToast.visibility = View.VISIBLE
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, 2000)
    }

    private fun setStatus(text: String?, hideVideo: Boolean = false) {
        statusText = text
        statusHidesVideo = hideVideo
        renderStatus()
    }

    private fun showEmptyState() {
        setOsd(false)
        hideDigitHud()
        setStatus("还没有频道", hideVideo = true)
    }

    private fun renderStatus() {
        surface.visibility = if (statusHidesVideo) View.INVISIBLE else View.VISIBLE
        val text = statusText
        val empty = statusHidesVideo && channels.isEmpty()
        tvStatus.text = text
        tvStatus.visibility = if (text == null) View.GONE else View.VISIBLE
        landscapeStatus?.visibility = if (text != null && !drawer.isOpen() && !info.visible && !settings.visible) {
            View.VISIBLE
        } else View.GONE
        val showStatusActions = empty || (!isPortrait && statusHidesVideo && engine.videoFailure == null)
        statusHint?.apply {
            this.text = when {
                empty -> "请先导入直播源。"
                isTv && (currentChannel()?.lines?.size ?: 0) > 1 -> "按 ← / → 切换线路，或按 ↑ / ↓ 换台"
                isTv -> "按 ↑ / ↓ 换台，或重试当前台"
                else -> "上下滑动换台，或重试当前台"
            }
            visibility = if (showStatusActions) View.VISIBLE else View.GONE
        }
        statusAction?.apply {
            this.text = if (empty) "去设置" else "重选当前台"
            visibility = if (showStatusActions) View.VISIBLE else View.GONE
            if (isTv && isShown && !osdVisible) requestFocus()
        }
    }

    private fun updateSystemBars() {
        window.navigationBarColor = when {
            !isPortrait -> defaultNavigationColor
            settings.visible -> ContextCompat.getColor(this, R.color.portrait_page)
            osdVisible || drawer.isOpen() || info.visible -> ContextCompat.getColor(this, R.color.portrait_sheet_bottom)
            else -> Color.BLACK
        }
        window.statusBarColor = if (settings.visible || !isPortrait) {
            ContextCompat.getColor(this, R.color.portrait_page)
        } else Color.BLACK
    }

    // ------------------------------------------------------------ 按键

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN

        // 音量 / 电源永远交给系统
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER
        ) {
            return super.dispatchKeyEvent(event)
        }

        // 真机排查用：按键到底有没有进到 Activity，一眼能看出来（一行/键，别刷屏）
        if (down) {
            Log.i(
                "MinitvKey",
                "code=$code osd=$osdVisible drawer=${drawer.isOpen()} info=${info.visible} " +
                    "settings=${settings.visible} started=$started"
            )
        }

        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return super.dispatchKeyEvent(event)
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (down) onBackPressed()
            return true
        }

        // 关键约束：DOWN 被放行给子视图的键，UP 也必须放行，
        // 否则控件只收到按下收不到抬起，onClick 永远不会触发（频道列表选台就栽在这）。
        if (settings.visible) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (isTv) { if (down) settings.focusSelectedNav(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (isTv) { if (down) settings.focusFirstSetting(); return true }
            }
            return super.dispatchKeyEvent(event)
        }

        // 播放信息：只有返回能收起它；上下换台时面板不关，数字直接换成新台的
        if (info.visible) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (down) zap(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) zap(1); return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (isTv) {
                    if (down) info.scrollPage(forward = code == KeyEvent.KEYCODE_DPAD_RIGHT)
                    return true
                }
                else -> digitOf(code)?.let { if (down) onDigit(it); return true }
            }
            return super.dispatchKeyEvent(event)
        }

        // 频道抽屉：上下在列表里走，OK 交给行自己处理（DOWN+UP 都放行）
        if (drawer.isOpen()) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (isTv) { if (down) drawer.focusList(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (isTv) { if (down) drawer.focusRail(); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (isTv && down) {
                    val delta = if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                    if (drawer.movePendingChannelFocus(delta)) return true
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // OSD：左 / 右选按钮，OK 执行；上下照样能换台
        if (osdVisible) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (down && isTv) moveAct(-1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down && isTv) moveAct(1); return true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (down) zap(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) zap(1); return true }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (isTv && down && event.repeatCount == 0) acts[actIndex].performClick()
                    return true
                }
                else -> digitOf(code)?.let {
                    if (down) { setOsd(false); onDigit(it) }
                    return true
                }
            }
            if (down) setOsd(false)
            return super.dispatchKeyEvent(event)
        }

        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (osdPanel.isShown || digitHud.isShown) return super.dispatchKeyEvent(event)
            if ((currentChannel()?.lines?.size ?: 0) > 1) {
                if (down && event.repeatCount == 0) switchLine(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                return true
            }
        }

        // 其它空闲态快捷键只处理 DOWN。
        if (!down) return super.dispatchKeyEvent(event)
        return when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { zap(-1); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { zap(1); true }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isTv && currentChannel() != null) { showOsd(); true }
                else super.dispatchKeyEvent(event)
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) {
                    when {
                        isTv && statusAction?.isShown == true -> statusAction?.performClick()
                        isPortrait -> showOsd()
                        else -> openDrawer()
                    }
                }
                true
            }
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_SPACE -> { showOsd(); true }
            else -> digitOf(code)?.let { onDigit(it); true }
                ?: super.dispatchKeyEvent(event)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            settings.visible -> closeSettings()
            info.visible -> hideInfo()
            drawer.isOpen() -> closeDrawer(animate = !isTv)
            osdVisible -> setOsd(false)
            else -> {
                val now = SystemClock.elapsedRealtime()
                if (lastBackAt > 0 && now - lastBackAt <= EXIT_DOUBLE_MS) {
                    feedback.record { "用户确认退出应用" }
                    finish()
                } else {
                    lastBackAt = now
                    showToast("再按一次返回键退出播放")
                }
            }
        }
    }

    // ------------------------------------------------------------ 数字键换台

    /** 正在输入的频道号；停顿 [DIGIT_WAIT_MS] 或已经唯一命中后才切台 */
    private val digitBuf = StringBuilder()
    private val digitCommit = Runnable { commitDigits() }
    private var digitKeyAt = 0L

    private fun clearTuneIntent() {
        main.removeCallbacks(zapStart)
        zapCandidate = null
        main.removeCallbacks(digitCommit)
        digitBuf.setLength(0)
        hideDigitHud()
    }

    private fun digitOf(code: Int): Int? = when (code) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
        else -> null
    }

    /**
     * 按下一位数字。规则：
     * - 输入的号码正好是某个频道的完整频道号，且没有以它开头的更长号码 → 立刻切；
     * - 否则等 1.2 秒让人继续按（比如列表里同时有 5 和 51），超时后只接受完整号码；
     * - 没有任何频道号以它开头 → 清空并提示。
     * 移动端同步显示已输入的数字和预览频道。
     */
    private fun onDigit(d: Int) {
        if (channels.isEmpty()) {
            openSettingsForNoSource()
            return
        }
        main.removeCallbacks(zapStart)
        zapCandidate = null
        digitKeyAt = SystemClock.elapsedRealtime()
        if (digitBuf.length >= DIGIT_MAX) digitBuf.setLength(0)
        digitBuf.append(('0' + d))
        val typed = digitBuf.toString()
        // 频道号按整数比较：列表里的 069 就是 69，所以「06」要等用户继续按，而不是直接命中 6 号
        val no = typed.trimStart('0').ifEmpty { "0" }
        val exact = channels.filter { it.num == no.toIntOrNull() }
        val prefix = channels.filter { it.num.toString().startsWith(no) }
        val preview = exact.firstOrNull() ?: prefix.firstOrNull()
        showDigitHud(typed, preview)

        main.removeCallbacks(digitCommit)
        when {
            // 只按了 0（或 00）：还没法判断，先等后面的数字
            typed.trimStart('0').isEmpty() -> main.postDelayed(digitCommit, DIGIT_WAIT_MS)
            prefix.isEmpty() -> {
                showToast("没有频道 $typed")
                digitBuf.setLength(0)
            }
            typed.length >= DIGIT_MAX -> commitDigits()
            // 号码已经完整、又不可能是更长号码的前缀：不用等
            exact.isNotEmpty() && prefix.size == exact.size -> commitDigits()
            else -> main.postDelayed(digitCommit, DIGIT_WAIT_MS)
        }
    }

    private fun commitDigits() {
        val typed = digitBuf.toString()
        digitBuf.setLength(0)
        if (typed.isEmpty()) return
        hideDigitHud()
        val n = typed.trimStart('0').ifEmpty { "0" }.toIntOrNull() ?: return
        val i = channels.indexOfFirst { it.num == n }
        if (i < 0) {
            showToast("没有频道 $typed")
            return
        }
        tuneTo(i, digitKeyAt)
    }

    private fun tuneTo(i: Int, requestedAt: Long, retryCurrent: Boolean = false) {
        if (!foreground) return
        if (osdVisible) setOsd(false)
        if (i !in channels.indices) return
        if (i == index && !retryCurrent && engine.isTuned) return
        feedback.record { "执行换台 当前=${currentChannel()?.num} 目标=${channels[i].num}" }
        freezeCurrentFrame()
        index = i
        playCurrent(requestedAt = requestedAt)
    }

    /** 输入频道号时的浮层：大字显示数字，副行显示将切去的台 */
    private fun showDigitHud(typed: String, preview: Channel?) {
        if (isTv) return
        // 输入过程必须看得见，压在播放信息上也得显示
        if (isPortrait) {
            digitLogo.text = typed
            digitLogo.textSize = if (typed.length > 3) 28f else 44f
            digitName.text = preview?.name.orEmpty()
        } else {
            applyChannelLogo(digitLogo, ivDigitLogo, preview?.name.orEmpty(), preview?.logo)
            digitName.text = typed
            digitSub?.text = preview?.let { "→ ${it.name}" }.orEmpty()
        }
        digitHud.visibility = View.VISIBLE
        main.removeCallbacks(hideDigits)
        main.postDelayed(hideDigits, 1500)
    }

    /** 上 / 下换台：循环，不越界报错 */
    private fun zap(delta: Int) {
        if (channels.isEmpty()) {
            openSettingsForNoSource()
            return
        }
        zapKeyAt = SystemClock.elapsedRealtime()
        val target = ((zapCandidate ?: index) + delta + channels.size) % channels.size
        feedback.record { "${if (delta > 0) "下" else "上"}换台请求 目标=${channels[target].num}" }
        clearTuneIntent()
        zapCandidate = target
        if (osdVisible) setOsd(false)
        main.postDelayed(zapStart, 320)
    }

    // ------------------------------------------------------------ 生命周期

    override fun onStart() {
        super.onStart()
        foreground = true
        feedback.mainPulse()
        updateFeedbackTip()
        feedback.record { "进入播放前台" }
        main.post(sampleTick)
        if (started) {
            // 直播没有「暂停」语义，回来直接重新拉流到最新位置
            if (reviewingInterruptedFeedback && !settings.visible) showInterruptedFeedback()
            else if (channels.isNotEmpty()) playCurrent()
            else if (!isPortrait && autoSettings && !settings.visible) openSettingsForNoSource()
            settings.resumeWeb()
            // 启动时由 loadData 检查，回前台时再看节目单是否已过期。
            repo.ensureEpg()
        }
        started = true
        // 恢复已打开的播放信息面板的刷新。
        if (info.visible) {
            main.removeCallbacks(infoTick)
            bindInfo()
            main.postDelayed(infoTick, 1000)
        }
        drawer.resume()
    }

    override fun onStop() {
        super.onStop()
        foreground = false
        resetChannelRetry()
        if (!isFinishing) feedback.background()
        feedback.record { "离开播放前台" }
        clearTuneIntent()
        firstFrame = false
        stopWaitingForFirstFrame()
        clearFrozen()
        // 退到后台立刻停流：CPU 与网络归零
        engine.stop()
        drawer.pause()
        settings.pause()
        main.removeCallbacks(sampleTick)
        main.removeCallbacks(infoTick)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        addSourceDialog?.dismiss()
        portraitLayout?.detach()
        landscapeLayout?.detach()
        clearFrozen()
        settings.pause()
        LogoLoader.detach(root)
        engine.release()
        // 回调里抓着 Activity，不置空会让旧实例被 Repo 一直引用
        repo.onEpgChanged = null
        super.onDestroy()
        if (isFinishing) {
            feedback.background()
            feedback.finish()
        }
    }
}
