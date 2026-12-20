package com.smbplayer.app.player

import android.app.Dialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.media.AudioManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import com.smbplayer.app.R
import com.smbplayer.app.data.PlaybackProgressRepository
import com.smbplayer.app.data.ServerRepository
import com.smbplayer.app.data.SettingsRepository
import com.smbplayer.app.data.SmbServer
import com.smbplayer.app.data.VideoFormats
import com.smbplayer.app.databinding.ActivityMpvPlayerBinding
import com.smbplayer.app.smb.SmbGateway
import com.smbplayer.app.smb.SmbSession
import com.smbplayer.app.ui.BrowseActivity
import com.smbplayer.app.util.joinPath
import com.smbplayer.app.util.logError
import com.smbplayer.app.util.sanitizeFileName
import dev.jdtech.mpv.MPVLib
import java.io.ByteArrayOutputStream

/**
 * 基于 libmpv 的 SMB 播放页。
 *
 * SMB 数据经 [SmbHttpProxy] 转成 127.0.0.1 上的 HTTP 流喂给 mpv——libmpv AAR
 * 不带 libsmbclient、MPVLib 也没开放 stream_cb，这是本项目能接 SMB 的方式
 * （与 reex 的 libsmb2 + stream_cb 架构等价）。
 *
 * 工具栏：顶栏 返回/文件名/时长/锁定/列表/更多；
 * 底栏 上一个/快退/播放/快进/下一个 + 进度/时间/逐帧/截图/旋转。
 */
class MpvPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMpvPlayerBinding
    private var mpv: MPVLib? = null
    private var proxy: SmbHttpProxy? = null

    private lateinit var server: SmbServer
    private lateinit var session: SmbSession
    private var share = ""
    private var directory = ""
    private var videoNames: List<String> = emptyList()
    private var currentIndex = 0
    private var currentToken: String? = null
    private var currentPath = ""
    /** 每次 loadCurrent 递增，新一轮加载会丢弃还在路上的旧 register 结果 */
    private var loadGeneration = 0
    /** 新文件是否已经输出首帧；加载圈只在首帧后隐藏，避免黑屏时过早消失 */
    private var videoReady = false
    private var loadStartedMs = 0L
    /** 当前真正交给 mpv 播放的路径；进度保存用它，避免切换时旧位置写到新文件上 */
    private var playbackPath = ""
    private var pendingPlaybackPath = ""
    /** Surface 是否已 attach 到 mpv；loadfile 必须等它就绪，否则硬解拿不到 native_window */
    private var surfaceReady = false
    /** Activity 是否已离开前台（Home/锁屏/被其它页面覆盖），此时 surface 销毁不能 detach */
    private var windowInBackground = false
    /** surface 就绪前挂起的 loadfile 参数：url、续播位置、装载后是否保持暂停 */
    private var pendingLoad: Triple<String, Long, Boolean>? = null

    private val handler = Handler(Looper.getMainLooper())
    private var tickerPosted = false
    private var lastSaveMs = 0L
    /** 上一帧 ticker 看到的播放状态；用于暂停瞬间立刻落一次进度 */
    private var lastPlaying: Boolean? = null
    private var controlsVisible = true
    private var seekingByUser = false
    /** 归档移动中，防止连点重复移动 */
    private var moveInProgress = false

    /**
     * 屏蔽 loadfile replace 产生的伪 END_FILE：mpv 用 loadfile ... replace 切集时，
     * 旧文件会先发一个 END_FILE，若当「自然播完」处理就会连锁跳集。
     * loadCurrent 里置 true，新文件真正开始播放（time-pos 变化）后清除。
     */
    private var suppressEndFile = false
    /** 删除/移动文件前主动 stop 播放时置位，避免 stop 触发的 END_FILE 自动跳下一集 */
    private var remoteOpInProgress = false
    private var loadFileAtMs = 0L
    /** 自然播完后的自动下一集节流，避免短片 eof 连锁触发多次 */
    private var lastEndFileMs = 0L
    /** 流错误自动重建连接的节流：坏网络下不会无限重载 */
    private var lastErrorRecoveryMs = 0L

    /**
     * Activity 销毁标志：onDestroy 开头即置位。mpv destroy 时会从内部线程回调
     * observer（END_FILE 等），若不拦截会在销毁后 loadCurrent 触发 register/自动下一集，
     * 甚至 native 层访问已释放对象导致进程崩溃（返回主页后延迟跳出）。
     */
    @Volatile
    private var destroyed = false

    /** 常驻倍速（顶栏药丸选择；切集继承）。长按临时倍速见 isLongPressBoost。 */
    private var normalSpeed = SettingsRepository.normalSpeed
    private var isLongPressBoost = false
    /** reex 风格设置面板 */
    private var settingsPanel: MpvSettingsPanel? = null

    // ---- 手势：单击显隐控制栏 / 双击三分区 / 横滑调进度 / 左右纵滑调亮度音量 / 长按临时倍速 ----
    private enum class GestureMode { NONE, SEEK, BRIGHTNESS, VOLUME, PAN }
    private var gestureMode = GestureMode.NONE
    private var suppressTap = false
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeStartPositionMs = 0L
    private var swipeTargetPositionMs = 0L
    private var swipeStartBrightness = 0.5f
    private var swipeStartVolume = 0
    /** 缩放平移：开启后双指捏合缩放、双指/放大后单指拖动平移 */
    private var panZoomEnabled = false
    private var videoZoom = 0f
    private var videoPanX = 0f
    private var videoPanY = 0f
    private var twoFingerActive = false
    private var twoStartSpan = 1f
    private var twoStartFocusX = 0f
    private var twoStartFocusY = 0f
    private var twoStartZoom = 0f
    private var twoStartPanX = 0f
    private var twoStartPanY = 0f
    private var swipeStartPanX = 0f
    private var swipeStartPanY = 0f
    /** 当前是否有手指按在 tapArea 上；用于拦截抬手后才迟到的 onLongPress */
    private var pointerDown = false
    /** 旋转/重建后的短暂手势冷却，避免旧坐标系的事件被当成横滑快进 */
    private var gestureCooldownUntil = 0L
    /** 旋转后必须先收到新的 ACTION_DOWN，期间丢弃旧手势的 MOVE/UP */
    private var gestureAwaitDown = false
    /** 0=单曲 1=顺序 2=随机 3=播完停止（不自动下一个） */
    private var repeatMode = 1
    /** 帧步进：开启后在导出帧按钮左侧显示逐帧后退/前进按钮，快退/快进仍保持秒级跳转 */
    private var frameStepEnabled = false
    /** 长按逐帧：方向 0 表示未按住，1/-1 表示连续前进/后退 */
    private var frameRepeatDirection = 0
    /** 进度条点击跳转后，暂存跳转前的位置，供「返回上次位置」按钮使用 */
    private var seekTouchDownX = 0f
    private var seekTouchDownY = 0f
    private var seekTouchStartMs = -1L
    private var seekTouchMoved = false
    private var returnSeekPositionMs = -1L
    /** 播放页按钮开关：关闭后隐藏快退/快进、上一个/下一个按钮 */
    private var showSeekButtons = true
    private var showPrevNextButtons = true
    /** 控制栏自动隐藏（reex 默认 4s，可自定义） */
    private var autoHideEnabled = true
    private var autoHideSeconds = 4
    private val autoHideRunnable = Runnable {
        if (autoHideEnabled) setControlsVisible(false)
    }

    private val frameRepeatRunnable = object : Runnable {
        override fun run() {
            if (destroyed || frameRepeatDirection == 0) return
            stepFrame(frameRepeatDirection)
            // 长按逐帧期间保持控制栏可见，否则按到 4s 后按钮会跟着控制栏一起消失
            scheduleAutoHide()
            handler.postDelayed(this, FRAME_REPEAT_INTERVAL_MS)
        }
    }

    private val hideReturnSeekRunnable = Runnable { hideReturnSeekButton() }
    /** 与原版共用同一设置开关，默认关闭 */
    private var zoneVolumeBrightnessEnabled = false
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val swipeActivateDistancePx by lazy { 24f * resources.displayMetrics.density }

    /** 必须 lazy：构造时走 getResources，字段初始化早于 attach 会 NPE（与原版同坑） */
    private val gestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                if (pointerDown && gestureMode == GestureMode.NONE && !isLongPressBoost && !twoFingerActive) startSpeedBoost()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (gestureMode != GestureMode.NONE || isLongPressBoost) return false
                // 全局双击 = 播放/暂停，不做分区快进快退
                togglePlayPause()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // 等双击判定结束再切控制栏，避免双击时控制栏先闪一下
                if (suppressTap || gestureMode != GestureMode.NONE || isLongPressBoost) return false
                setControlsVisible(!controlsVisible)
                return true
            }
        })
    }

    private val hideGestureFeedbackRunnable = Runnable {
        binding.gestureFeedback.visibility = android.view.View.GONE
    }

    /** seek 结束后延迟读取 time-pos，等 mpv 完成定位再落进度 */
    private val saveAfterSeekRunnable = Runnable { saveCurrentProgress(explicit = true) }

    private val ticker = object : Runnable {
        override fun run() {
            if (destroyed) return
            val m = mpv
            if (m != null) {
                // 切集后给新文件 1.5s 缓冲，期间忽略旧文件 loadfile replace 的伪 END_FILE
                if (suppressEndFile && System.currentTimeMillis() - loadFileAtMs > 1_500L) {
                    suppressEndFile = false
                }
                val posSec = runCatching { m.getPropertyDouble("time-pos") }.getOrNull() ?: 0.0
                val durSec = runCatching { m.getPropertyDouble("duration") }.getOrNull() ?: 0.0
                val posMs = (posSec * 1000).toLong()
                val durMs = (durSec * 1000).toLong()
                if (durMs > 0L) {
                    binding.tvTotal.text = formatTime(durMs)
                    if (!seekingByUser && durSec > 0.0) {
                        binding.seekBar.progress = (posSec / durSec * 1000).toInt().coerceIn(0, 1000)
                    }
                    binding.loading.visibility = if (videoReady) android.view.View.GONE else android.view.View.VISIBLE
                }
                binding.tvCurrent.text = formatTime(posMs)
                // 定时关闭倒计时提醒（reex 风格，播放键右侧）
                val timerLeft = settingsPanel?.remainingTimerSeconds() ?: 0
                if (timerLeft > 0) {
                    binding.tvTimerBadge?.text = formatTime(timerLeft * 1000L)
                    if (binding.timerBadge?.visibility != android.view.View.VISIBLE) {
                        binding.timerBadge?.visibility = android.view.View.VISIBLE
                    }
                } else if (binding.timerBadge?.visibility != android.view.View.GONE) {
                    binding.timerBadge?.visibility = android.view.View.GONE
                }
                // 播放图标随状态切换
                val playing = runCatching { m.getPropertyBoolean("pause") }.getOrNull() == false
                binding.btnPlayPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
                // 从播放变为暂停时立刻保存，不等下一个 5 秒周期
                if (lastPlaying == true && !playing) saveCurrentProgress()
                lastPlaying = playing
                // 多视频时显示上一个/下一个；到头置灰。开关关闭时整组隐藏
                updatePrevNextButtons()
                if (posMs - lastSaveMs >= 5_000L) {
                    saveCurrentProgress()
                }
            }
            handler.postDelayed(this, 300L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMpvPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty()
        share = intent.getStringExtra(EXTRA_SHARE).orEmpty()
        directory = intent.getStringExtra(EXTRA_DIR).orEmpty()
        // am -e 传的是 String；内部 intent() 传的是 Int，两种都要兼容
        val startIndex = intent.getStringExtra("debug_index")?.toIntOrNull()
            ?: intent.getIntExtra(EXTRA_INDEX, 0)
        val targetName = intent.getStringExtra(EXTRA_TARGET_NAME)

        // adb 调试入口：直接传连接参数，无需在 UI 里保存服务器配置。
        // am start -n com.smbplayer.app/.player.MpvPlayerActivity \
        //   -e debug_host 127.0.0.1 -e debug_share test -e debug_dir "" -e debug_index 0
        val debugHost = intent.getStringExtra("debug_host")
        val debugUrlMode = !intent.getStringExtra("debug_url").isNullOrEmpty()
        server = if (!debugHost.isNullOrEmpty() || debugUrlMode) {
            val debugUser = intent.getStringExtra("debug_user").orEmpty()
            SmbServer(
                id = "mpv-debug",
                host = debugHost.orEmpty(),
                // am -e 传的一律是 String，用 getIntExtra 会 ClassCastException
                port = intent.getStringExtra("debug_port")?.toIntOrNull() ?: 445,
                share = intent.getStringExtra("debug_share").orEmpty(),
                username = debugUser,
                password = intent.getStringExtra("debug_pass").orEmpty(),
                anonymous = debugUser.isEmpty(),
            )
        } else {
            ServerRepository.get(serverId) ?: run {
                PlayerToast.show(this, "服务器配置不存在")
                finish()
                return
            }
        }
        if (intent.hasExtra("debug_dir")) directory = intent.getStringExtra("debug_dir").orEmpty()
        // session.list() 用的是 Activity 成员变量，debug 模式下要与 SmbServer 保持一致
        if (!debugHost.isNullOrEmpty()) {
            share = server.share
            directory = intent.getStringExtra("debug_dir").orEmpty()
        }
        session = SmbGateway.session(server)
        currentIndex = startIndex.coerceAtLeast(0)

        repeatMode = SettingsRepository.repeatMode
        normalSpeed = SettingsRepository.normalSpeed
        zoneVolumeBrightnessEnabled = SettingsRepository.zoneVolumeBrightness
        frameStepEnabled = SettingsRepository.frameStepEnabled
        showSeekButtons = SettingsRepository.showSeekButtons
        showPrevNextButtons = SettingsRepository.showPrevNextButtons
        autoHideEnabled = SettingsRepository.autoHideControls
        autoHideSeconds = SettingsRepository.autoHideSeconds
        PlayerTheme.applyBackground(binding.topPanel)
        PlayerTheme.applyBackground(binding.controls)
        PlayerTheme.applyBackground(binding.gestureFeedback)
        updateSpeedButton()
        setupControls()
        setupBackExit()
        initMpv()
        scheduleAutoHide()

        // debug_url 模式：mpv 已在 initMpv 里加载，跳过 SMB 目录列举
        if (!intent.getStringExtra("debug_url").isNullOrEmpty()) return

        // SMB 目录列举是网络操作，放后台线程
        Thread {
            if (destroyed) return@Thread
            val listResult = runCatching { session.list(share, directory) }
            if (destroyed) return@Thread
            listResult.exceptionOrNull()?.let {
                android.util.Log.e("MpvPlayer", "SMB 目录列举失败: smb://$share/$directory", it)
            }
            val entries = listResult.getOrNull().orEmpty()
            android.util.Log.i("MpvPlayer", "SMB 列举到 ${entries.size} 项，share=$share dir=$directory")
            val names = VideoFormats.sortNames(
                entries.filter { !it.isDirectory && VideoFormats.isVideo(it.name) }.map { it.name }
            )
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                videoNames = names
                val idx = if (!targetName.isNullOrEmpty()) {
                    names.indexOfFirst { it.equals(targetName, ignoreCase = true) }
                        .takeIf { it >= 0 } ?: currentIndex
                } else currentIndex
                if (names.isEmpty()) {
                    binding.statusText.text = "该目录没有视频文件"
                    binding.statusText.visibility = android.view.View.VISIBLE
                    binding.loading.visibility = android.view.View.GONE
                    return@runOnUiThread
                }
                currentIndex = idx.coerceIn(0, names.lastIndex)
                loadCurrent()
            }
        }.start()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 系统旋转（不走 recreate 的情况）也要重算字幕边距/字号缩放；
        // 同时丢弃旋转前的手势坐标，避免屏幕方向变化把旧位移当成横滑快进。
        cancelActiveGesture()
        mpv?.let { SubtitleStyle.apply(it, this, reload = false) }
    }

    /** 循环模式：单曲时让 mpv 自身循环当前文件；其余模式在 END_FILE 回调里处理 */
    private fun applyRepeatMode(mode: Int) {
        repeatMode = mode
        runCatching {
            mpv?.setPropertyString("loop-file", if (mode == 0) "inf" else "no")
            mpv?.setPropertyString("loop-playlist", "no")
        }
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.btnSpeed.setOnClickListener { showNormalSpeedDialog() }
        binding.btnPlaylist.setOnClickListener { showPlaylist() }
        binding.btnMore.setOnClickListener { showMoreMenu() }
        binding.btnPlayPause.setOnClickListener {
            mpv?.command(arrayOf("cycle", "pause"))
        }
        binding.btnRew.setOnClickListener { seekBy(-seekStepMs()) }
        binding.btnFfwd.setOnClickListener { seekBy(seekStepMs()) }
        binding.btnPrevVideo.setOnClickListener { switchVideo(currentIndex - 1) }
        binding.btnNextVideo.setOnClickListener { switchVideo(currentIndex + 1) }
        binding.btnOpenFolder.setOnClickListener { openCurrentFolder() }
        // debug 播放使用的临时 serverId 不在仓库里，BrowseActivity 无法定位；隐藏入口
        binding.btnOpenFolder.visibility =
            if (server.id == "mpv-debug") android.view.View.GONE else android.view.View.VISIBLE
        bindFrameStepButton(binding.btnFrameBack, -1)
        bindFrameStepButton(binding.btnFrameForward, 1)
        binding.btnFrameSave.setOnClickListener { saveCurrentFrame() }
        binding.btnReturnSeek.setOnClickListener { returnToPreviousSeek() }
        updateFrameStepButtons()
        applyControlButtonsVisibility()
        binding.timerBadge?.setOnClickListener { settingsPanel?.openTimerPicker() }
        binding.btnDelete.setOnClickListener { confirmDeleteCurrent() }
        binding.btnMove1.setOnClickListener { moveCurrentTo("1") }
        binding.btnMove2.setOnClickListener { moveCurrentTo("2") }
        binding.btnMove3.setOnClickListener { moveCurrentTo("3") }
        // 旋转 = 每次顺时针 90°，四档循环（竖→横→倒竖→倒横），与原版一致。
        // 用于视频方向不对时把手机/画面转到合适朝向，而不只是横竖切换。
        binding.btnRotate.setOnClickListener {
            // 先结束可能还在进行的长按/横滑，避免旋转后旧手势状态复现快进提示
            cancelActiveGesture()
            val current = rotationIndex()
            val next = ROTATION_ORDER[(current + 1) % ROTATION_ORDER.size]
            requestedOrientation = next
            // 不 recreate()：configChanges 已声明 orientation|screenSize，Activity 不会重建，
            // mpv 实例/SMB 句柄/进度全部保留，仅 SurfaceView 重挂载，视频无感切换。
            // 横竖两套布局只是 2dp 边距 + 面板描边的差别，不值得为它整段重载视频。
            PlayerToast.show(this, rotationHint(next))
        }

        // 进度条点击跳转：按下时记住旧位置，并区分「点击」和「拖动」。
        // 点击跳转后显示 3 秒「返回上次位置」；拖动不弹，避免拖一下进度就出现撤销按钮。
        binding.seekBar.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    seekTouchDownX = event.x
                    seekTouchDownY = event.y
                    seekTouchMoved = false
                    seekTouchStartMs = currentPositionMs()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.x - seekTouchDownX) > ViewConfiguration.get(this).scaledTouchSlop ||
                        abs(event.y - seekTouchDownY) > ViewConfiguration.get(this).scaledTouchSlop
                    ) {
                        seekTouchMoved = true
                    }
                }
            }
            false
        }

        binding.seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {
                seekingByUser = true
                if (seekTouchStartMs < 0L) seekTouchStartMs = currentPositionMs()
            }
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {
                val dur = runCatching { mpv?.getPropertyDouble("duration") }.getOrNull() ?: 0.0
                val targetMs = ((seekBar?.progress ?: 0) / 1000.0 * dur * 1000.0).toLong()
                val wasTap = !seekTouchMoved
                val previousMs = seekTouchStartMs
                val p = targetMs / 1000.0
                mpv?.command(arrayOf("seek", p.toString(), "absolute"))
                seekingByUser = false
                scheduleProgressSave()
                if (wasTap && dur > 0.0 && previousMs >= 0L &&
                    abs(targetMs - previousMs) >= RETURN_SEEK_MIN_DELTA_MS
                ) {
                    showReturnSeekButton(previousMs)
                } else {
                    hideReturnSeekButton()
                }
                seekTouchStartMs = -1L
                seekTouchMoved = false
            }
        })

        // 操作控制栏时重置自动隐藏计时，避免拖进度条拖到一半整个菜单消失
        val resetAutoHide = android.view.View.OnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) scheduleAutoHide()
            false
        }
        binding.controls.setOnTouchListener(resetAutoHide)
        binding.topPanel.setOnTouchListener(resetAutoHide)

        // 单击显隐控制栏 / 双击三分区 / 横滑调进度 / 长按临时倍速，全部由手势统一识别
        binding.tapArea.setOnTouchListener { _, event ->
            val action = event.actionMasked
            // 旋转/重建刚发生时丢弃旧坐标系里的残余触摸事件
            if (android.os.SystemClock.elapsedRealtime() < gestureCooldownUntil) {
                pointerDown = false
                return@setOnTouchListener true
            }
            // 旋转前已经按下的手指，其后续 MOVE/UP 仍带旧坐标，必须等新的 ACTION_DOWN
            if (gestureAwaitDown && action != MotionEvent.ACTION_DOWN) return@setOnTouchListener true
            // 缩放平移开启时，双指手势优先（捏合缩放 + 双指拖动平移）
            if (handlePanZoom(event)) {
                gestureDetector.onTouchEvent(event)
                return@setOnTouchListener true
            }
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    gestureAwaitDown = false
                    pointerDown = true
                    if (controlsVisible) scheduleAutoHide()
                    gestureMode = GestureMode.NONE
                    suppressTap = false
                    swipeStartX = event.x
                    swipeStartY = event.y
                    swipeStartPositionMs = currentPositionMs()
                    swipeTargetPositionMs = swipeStartPositionMs
                    swipeStartBrightness = currentWindowBrightness()
                    swipeStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    swipeStartPanX = videoPanX
                    swipeStartPanY = videoPanY
                    handler.removeCallbacks(hideGestureFeedbackRunnable)
                    binding.gestureFeedback.visibility = android.view.View.GONE
                }
                MotionEvent.ACTION_MOVE -> handleGestureMove(event)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pointerDown = false
                    if (isLongPressBoost) stopSpeedBoost()
                    finishSeekGesture(cancelled = action == MotionEvent.ACTION_CANCEL)
                }
            }
            gestureDetector.onTouchEvent(event)
            true // 自己消费，单击/双击由 GestureDetector 回调处理
        }
    }

    /** 帧步进按钮只在开关开启时出现，位置固定在导出帧按钮左侧 */
    private fun updateFrameStepButtons() {
        val visibility = if (frameStepEnabled) android.view.View.VISIBLE else android.view.View.GONE
        binding.btnFrameBack.visibility = visibility
        binding.btnFrameForward.visibility = visibility
    }

    /**
     * 逐帧按钮：单击走一步，长按从系统长按阈值开始连续 stepFrame。
     * 长按监听返回 true 是为了吃掉长按后的抬手 click，避免松手时多走一帧。
     */
    private fun bindFrameStepButton(button: ImageButton, direction: Int) {
        button.setOnClickListener { stepFrame(direction) }
        button.setOnLongClickListener { true }
        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> startFrameRepeat(direction)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopFrameRepeat()
            }
            false
        }
    }

    private fun startFrameRepeat(direction: Int) {
        handler.removeCallbacks(frameRepeatRunnable)
        frameRepeatDirection = direction
        scheduleAutoHide()
        handler.postDelayed(frameRepeatRunnable, ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun stopFrameRepeat() {
        frameRepeatDirection = 0
        handler.removeCallbacks(frameRepeatRunnable)
    }

    /** 进度条点击跳转后，在进度条上方显示 3 秒「返回上次位置」 */
    private fun showReturnSeekButton(previousMs: Long) {
        if (previousMs < 0L) return
        returnSeekPositionMs = previousMs
        binding.btnReturnSeek.visibility = android.view.View.VISIBLE
        // 确保控制栏不会在 3 秒按钮存续期间先自动收起
        scheduleAutoHide()
        handler.removeCallbacks(hideReturnSeekRunnable)
        handler.postDelayed(hideReturnSeekRunnable, RETURN_SEEK_BUTTON_MS)
    }

    private fun hideReturnSeekButton() {
        returnSeekPositionMs = -1L
        binding.btnReturnSeek.visibility = android.view.View.GONE
        handler.removeCallbacks(hideReturnSeekRunnable)
    }

    /** 点击「返回上次位置」：跳回点击进度条之前的位置 */
    private fun returnToPreviousSeek() {
        val targetMs = returnSeekPositionMs
        if (targetMs < 0L) return
        hideReturnSeekButton()
        mpv?.command(arrayOf("seek", (targetMs / 1000.0).toString(), "absolute"))
        scheduleProgressSave()
        PlayerToast.show(this, getString(R.string.player_returned_last_position, formatTime(targetMs)))
    }

    /** 快退/快进、上一个/下一个按钮的显示开关；在 onCreate / onResume / 设置面板内切换后生效 */
    private fun applyControlButtonsVisibility() {
        showSeekButtons = SettingsRepository.showSeekButtons
        showPrevNextButtons = SettingsRepository.showPrevNextButtons
        val seekVisibility = if (showSeekButtons) android.view.View.VISIBLE else android.view.View.GONE
        binding.btnRew.visibility = seekVisibility
        binding.btnFfwd.visibility = seekVisibility
        updatePrevNextButtons()
    }

    /** 多视频才显示上一个/下一个；开关关闭时整组隐藏；到头置灰 */
    private fun updatePrevNextButtons() {
        val visible = showPrevNextButtons && videoNames.size > 1
        val visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
        if (binding.btnPrevVideo.visibility != visibility) binding.btnPrevVideo.visibility = visibility
        if (binding.btnNextVideo.visibility != visibility) binding.btnNextVideo.visibility = visibility
        if (!visible) return

        val hasPrev = currentIndex > 0
        val hasNext = currentIndex + 1 < videoNames.size
        binding.btnPrevVideo.isEnabled = hasPrev
        binding.btnNextVideo.isEnabled = hasNext
        binding.btnPrevVideo.alpha = if (hasPrev) 1f else 0.35f
        binding.btnNextVideo.alpha = if (hasNext) 1f else 0.35f
    }

    /** mpv 原生逐帧命令；执行后 mpv 会停在目标帧 */
    private fun stepFrame(direction: Int) {
        val command = if (direction < 0) "frame-back-step" else "frame-step"
        mpv?.command(arrayOf(command))
    }

    /** 从 mpv 读当前播放位置（秒→毫秒） */
    private fun currentPositionMs(): Long =
        ((runCatching { mpv?.getPropertyDouble("time-pos") }.getOrNull() ?: 0.0) * 1000).toLong()

    /** 判定手势主轴：横滑调进度；纵滑按设置开关注入左右分区调亮度/音量（与原版一致） */
    private fun handleGestureMove(event: MotionEvent) {
        val dx = event.x - swipeStartX
        val dy = event.y - swipeStartY
        if (gestureMode == GestureMode.NONE) {
            val absX = abs(dx)
            val absY = abs(dy)
            if (absX <= swipeActivateDistancePx && absY <= swipeActivateDistancePx) return
            if (panZoomEnabled && videoZoom > 0.01f) {
                // 已放大：单指拖动优先用于平移画面，不再触发进度/亮度手势
                gestureMode = GestureMode.PAN
            } else {
                gestureMode = when {
                    absX > swipeActivateDistancePx && absX > absY -> GestureMode.SEEK
                    !zoneVolumeBrightnessEnabled -> return
                    absY > swipeActivateDistancePx && absY > absX -> {
                        val width = binding.tapArea.width.toFloat().takeIf { it > 0f }
                            ?: resources.displayMetrics.widthPixels.toFloat()
                        if (swipeStartX < width / 2f) GestureMode.BRIGHTNESS else GestureMode.VOLUME
                    }
                    else -> return
                }
            }
            suppressTap = true
            if (isLongPressBoost) stopSpeedBoost()
        }
        if (gestureMode == GestureMode.PAN) {
            updatePanGesture(event)
            return
        }
        if (gestureMode == GestureMode.BRIGHTNESS || gestureMode == GestureMode.VOLUME) {
            updateLevelGesture(event)
            return
        }
        updateSeekPreview(event)
    }

    /** 左右分区纵滑：左半屏调当前 Activity 亮度，右半屏调媒体音量 */
    private fun updateLevelGesture(event: MotionEvent) {
        val height = binding.tapArea.height.toFloat().coerceAtLeast(1f)
        val delta = (swipeStartY - event.y) / height
        if (gestureMode == GestureMode.BRIGHTNESS) {
            val brightness = (swipeStartBrightness + delta).coerceIn(0.02f, 1f)
            window.attributes = window.attributes.apply { screenBrightness = brightness }
            binding.gestureFeedback.text = "亮度 ${(brightness * 100).roundToInt()}%"
        } else {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val volume = (swipeStartVolume + delta * max).roundToInt().coerceIn(0, max)
            if (volume != audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
            }
            binding.gestureFeedback.text = "音量 ${(volume.toFloat() / max * 100).roundToInt()}%"
        }
        binding.gestureFeedback.visibility = android.view.View.VISIBLE
    }

    private fun currentWindowBrightness(): Float {
        val w = window.attributes.screenBrightness
        if (w >= 0f) return w
        return runCatching {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        }.getOrDefault(0.5f)
    }

    /** 横滑：按位移非线性估算目标位置，松手前只预览、不真正 seek（与原版一致） */
    private fun updateSeekPreview(event: MotionEvent) {
        val dx = event.x - swipeStartX
        val durationMs = ((runCatching { mpv?.getPropertyDouble("duration") }.getOrNull() ?: 0.0) * 1000).toLong()
        val dist = abs(dx)
        val width = binding.tapArea.width.toFloat().coerceAtLeast(1f)
        // 滑满一屏约跳 1/10 时长，加速项再补 1/20，长视频也能快速定位
        val baseRate: Float
        val accel: Float
        if (durationMs > 0L) {
            baseRate = durationMs / (width * 10f)
            accel = durationMs / (width * width * 10f)
        } else {
            baseRate = 60f
            accel = 0.01f
        }
        val offsetMs = (baseRate * dist + accel * dist * dist / 2f) * if (dx >= 0f) 1f else -1f
        val target = swipeStartPositionMs + offsetMs.toLong()
        swipeTargetPositionMs = if (durationMs > 0L) target.coerceIn(0L, durationMs) else target.coerceAtLeast(0L)
        val deltaSec = (swipeTargetPositionMs - swipeStartPositionMs) / 1000
        val sign = if (deltaSec >= 0) "+" else "-"
        binding.gestureFeedback.text = "$sign${abs(deltaSec)} 秒\n${formatTime(swipeTargetPositionMs)}"
        binding.gestureFeedback.visibility = android.view.View.VISIBLE
    }

    /** 旋转/重建/离开页面前彻底清掉手势状态，避免旧坐标被当成横滑快进 */
    private fun cancelActiveGesture() {
        if (isLongPressBoost) stopSpeedBoost()
        pointerDown = false
        gestureMode = GestureMode.NONE
        handler.removeCallbacks(hideGestureFeedbackRunnable)
        binding.gestureFeedback.visibility = android.view.View.GONE
        gestureAwaitDown = true
        gestureCooldownUntil = android.os.SystemClock.elapsedRealtime() + 250L
    }

    /** 松手后一次性提交横滑目标，避免连续 seek 拖慢 SMB 网络流 */
    private fun finishSeekGesture(cancelled: Boolean) {
        val finished = gestureMode
        if (finished == GestureMode.SEEK && !cancelled) {
            val dur = ((runCatching { mpv?.getPropertyDouble("duration") }.getOrNull() ?: 0.0) * 1000).toLong()
            val target = if (dur > 0L) swipeTargetPositionMs.coerceIn(0L, dur) else swipeTargetPositionMs
            mpv?.command(arrayOf("seek", (target / 1000.0).toString(), "absolute"))
            scheduleProgressSave()
        }
        gestureMode = GestureMode.NONE
        if (finished != GestureMode.NONE) {
            handler.removeCallbacks(hideGestureFeedbackRunnable)
            handler.postDelayed(hideGestureFeedbackRunnable, 450L)
        }
    }

    /** 双指缩放/平移：开启缩放平移后优先消费双指手势，避免误触进度/亮度 */
    private fun handlePanZoom(event: MotionEvent): Boolean {
        if (!panZoomEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> twoFingerActive = false
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    twoFingerActive = true
                    twoStartSpan = pointerSpan(event)
                    twoStartFocusX = (event.getX(0) + event.getX(1)) / 2f
                    twoStartFocusY = (event.getY(0) + event.getY(1)) / 2f
                    twoStartZoom = videoZoom
                    twoStartPanX = videoPanX
                    twoStartPanY = videoPanY
                    suppressTap = true
                    gestureMode = GestureMode.NONE
                    if (isLongPressBoost) stopSpeedBoost()
                    binding.gestureFeedback.visibility = android.view.View.GONE
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFingerActive) {
                    if (event.pointerCount >= 2) {
                        val span = pointerSpan(event).coerceAtLeast(1f)
                        val scale = (span / twoStartSpan.coerceAtLeast(1f)).coerceIn(0.2f, 8f)
                        val zoom = (twoStartZoom + log2(scale)).coerceIn(0f, 2.5f)
                        videoZoom = zoom
                        if (zoom <= 0.01f) {
                            videoPanX = 0f
                            videoPanY = 0f
                        } else {
                            val w = binding.tapArea.width.toFloat().coerceAtLeast(1f)
                            val h = binding.tapArea.height.toFloat().coerceAtLeast(1f)
                            val focusX = (event.getX(0) + event.getX(1)) / 2f
                            val focusY = (event.getY(0) + event.getY(1)) / 2f
                            videoPanX = (twoStartPanX + (focusX - twoStartFocusX) / w)
                                .coerceIn(-1.5f, 1.5f)
                            videoPanY = (twoStartPanY + (focusY - twoStartFocusY) / h)
                                .coerceIn(-1.5f, 1.5f)
                        }
                        applyVideoTransform()
                    }
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (twoFingerActive) return true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (twoFingerActive) {
                    twoFingerActive = false
                    suppressTap = true
                    return true
                }
            }
        }
        return false
    }

    private fun pointerSpan(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 1f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun log2(v: Float): Float =
        (Math.log(v.toDouble().coerceAtLeast(1e-4)) / Math.log(2.0)).toFloat()

    /** 放大后单指拖动平移画面 */
    private fun updatePanGesture(event: MotionEvent) {
        val w = binding.tapArea.width.toFloat().coerceAtLeast(1f)
        val h = binding.tapArea.height.toFloat().coerceAtLeast(1f)
        videoPanX = (swipeStartPanX + (event.x - swipeStartX) / w).coerceIn(-1.5f, 1.5f)
        videoPanY = (swipeStartPanY + (event.y - swipeStartY) / h).coerceIn(-1.5f, 1.5f)
        applyVideoTransform()
    }

    private fun applyVideoTransform() {
        val m = mpv ?: return
        runCatching {
            m.setPropertyDouble("video-zoom", videoZoom.toDouble())
            m.setPropertyDouble("video-pan-x", videoPanX.toDouble())
            m.setPropertyDouble("video-pan-y", videoPanY.toDouble())
        }
    }

    private fun resetPanZoom() {
        videoZoom = 0f
        videoPanX = 0f
        videoPanY = 0f
        applyVideoTransform()
    }

    /** 双击中间区：播放/暂停切换 */
    private fun togglePlayPause() {
        val m = mpv ?: return
        val playing = runCatching { m.getPropertyBoolean("pause") }.getOrNull() == false
        m.command(arrayOf("cycle", "pause"))
        binding.gestureFeedback.text = if (playing) "暂停" else "播放"
        binding.gestureFeedback.visibility = android.view.View.VISIBLE
        handler.removeCallbacks(hideGestureFeedbackRunnable)
        handler.postDelayed(hideGestureFeedbackRunnable, 450L)
    }

    /** 当前物理朝向在四档循环里的下标：0 竖 / 90 横 / 180 倒竖 / 270 倒横 */
    private fun rotationIndex(): Int {
        val requested = requestedOrientation
        val known = ROTATION_ORDER.indexOf(requested)
        if (known >= 0) return known
        // 未显式锁定方向时，用当前 Activity 的配置方向判断，不能拿设备物理 rotation：
        // 模拟器/平板可能机身是横的、应用窗口仍是竖的，否则第一次点旋转会直接跳到倒竖。
        return if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) 1 else 0
    }

    private fun rotationHint(orientation: Int): String = when (orientation) {
        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "已旋转 90°：横屏"
        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT -> "已旋转 90°：倒置竖屏"
        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE -> "已旋转 90°：倒置横屏"
        else -> "已旋转 90°：竖屏"
    }

    /**
     * 播放页两次返回才退回：第一次提示，2 秒内第二次 finish() 只退播放页
     * （不关应用，避免回到主页后又叠加主页的双返回直接退出）。
     */
    private fun setupBackExit() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            private var lastBackMs = 0L
            override fun handleOnBackPressed() {
                val now = System.currentTimeMillis()
                if (now - lastBackMs < 2_000L) {
                    destroyed = true // 先标记，让随后触发的 surfaceDestroyed 跳过 detachSurface 避免 vo 崩溃
                    finish()
                } else {
                    lastBackMs = now
                    PlayerToast.show(this@MpvPlayerActivity, "再按一次返回")
                }
            }
        })
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        binding.controls.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
        binding.topPanel.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
        scheduleAutoHide()
    }

    /** 控制栏可见时按设置延时自动收起；操作控件会重置计时 */
    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        if (controlsVisible && autoHideEnabled) {
            var delayMs = autoHideSeconds.coerceIn(1, 20) * 1000L
            // 「返回上次位置」按钮需要完整显示 3 秒；自动收栏设置更短时延后到 3 秒
            if (returnSeekPositionMs >= 0L && delayMs < RETURN_SEEK_BUTTON_MS) {
                delayMs = RETURN_SEEK_BUTTON_MS
            }
            handler.postDelayed(autoHideRunnable, delayMs)
        }
    }

    private fun initMpv() {
        // 调试入口：直接播 HTTP 源，跳过 SMB/代理，用于验证 mpv + 工具栏（Range 链路等价）
        val debugUrl = intent.getStringExtra("debug_url")
        if (!debugUrl.isNullOrEmpty()) {
            videoNames = listOf(debugUrl.substringAfterLast('/').substringBefore('?'))
            currentIndex = 0
        }
        val surfaceView = binding.mpvSurface
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                android.util.Log.i("MpvPlayer", "surfaceCreated -> attachSurface")
                mpv?.attachSurface(holder.surface)
                surfaceReady = true
                // 挂起的 loadfile（SMB register 比 surface 先完成时）在这里补发
                pendingLoad?.let { (url, resumeMs, startPaused) ->
                    pendingLoad = null
                    doLoadFile(url, resumeMs, startPaused)
                }
                if (videoNames.isNotEmpty() && pendingLoad == null && currentToken == null) loadCurrent()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // 旋转/尺寸变化时把画布尺寸同步给 mpv：vo 的 android-surface-size 一旦非 0
                // 就优先于 ANativeWindow 的尺寸，不更新会让旋转后仍按旧尺寸算黑边，画面比例错乱。
                if (width > 0 && height > 0) {
                    mpv?.setPropertyString("android-surface-size", "${width}x${height}")
                }
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                // 关键：Activity 正在销毁/返回/切后台时不要 detachSurface——libmpv 的 vo 线程仍持有
                // 这个 surface，detach 会把 native window 置 0，vo 线程随后断言 WinID!=0 失败
                // 触发 SIGABRT，表现为「返回主页后过一会整个应用跳出」。
                // 销毁路径交给 onDestroy 里的 mpv.destroy() 统一清理；后台回来由新的
                // surfaceCreated -> attachSurface 接管。
                if (destroyed || isFinishing || windowInBackground) return
                mpv?.detachSurface()
            }
        })

        try {
            val instance = MPVLib.create(this)!!
            mpv = instance
            // 硬解(MediaCodec)在这个 AAR + HTTP 流下拿不到 native_window（video=eof 无画面）。
            // 默认软解保证兼容；设置里可切 no / auto / mediacodec-copy，下次打开视频生效。
            instance.setOptionString("hwdec", SettingsRepository.hwdecMode)
            instance.setOptionString("keep-open", "yes")
            instance.setOptionString("osd-level", "1") // 只允许字幕 OSD，不显示 mpv 原生状态文字
            SubtitleStyle.applyOptions(instance, this)
            instance.init()
            // keep-open=yes 时自然播完不会卸载文件、不会发 END_FILE，只会暂停并把 eof-reached 置 true，
            // 必须观察这个属性才能感知“播完了”，否则顺序/随机永远不会自动播下一集
            instance.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            applyRepeatMode(repeatMode)
            SubtitleStyle.apply(instance, this, reload = false)
            addMpvObserver(instance)
            proxy = SmbHttpProxy.create().also { it.start() }
            if (!tickerPosted) {
                tickerPosted = true
                handler.post(ticker)
            }
        } catch (t: Throwable) {
            binding.statusText.text = "mpv 初始化失败：${t.message}"
            binding.statusText.visibility = android.view.View.VISIBLE
            binding.loading.visibility = android.view.View.GONE
        }
    }

    private fun addMpvObserver(instance: MPVLib) {
        instance.addObserver(object : MPVLib.EventObserver {
            override fun eventProperty(property: String) {}
            override fun eventProperty(property: String, value: Long) {}
            override fun eventProperty(property: String, value: Boolean) {
                // 自然播完信号：keep-open=yes 下 mpv 停在最后一帧并置 eof-reached=true
                if (property == "eof-reached" && value) {
                    handler.post { handlePlaybackEnd() }
                }
            }
            override fun eventProperty(property: String, value: Double) {}
            override fun eventProperty(property: String, value: String) {}
            override fun event(event: Int) {
                if (destroyed) return // 销毁中忽略 mpv 内部线程的回调，避免延迟崩溃
                if (event == MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG) {
                    if (!videoReady) {
                        videoReady = true
                        if (loadStartedMs > 0L) {
                            android.util.Log.i(
                                "MpvPlayer",
                                "video output reconfigured after ${System.currentTimeMillis() - loadStartedMs} ms"
                            )
                        }
                    }
                    runOnUiThread { if (!destroyed) binding.loading.visibility = android.view.View.GONE }
                    return
                }
                if (event == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) {
                    // 注意：不能在 mpv 的事件线程里同步调 mpv API，否则会死锁把 UI 一起卡住
                    handler.post {
                        runCatching {
                            instance.setPropertyString(
                                "sid",
                                if (SettingsRepository.autoLoadSubtitles) "1" else "no"
                            )
                            // loop-file 是按文件生效的属性，loadfile 会被重置；每次新文件加载完成都按当前模式重设，
                            // 保证单曲模式切集后仍由 mpv 自身无缝循环
                            instance.setPropertyString("loop-file", if (repeatMode == 0) "inf" else "no")
                            instance.setPropertyString("loop-playlist", "no")
                        }
                        // 新文件真正加载完成后再切换进度归属，避免加载期间把旧 time-pos 存到新路径
                        if (pendingPlaybackPath.isNotEmpty()) {
                            playbackPath = pendingPlaybackPath
                            pendingPlaybackPath = ""
                            // 新文件的进度基准从 0 开始算，避免沿用旧文件较大的 lastSaveMs
                            lastSaveMs = 0L
                            lastPlaying = null
                        }
                    }
                    return
                }
                if (event != MPVLib.MpvEvent.MPV_EVENT_END_FILE) return
                // 真正卸载文件（出错、stop 等）时仍会发 END_FILE；与 eof-reached 走同一入口，
                // 由 handlePlaybackEnd 内的节流避免两种信号重复触发
                handler.post { handlePlaybackEnd() }
            }
        })
    }

    /**
     * 统一的「当前集播放结束」处理入口（主线程）。
     * 两个触发源：
     * - eof-reached 属性变为 true：keep-open=yes 下自然播完的唯一信号（不会发 END_FILE）；
     * - MPV_EVENT_END_FILE：文件被卸载（出错/外部 stop 等）。
     */
    private fun handlePlaybackEnd() {
        if (destroyed) return
        // loadfile replace 切集时旧文件也会发 END_FILE / eof-reached，必须忽略，
        // 否则点播放列表选一集会连锁跳到后面的集。
        // 删除/移动前的主动 stop 同理：不能在这里自动跳到下一集，
        // 否则会先短暂播放别的视频，等删除完成后再跳一次。
        if (suppressEndFile || remoteOpInProgress) return
        val now = System.currentTimeMillis()
        if (now - lastEndFileMs < 1500L) return // 短片 eof 连锁节流
        lastEndFileMs = now
        // 区分「自然播完」和「SMB 流中断导致的提前 EOF」：
        // keep-open=yes 下两者都表现为 eof-reached=true，但后者 time-pos 远小于 duration。
        // 若当成自然播完，就会停在当前文件末尾——按播放没反应，只能手动关视频重开。
        val m = mpv
        val pos = runCatching { m?.getPropertyDouble("time-pos") }.getOrNull() ?: 0.0
        val dur = runCatching { m?.getPropertyDouble("duration") }.getOrNull() ?: 0.0
        if (dur > 0.0 && pos < dur - 2.0) {
            logError("播放中断（疑似 SMB 流断开）：time-pos=${pos}s / duration=${dur}s")
            if (now - lastErrorRecoveryMs >= 30_000L) {
                lastErrorRecoveryMs = now
                saveCurrentProgress()
                // 重建 SMB 连接并从断点续播，等价于用户手动关视频重开，但无感
                loadCurrent(startPaused = false)
            } else {
                PlayerToast.show(this, "播放中断，请检查网络后重试")
            }
            return
        }
        // 按循环模式决定是否自动播下一个：
        // 0 单曲（mpv loop-file=inf 兜底重播）/ 1 顺序 / 2 随机 / 3 播完停止
        when (repeatMode) {
            1 -> if (videoNames.size > 1 && currentIndex < videoNames.lastIndex) {
                saveCurrentProgress()
                currentIndex++
                // 自然播完自动连播：不受 keep-open 在 EOF 的临时 pause 影响
                loadCurrent(startPaused = false)
            } else {
                saveCurrentProgress()
            }
            2 -> if (videoNames.size > 1) {
                val candidates = videoNames.indices.filter { it != currentIndex }
                if (candidates.isNotEmpty()) {
                    saveCurrentProgress()
                    currentIndex = candidates.random()
                    loadCurrent(startPaused = false)
                } else {
                    saveCurrentProgress()
                }
            }
            0 -> if (videoNames.size == 1 || currentIndex in videoNames.indices) {
                saveCurrentProgress()
                loadCurrent(startPaused = false)
            }
            3 -> saveCurrentProgress()
            else -> Unit
        }
    }

    /** 当前 mpv 是否处于暂停；用于切集时把播放/暂停状态带到下一个视频 */
    private fun isPausedNow(): Boolean =
        runCatching { mpv?.getPropertyBoolean("pause") }.getOrNull() == true

    /**
     * 加载当前集。
     * [startPaused] 为空时继承当前播放/暂停状态；自然播完触发的自动连播显式传 false，
     * 避免 keep-open 在 EOF 设置的临时 pause 把下一集也停住。
     */
    private fun loadCurrent(startPaused: Boolean? = null) {
        if (videoNames.isEmpty() || currentIndex !in videoNames.indices) return
        val m = mpv ?: return
        val inheritPaused = startPaused ?: isPausedNow()
        val name = videoNames[currentIndex]
        val generation = ++loadGeneration

        // 调试：直接 HTTP 源，不经过 SMB 代理
        val debugUrl = intent.getStringExtra("debug_url")
        if (!debugUrl.isNullOrEmpty()) {
            binding.tvTitle.text = name
            if (surfaceReady) doLoadFile(debugUrl, 0L, inheritPaused)
            else pendingLoad = Triple(debugUrl, 0L, inheritPaused)
            return
        }

        val p = proxy ?: return

        val path = if (directory.isBlank()) name else directory.trim('/') + "/" + name
        currentPath = path
        binding.tvTitle.text = name
        binding.loading.visibility = android.view.View.VISIBLE
        binding.statusText.visibility = android.view.View.GONE
        lastSaveMs = 0L

        // register() 内部 openAt 是网络操作，必须在后台线程做，否则 NetworkOnMainThreadException
        Thread {
            if (destroyed) return@Thread
            val token = runCatching { p.register(session, share, path) }.getOrElse { e ->
                if (destroyed || generation != loadGeneration || currentPath != path) return@Thread
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    binding.loading.visibility = android.view.View.GONE
                    binding.statusText.text = "打开 SMB 文件失败：${e.message}"
                    binding.statusText.visibility = android.view.View.VISIBLE
                }
                return@Thread
            }
            runOnUiThread {
                if (destroyed) {
                    Thread { p.unregister(token) }.start()
                    return@runOnUiThread
                }
                // 用户在 register 期间又点了下一集：丢弃这一轮，避免旧文件晚到后覆盖新文件
                if (generation != loadGeneration || currentPath != path) {
                    Thread { p.unregister(token) }.start()
                    return@runOnUiThread
                }
                val previousToken = currentToken
                currentToken = token
                val resumeMs = PlaybackProgressRepository.get(server.id, share, path)?.resumePositionMs ?: 0L
                val url = p.url(token)
                android.util.Log.i("MpvPlayer", "register done, surfaceReady=$surfaceReady, pendingLoad=$pendingLoad")
                if (surfaceReady) doLoadFile(url, resumeMs, inheritPaused)
                else pendingLoad = Triple(url, resumeMs, inheritPaused)
                // 关旧句柄可能被旧 HTTP 流的读线程拖住，不能放在主线程；新文件已经开始加载
                if (previousToken != null) {
                    Thread { p.unregister(previousToken) }.start()
                }
            }

            // 同名字幕（mpv 自带 libass 渲染，比自绘层效果好）；可在设置里关闭自动加载
            if (generation != loadGeneration || destroyed) return@Thread
            if (SettingsRepository.autoLoadSubtitles && !destroyed) {
                val base = name.substringBeforeLast('.')
                val subName = listOf("srt", "ass", "ssa", "vtt")
                    .mapNotNull { ext ->
                        try {
                            session.list(share, directory).firstOrNull {
                                !it.isDirectory && it.name.substringBeforeLast('.')
                                    .equals(base, ignoreCase = true) &&
                                    it.name.substringAfterLast('.').equals(ext, ignoreCase = true)
                            }?.name
                        } catch (_: Exception) { null }
                    }.firstOrNull()
                if (!subName.isNullOrEmpty() && !destroyed) {
                    val subPath = if (directory.isBlank()) subName else directory.trim('/') + "/" + subName
                    runCatching {
                        val subToken = p.register(session, share, subPath)
                        m.command(arrayOf("sub-add", p.url(subToken), "select"))
                    }
                }
            }
        }.start()
    }

    /** 真正下发 loadfile：设置 start 并按调用方状态决定播放还是暂停。要求 surface 已 attach。 */
    private fun doLoadFile(url: String, resumeMs: Long, startPaused: Boolean) {
        val m = mpv ?: return
        android.util.Log.i("MpvPlayer", "doLoadFile surfaceReady=$surfaceReady url=$url")
        // 切集/列表点选期间屏蔽 END_FILE，避免 loadfile replace 的旧文件结束事件连锁跳集
        suppressEndFile = true
        // 删除/移动完成后的新文件已经开始装载，旧 stop 的 END_FILE 不再需要继续拦截
        remoteOpInProgress = false
        loadFileAtMs = System.currentTimeMillis()
        loadStartedMs = loadFileAtMs
        videoReady = false
        lastPlaying = null
        pendingPlaybackPath = currentPath
        stopFrameRepeat()
        hideReturnSeekButton()
        if (resumeMs > 0L) m.setOptionString("start", (resumeMs / 1000.0).toString())
        else m.setOptionString("start", "0")
        // 倍速在切集时继承常驻值（与原版一致）
        isLongPressBoost = false
        m.setPropertyDouble("speed", normalSpeed.toDouble())
        updateSpeedButton()
        m.command(arrayOf("loadfile", url, "replace"))
        // libmpv 的 pause 是全局属性。上一集暂停时切集要保持暂停；正常自动连播则恢复播放。
        if (startPaused) {
            m.command(arrayOf("set", "pause", "yes"))
        } else {
            m.command(arrayOf("set", "pause", "no"))
        }
    }

    /** 顶栏文件夹按钮：退出播放页，回到当前视频所在的 SMB 目录 */
    private fun openCurrentFolder() {
        if (!this::server.isInitialized || server.id == "mpv-debug") {
            PlayerToast.show(this, "当前为调试播放，无法打开共享文件夹")
            return
        }
        saveCurrentProgress()
        val intent = BrowseActivity.intent(
            context = this,
            serverId = server.id,
            startPath = directory,
            startShare = share,
            exactStartPath = true,
        )
        // BrowseActivity 已在播放页下方：清掉播放页并在同一任务里重建 Browse，避免叠两层
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        startActivity(intent)
    }

    /** reex 风格播放列表：右侧半透明抽屉，序号 + 文件名，当前项蓝色高亮 */
    private fun showPlaylist() {
        if (videoNames.isEmpty()) return
        val d = Dialog(this, R.style.MpvSettingsDialog)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(R.layout.dialog_mpv_playlist)
        d.window?.let { w ->
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            w.setDimAmount(0f)
            // 播放页处于沉浸式，弹窗也要同步隐藏状态栏/导航栏
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        val scrim = d.findViewById<android.view.View>(R.id.playlist_scrim)
        scrim.setOnClickListener { d.dismiss() }
        d.setOnDismissListener {
            setControlsVisible(true)
            @Suppress("DEPRECATION")
            window?.decorView?.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        d.setOnShowListener {
            @Suppress("DEPRECATION")
            d.window?.decorView?.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        setControlsVisible(false)
        // 面板宽度 = 屏幕 55%，右对齐
        val dm = android.util.DisplayMetrics()
        resources.displayMetrics.let { dm.setTo(it) }
        PlayerTheme.applyBackground(d.findViewById(R.id.playlist_panel))
        d.findViewById<android.view.View>(R.id.playlist_panel)?.layoutParams?.let { lp ->
            lp.width = (dm.widthPixels * 0.55f).toInt()
            d.findViewById<android.view.View>(R.id.playlist_panel)?.layoutParams = lp
        }

        val container = d.findViewById<LinearLayout>(R.id.playlist_container)
        videoNames.forEachIndexed { idx, name ->
            val row = TextView(this).apply {
                text = "${idx + 1}.  $name"
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE // 长文件名中间省略（与顶栏一致）
                setTextColor(if (idx == currentIndex) getColor(R.color.player_accent) else Color.WHITE)
                background = if (idx == currentIndex) getDrawable(R.drawable.bg_hint_pill) else null
                gravity = android.view.Gravity.CENTER_VERTICAL
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 4
                layoutParams = lp
                setPadding(12, 20, 12, 20)
                isClickable = true
                setOnClickListener {
                    d.dismiss()
                    if (idx != currentIndex) {
                        // 播放列表切集也先保存旧视频进度
                        saveCurrentProgress()
                        currentIndex = idx
                        loadCurrent()
                    }
                }
            }
            container.addView(row)
        }
        d.show()
        // 打开时滚动到正在播放的条目（布局测量完成后再滚）
        d.findViewById<android.widget.ScrollView>(R.id.playlist_scroller)?.post {
            container.getChildAt(currentIndex)?.let { row ->
                val scroller = d.findViewById<android.widget.ScrollView>(R.id.playlist_scroller) ?: return@post
                // 让当前项居中：行顶部 - (可视高度 - 行高)/2
                val target = row.top - (scroller.height - row.height) / 2
                scroller.smoothScrollTo(0, target.coerceAtLeast(0))
            }
        }
    }

    /** 更多按钮：打开 reex 风格设置面板 */
    private fun showMoreMenu() {
        val m = mpv ?: return
        if (settingsPanel == null) {
            settingsPanel = MpvSettingsPanel(
                activity = this,
                mpv = m,
                onSpeedChanged = { spd ->
                    normalSpeed = spd
                    SettingsRepository.normalSpeed = spd
                    updateSpeedButton()
                },
                getSpeed = { normalSpeed },
                onRepeatModeChanged = {
                    applyRepeatMode(it)
                    SettingsRepository.repeatMode = it
                },
                onPanModeChanged = { enabled ->
                    panZoomEnabled = enabled
                    if (!enabled) resetPanZoom()
                },
                onFrameStepChanged = { enabled ->
                    frameStepEnabled = enabled
                    updateFrameStepButtons()
                    PlayerToast.show(
                        this,
                        if (enabled) "帧步进开启：导出帧左侧显示逐帧按钮" else "帧步进关闭：隐藏逐帧按钮"
                    )
                },
                onControlButtonsChanged = { applyControlButtonsVisibility() },
                onAutoHideChanged = { enabled, seconds ->
                    autoHideEnabled = enabled
                    autoHideSeconds = seconds
                    scheduleAutoHide()
                },
                onThemeOpacityChanged = {
                    PlayerTheme.applyBackground(binding.topPanel)
                    PlayerTheme.applyBackground(binding.controls)
                    PlayerTheme.applyBackground(binding.gestureFeedback)
                },
                onClosed = { setControlsVisible(true) },
            )
        }
        setControlsVisible(false) // 面板打开时隐藏控制栏，避免半透明面板透出控制栏重叠
        settingsPanel?.show()
    }

    /** 常驻倍速选择：深色弹窗 + 0.25 步进滑块 + 常用倍速快捷，应用到当前和后续视频 */
    private fun showNormalSpeedDialog() {
        val view = android.view.LayoutInflater.from(this).inflate(R.layout.dialog_mpv_speed, null)
        val d = Dialog(this, R.style.MpvSettingsDialog)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(view)
        val dm = android.util.DisplayMetrics()
        resources.displayMetrics.let { dm.setTo(it) }
        d.window?.let { w ->
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            w.setDimAmount(0f)
            // 播放页是沉浸式的，弹窗窗口默认会带出状态栏，这里同步隐藏
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        view.findViewById<android.view.View>(R.id.speed_panel)?.layoutParams?.let { lp ->
            lp.width = minOf((dm.widthPixels * 0.84f).toInt(), (340 * dm.density).toInt())
            view.findViewById<android.view.View>(R.id.speed_panel)?.layoutParams = lp
        }
        PlayerTheme.applyBackground(view.findViewById(R.id.speed_panel))
        view.findViewById<android.view.View>(R.id.speed_scrim)?.setOnClickListener { d.dismiss() }

        // 与透明设置面板一致的 0.25 步进：index 0=0.25x .. 39=10.0x
        val step = 0.25f
        val maxIdx = 39
        val presets = floatArrayOf(0.3f, 0.5f, 1.0f, 1.5f, 2.0f, 3.0f, 4.0f)
        val presetIds = listOf(
            R.id.dlg_speed_preset_0, R.id.dlg_speed_preset_1, R.id.dlg_speed_preset_2, R.id.dlg_speed_preset_3,
            R.id.dlg_speed_preset_4, R.id.dlg_speed_preset_5, R.id.dlg_speed_preset_6,
        )
        val seek = view.findViewById<android.widget.SeekBar>(R.id.dlg_speed_seek)
        val tvValue = view.findViewById<TextView>(R.id.dlg_speed_value)

        fun applyValue(sp: Float, idx: Int) {
            val i = idx.coerceIn(0, maxIdx)
            seek.progress = i
            tvValue.text = String.format("%.2fx", sp)
            normalSpeed = sp
            SettingsRepository.normalSpeed = sp
            if (!isLongPressBoost) mpv?.setPropertyDouble("speed", sp.toDouble())
            updateSpeedButton()
            presetIds.forEachIndexed { pi, id ->
                val tv = view.findViewById<TextView>(id) ?: return@forEachIndexed
                val hit = abs(sp - presets[pi]) < 0.01f
                tv.setTextColor(if (hit) getColor(R.color.player_accent) else Color.WHITE)
            }
        }
        fun apply(idx: Int) {
            val i = idx.coerceIn(0, maxIdx)
            applyValue(step * (i + 1), i)
        }

        seek.progress = ((normalSpeed / step).roundToInt() - 1).coerceIn(0, maxIdx)
        apply(seek.progress)
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) apply(p) }
            override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar?) {}
        })
        view.findViewById<android.view.View>(R.id.dlg_speed_minus).setOnClickListener { apply(seek.progress - 1) }
        view.findViewById<android.view.View>(R.id.dlg_speed_plus).setOnClickListener { apply(seek.progress + 1) }
        presetIds.forEachIndexed { i, id ->
            view.findViewById<android.view.View>(id)?.setOnClickListener {
                applyValue(presets[i], (presets[i] / step).roundToInt() - 1)
            }
        }
        view.findViewById<android.view.View>(R.id.dlg_speed_done)?.setOnClickListener { d.dismiss() }
        d.setOnDismissListener {
            @Suppress("DEPRECATION")
            window?.decorView?.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        d.setOnShowListener {
            @Suppress("DEPRECATION")
            d.window?.decorView?.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        d.show()
    }

    /** 长按临时倍速：用设置页的「长按倍速」值，松手恢复到常驻倍速 */
    private fun startSpeedBoost() {
        val m = mpv ?: return
        isLongPressBoost = true
        val boost = SettingsRepository.playbackSpeed
        m.setPropertyDouble("speed", boost.toDouble())
        // mpv 改 speed 只更新 scaletempo2 的节奏，不会清空 AudioTrack 里已缓存的旧倍速音频；
        // 不清空的话松手后会先把旧倍速音频播完才回到新倍速（video-sync=audio 画面也跟着旧速）。
        // 用「暂停/恢复」触发 ao_reset（AudioTrack.pause+flush）轻量冲刷，而不是 ao-reload
        // （销毁重建 AudioTrack，要几百毫秒静音）。
        flushAudioBuffer()
        binding.tvSpeedHint.text = "${boost}x"
        binding.tvSpeedHint.visibility = android.view.View.VISIBLE
    }

    private fun stopSpeedBoost() {
        isLongPressBoost = false
        binding.tvSpeedHint.visibility = android.view.View.GONE
        mpv?.setPropertyDouble("speed", normalSpeed.toDouble())
        flushAudioBuffer()
    }

    /**
     * 轻量冲刷音频缓冲：暂停再恢复会让 mpv 走 ao_reset（AudioTrack.pause + flush，
     * 保留 AudioTrack 对象、不重建），把旧倍速的缓存音频丢掉，新倍速立即生效。
     * 比 ao-reload（uninit + init 重建 AudioTrack）快得多，几乎没有静音/卡顿。
     */
    private fun flushAudioBuffer() {
        val m = mpv ?: return
        // 暂停态没有在播的旧倍速音频，无需冲刷；且避免把用户手动暂停的状态带活。
        val playing = runCatching { m.getPropertyBoolean("pause") }.getOrNull() == false
        if (!playing) return
        runCatching {
            m.command(arrayOf("set", "pause", "yes"))
            m.command(arrayOf("set", "pause", "no"))
        }
    }

    private fun updateSpeedButton() {
        binding.btnSpeed.text = getString(R.string.settings_speed_value, normalSpeed)
    }

    /** 当前快退/快进步长（毫秒），从播放设置读取，默认 5 秒 */
    private fun seekStepMs(): Long = SettingsRepository.seekStepSeconds * 1000L

    /** 相对快退/快进（毫秒），只按关键帧边界跳转；手势来源用居中反馈替代 toast */
    private fun seekBy(deltaMs: Long, fromGesture: Boolean = false) {
        val m = mpv ?: return
        // 快退/快进按钮或手势 seek 都会改变当前位置，之前进度条点击留下的“上次位置”不再有意义。
        // 「返回上次位置」只由 seekBar 的手动点击跳转触发，不跟着这些 seek 按钮出现。
        hideReturnSeekButton()
        // relative+keyframes：相对位置跳转，并强制落在附近关键帧，避免逐帧精确 seek 拖慢 SMB 流
        m.command(arrayOf("seek", (deltaMs / 1000.0).toString(), "relative+keyframes"))
        scheduleProgressSave()
        if (fromGesture) {
            val target = currentPositionMs() + deltaMs
            binding.gestureFeedback.text =
                "${if (deltaMs > 0) "+" else "-"}${abs(deltaMs) / 1000} 秒\n${formatTime(target)}"
            binding.gestureFeedback.visibility = android.view.View.VISIBLE
            handler.removeCallbacks(hideGestureFeedbackRunnable)
            handler.postDelayed(hideGestureFeedbackRunnable, 450L)
        } else {
            PlayerToast.show(this, if (deltaMs > 0) "快进 ${deltaMs / 1000} 秒" else "快退 ${-deltaMs / 1000} 秒")
        }
    }

    /** 切换上一个/下一个视频，越界不动 */
    private fun switchVideo(target: Int) {
        if (target !in videoNames.indices) {
            PlayerToast.show(this, if (target < 0) "已经是第一个" else "已经是最后一个")
            return
        }
        // 切集前先把旧视频的当前位置落盘，否则 currentPath 会被新视频覆盖
        saveCurrentProgress()
        currentIndex = target
        PlayerToast.show(this, "播放：${videoNames[target]}")
        loadCurrent()
    }

    // ------------------------------------------------------------------ 删除 / 分类归档（与原版一致）

    private fun confirmDeleteCurrent() {
        val name = videoNames.getOrNull(currentIndex) ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_file_message, name))
            .setPositiveButton(R.string.delete_confirm) { _, _ -> deleteCurrent(name) }
            .setNegativeButton(R.string.server_cancel, null)
            .show()
    }

    /** 停播并释放当前 SMB 句柄：句柄开着时删除/改名会被服务端拒绝 */
    private fun stopCurrentForRemoteOp() {
        // 先拦住 stop 可能触发的 END_FILE，避免自动跳集与删除后的 loadCurrent 打架
        remoteOpInProgress = true
        suppressEndFile = true
        currentToken?.let { proxy?.unregister(it) }
        currentToken = null
        mpv?.command(arrayOf("stop"))
    }

    private fun deleteCurrent(name: String) {
        val path = if (directory.isBlank()) name else directory.trim('/') + "/" + name
        // stop 可能把 pause 重置为 EOF 状态，先记录用户在删除前的播放/暂停状态
        val wasPaused = isPausedNow()
        stopCurrentForRemoteOp()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { session.delete(share, path, false) }
                if (destroyed) return@launch
                PlaybackProgressRepository.remove(server.id, share, path)
                PlayerToast.show(this@MpvPlayerActivity, getString(R.string.deleted, name))
                videoNames = videoNames.filterNot { it == name }
                if (videoNames.isEmpty()) { finish(); return@launch }
                currentIndex = currentIndex.coerceIn(0, videoNames.lastIndex)
                loadCurrent(wasPaused)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (destroyed) return@launch
                PlayerToast.show(this@MpvPlayerActivity, "删除失败：${e.message}")
                loadCurrent(wasPaused) // 删除失败，从原位置继续播放，保持原暂停状态
            }
        }
    }

    /** 把当前视频移到当前目录下的 folder（1/2/3），服务端 rename，然后接着播同位置的下一个 */
    private fun moveCurrentTo(folder: String) {
        if (moveInProgress) return
        val name = videoNames.getOrNull(currentIndex) ?: return
        if (directory.trim('/').substringAfterLast('/') == folder) {
            PlayerToast.show(this, getString(R.string.player_already_in_folder, folder))
            return
        }
        val srcPath = if (directory.isBlank()) name else directory.trim('/') + "/" + name
        val destDir = joinPath(directory, folder)
        val position = currentPositionMs()
        val durMs = ((runCatching { mpv?.getPropertyDouble("duration") }.getOrNull() ?: 0.0) * 1000).toLong()
        val wasPaused = isPausedNow()
        moveInProgress = true
        stopCurrentForRemoteOp()
        lifecycleScope.launch {
            try {
                val movedPath = withContext(Dispatchers.IO) { session.moveFile(share, srcPath, joinPath(destDir, name)) }
                if (destroyed) return@launch
                PlaybackProgressRepository.remove(server.id, share, srcPath)
                if (durMs > 0L && position > 0L) {
                    PlaybackProgressRepository.save(server.id, share, movedPath, position, durMs)
                }
                val removedAt = videoNames.indexOf(name)
                videoNames = videoNames.filterNot { it == name }
                moveInProgress = false
                if (removedAt < 0 || removedAt >= videoNames.size) {
                    PlayerToast.show(this@MpvPlayerActivity, getString(R.string.player_moved_last, folder))
                    finish()
                    return@launch
                }
                PlayerToast.show(this@MpvPlayerActivity, getString(R.string.player_moved, folder, name))
                currentIndex = removedAt.coerceIn(0, videoNames.lastIndex)
                loadCurrent(wasPaused)
            } catch (e: CancellationException) {
                moveInProgress = false
                throw e
            } catch (e: Exception) {
                moveInProgress = false
                if (destroyed) return@launch
                PlayerToast.show(this@MpvPlayerActivity, "移动失败：${e.message}")
                loadCurrent(wasPaused)
            }
        }
    }

    /**
     * 导出当前帧：用 Android PixelCopy 抓 SurfaceView 画面，按设置写回 SMB 视频目录
     * 或保存到系统相册（Pictures/SMBPlayer）。PNG 无损。
     *
     * 不用 mpv screenshot-to-file：这个 AAR 精简版没带 libavcodec 图像编码器，写不出来。
     */
    private fun saveCurrentFrame() {
        val m = mpv ?: return
        android.util.Log.i("MpvPlayer", "saveCurrentFrame clicked")
        val name = videoNames.getOrNull(currentIndex)?.substringBeforeLast('.').orEmpty()
        val safeName = sanitizeFileName(name, 60)
        val posSec = runCatching { m.getPropertyDouble("time-pos") }.getOrNull() ?: 0.0
        val timeTag = formatTime((posSec * 1000).toLong()).replace(':', '-')
        val fileName = "${if (safeName.isEmpty()) "frame" else safeName}_$timeTag.png"
        val view = binding.mpvSurface
        if (view.width <= 0 || view.height <= 0) {
            PlayerToast.show(this, "截图失败：画面未就绪")
            return
        }

        // 截图带字幕开关：默认为开，直接抓当前画面（字幕由 libass 画进 Surface）。
        // 关闭时只在抓帧瞬间隐藏字幕，抓完立刻恢复，避免影响正在播放的字幕显示。
        val withSubtitles = SettingsRepository.frameScreenshotWithSubtitles
        val previousSubVisibility = runCatching {
            m.getPropertyString("sub-visibility")
        }.getOrNull() ?: "yes"
        var subtitlesHidden = false
        fun restoreSubVisibility() {
            if (!subtitlesHidden) return
            subtitlesHidden = false
            runCatching { m.setPropertyString("sub-visibility", previousSubVisibility) }
        }
        if (!withSubtitles) {
            runCatching { m.setPropertyString("sub-visibility", "no") }
            subtitlesHidden = true
        }

        // SurfaceView 的帧异步提交，紧接截帧常遇「no previously queued frames」，失败时延迟重试。
        // 另外某些模拟器（如 nox）PixelCopy 回调可能永不触发，加超时兜底避免「点了没反应」。
        var finished = false
        val timeoutRunnable = Runnable {
            if (!finished) {
                finished = true
                restoreSubVisibility()
                android.util.Log.w("MpvPlayer", "PixelCopy 超时（模拟器可能不支持）")
                runOnUiThread { PlayerToast.show(this, "截图失败：设备不支持抓帧（PixelCopy 超时）") }
            }
        }
        handler.postDelayed(timeoutRunnable, 2000L)

        fun tryCapture(attempt: Int) {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(view, bitmap, { result ->
                if (result != PixelCopy.SUCCESS) {
                    android.util.Log.w("MpvPlayer", "PixelCopy 失败 result=$result attempt=$attempt")
                    if (attempt < 3) {
                        handler.postDelayed({ tryCapture(attempt + 1) }, 150L)
                    } else {
                        if (!finished) {
                            finished = true
                            restoreSubVisibility()
                            handler.removeCallbacks(timeoutRunnable)
                            runOnUiThread { PlayerToast.show(this, "截图失败（PixelCopy $result）") }
                        }
                    }
                    return@request
                }
                if (!finished) {
                    finished = true
                    restoreSubVisibility()
                    handler.removeCallbacks(timeoutRunnable)
                    saveFrameBitmap(bitmap, fileName)
                }
            }, handler)
        }
        // 暂停状态下改 sub-visibility 后需要给 libass 一次重绘时间，再抓 Surface。
        if (subtitlesHidden) handler.postDelayed({ tryCapture(1) }, 250L) else tryCapture(1)
    }

    /** 把抓到的帧按设置保存：SMB 视频目录（重名加序号）或系统相册 */
    private fun saveFrameBitmap(bitmap: Bitmap, fileName: String) {
        Thread {
            try {
                val bytes = ByteArrayOutputStream().use { os ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)
                    os.toByteArray()
                }
                runOnUiThread { bitmap.recycle() }
                if (!SettingsRepository.frameSaveToGallery) {
                    // 关闭「存相册」= 写回 SMB 视频所在目录，重名加序号
                    var finalName = fileName
                    if (session.fileExists(share, if (directory.isBlank()) finalName else directory.trim('/') + "/" + finalName)) {
                        val stem = fileName.substringBeforeLast('.')
                        for (seq in 1..99) {
                            val candidate = "${stem}_$seq.png"
                            val p = if (directory.isBlank()) candidate else directory.trim('/') + "/" + candidate
                            if (!session.fileExists(share, p)) { finalName = candidate; break }
                        }
                    }
                    val p = if (directory.isBlank()) finalName else directory.trim('/') + "/" + finalName
                    session.writeFile(share, p, bytes)
                    runOnUiThread { PlayerToast.show(this, getString(R.string.keyframe_saved)) }
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SMBPlayer")
                        }
                    }
                    val uri: Uri? = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri == null) throw java.io.IOException("无法创建相册条目")
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw java.io.IOException("无法写入相册")
                    runOnUiThread { PlayerToast.show(this, getString(R.string.keyframe_saved)) }
                }
            } catch (e: Exception) {
                runOnUiThread { PlayerToast.show(this, "截图失败：${e.message}") }
            }
        }.start()
    }

    /**
     * 立即把当前文件位置落盘。
     *
     * 除 5 秒周期的 ticker 外，切集、播放列表选台、暂停、拖动进度、退后台、
     * Activity 销毁都会主动调用，避免旧视频路径被新视频覆盖后丢进度。
     * [explicit] 表示用户主动 seek 出来的位置，允许把进度保存为 0。
     */
    private fun saveCurrentProgress(explicit: Boolean = false) {
        if (server.id.isEmpty()) return
        val path = playbackPath
        if (path.isEmpty()) return
        val posMs = currentPositionMs()
        val durMs = ((runCatching { mpv?.getPropertyDouble("duration") }.getOrNull() ?: 0.0) * 1000).toLong()
        if (durMs <= 0L || posMs < 0L || (posMs == 0L && !explicit)) return
        PlaybackProgressRepository.save(server.id, share, path, posMs, durMs, explicit = explicit)
        lastSaveMs = posMs
    }

    /** seek 后给 mpv 300ms 更新 time-pos，再保存最终落点 */
    private fun scheduleProgressSave() {
        handler.removeCallbacks(saveAfterSeekRunnable)
        handler.postDelayed(saveAfterSeekRunnable, 300L)
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "$h:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
        else "$m:${s.toString().padStart(2, '0')}"
    }

    override fun onResume() {
        super.onResume()
        windowInBackground = false
        // 从设置页返回或从后台恢复时，同步按钮显示开关
        applyControlButtonsVisibility()
    }

    override fun onPause() {
        // 必须在 super 之前置位，保证随后 surfaceDestroyed 走「不 detach」分支
        windowInBackground = true
        // 切后台/锁屏/进入其它页面时立刻落盘，不能等 onStop 或进程被杀
        saveCurrentProgress()
        stopFrameRepeat()
        hideReturnSeekButton()
        super.onPause()
        // 切后台/锁屏时如果长按手指没有正常抬起，强制结束临时倍速，避免回来时还在加速
        if (isLongPressBoost) stopSpeedBoost()
    }

    override fun onStop() {
        super.onStop()
        // 与原版一致：关闭「后台播放」时，息屏/切后台即暂停，避免后台出声
        if (!SettingsRepository.backgroundPlay) {
            mpv?.command(arrayOf("set", "pause", "yes"))
        }
        if (isLongPressBoost) stopSpeedBoost()
        stopFrameRepeat()
        cancelActiveGesture()
        saveCurrentProgress()
    }

    override fun onDestroy() {
        destroyed = true // 先拦截所有异步回调，再开始销毁
        saveCurrentProgress()
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(hideGestureFeedbackRunnable)
        handler.removeCallbacks(autoHideRunnable)
        handler.removeCallbacks(saveAfterSeekRunnable)
        handler.removeCallbacks(frameRepeatRunnable)
        handler.removeCallbacks(hideReturnSeekRunnable)
        frameRepeatDirection = 0
        tickerPosted = false
        // 先停播放再 destroy，避免 mpv 内部线程仍在读 HTTP 流时句柄被 proxy 关闭
        mpv?.let { runCatching { it.command(arrayOf("set", "pause", "yes")); it.command(arrayOf("stop")) } }
        currentToken?.let { proxy?.unregister(it) }
        runCatching { mpv?.destroy() }
        mpv = null
        proxy?.stop()
        proxy = null
        PlayerToast.dismiss()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MpvPlayer"

        /** 长按逐帧后的连续步进间隔（毫秒） */
        private const val FRAME_REPEAT_INTERVAL_MS = 90L
        /** 点击进度条跳转后，「返回上次位置」按钮保留时间 */
        private const val RETURN_SEEK_BUTTON_MS = 3_000L
        /** 点击跳转与旧位置相差至少 1 秒才认为值得撤销 */
        private const val RETURN_SEEK_MIN_DELTA_MS = 1_000L

        /** 旋转四档循环：竖 → 横 → 倒竖 → 倒横（每次 90°，与原版一致） */
        private val ROTATION_ORDER = intArrayOf(
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
        )

        const val EXTRA_SERVER_ID = "server_id"
        const val EXTRA_SHARE = "share"
        const val EXTRA_DIR = "dir"
        const val EXTRA_INDEX = "index"
        const val EXTRA_TARGET_NAME = "target_name"

        fun intent(
            context: android.content.Context,
            serverId: String,
            share: String,
            directory: String,
            index: Int,
            targetName: String? = null,
        ): Intent = Intent(context, MpvPlayerActivity::class.java)
            .putExtra(EXTRA_SERVER_ID, serverId)
            .putExtra(EXTRA_SHARE, share)
            .putExtra(EXTRA_DIR, directory)
            .putExtra(EXTRA_INDEX, index)
            .apply { if (!targetName.isNullOrEmpty()) putExtra(EXTRA_TARGET_NAME, targetName) }
    }
}
