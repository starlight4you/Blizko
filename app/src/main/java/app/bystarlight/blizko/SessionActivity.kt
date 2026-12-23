// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.bystarlight.blizko.data.Computer
import app.bystarlight.blizko.data.ComputerStore
import app.bystarlight.blizko.databinding.ActivitySessionBinding
import app.bystarlight.blizko.protocol.Keysyms
import app.bystarlight.blizko.protocol.TouchContact
import app.bystarlight.blizko.session.DeviceScreen
import app.bystarlight.blizko.session.DirectTransportFactory
import app.bystarlight.blizko.session.DisplaySource
import app.bystarlight.blizko.session.HidpiMode
import app.bystarlight.blizko.session.SessionEngine
import app.bystarlight.blizko.session.SessionEvents
import app.bystarlight.blizko.session.SessionMode
import app.bystarlight.blizko.session.SessionPhase
import app.bystarlight.blizko.session.SessionSnapshot
import app.bystarlight.blizko.tailscale.TailscaleRouting
import app.bystarlight.blizko.tailscale.TailscaleTransportFactory
import app.bystarlight.blizko.ui.RemoteTouchView
import app.bystarlight.blizko.ui.VideoGeometry
import java.util.Locale
import kotlin.math.roundToInt

class SessionActivity : AppCompatActivity(), SessionEvents, SurfaceHolder.Callback, RemoteTouchView.Listener {
    private lateinit var binding: ActivitySessionBinding
    private lateinit var store: ComputerStore
    private lateinit var computer: Computer
    private var engine: SessionEngine? = null
    private var snapshot = SessionSnapshot()
    private var touchMode = RemoteTouchView.TouchMode.DIRECT
    private var dockVisible = false
    private var fullScreen = false
    private var controlsCollapsed = false
    private var controlsHandleVisible = true
    private var suppressModifiers = false
    private val heldModifierKeysyms = HashMap<Int, Int>()
    private val hardwareKeysyms = HashMap<Int, Int>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var thumbThread: HandlerThread? = null
    private var thumbBgHandler: Handler? = null
    private var initialThumbnailScheduled = false
    private var hasSurface = false
    private var infoDialog: androidx.appcompat.app.AlertDialog? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshLiveUi()
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val handleFadeRunnable = Runnable { fadeOutCollapsedHandle() }
    private val captureThumbnailRunnable = Runnable { captureThumbnail() }

    private data class MacShortcut(val title: String, val symbols: String, val modifiers: IntArray, val key: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ComputerStore(this)
        val id = intent.getStringExtra(EXTRA_COMPUTER_ID)
        val found = store.find(id)
        if (found == null) { finish(); return }
        computer = found
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivitySessionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.getInsetsController(window, binding.root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        val density = resources.displayMetrics.density
        val baseTop = (8 * density).toInt()
        val baseBottom = (10 * density).toInt()
        val baseSide = (12 * density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.topBar) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.statusBars())
            view.updatePadding(
                top = baseTop + bars.top,
                left = (8 * density).toInt() + bars.left,
                right = (6 * density).toInt() + bars.right,
            )
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            view.updatePadding(
                bottom = baseBottom + bottomInset,
                left = baseSide + bars.left,
                right = baseSide + bars.right,
            )
            insets
        }
        binding.titleText.text = computer.name.ifBlank { computer.host }
        binding.touchView.listener = this
        val prefs = getSharedPreferences("session_ui", MODE_PRIVATE)
        touchMode = if (prefs.getString("touch_mode", "direct") == "trackpad") {
            RemoteTouchView.TouchMode.TRACKPAD
        } else {
            RemoteTouchView.TouchMode.DIRECT
        }
        fullScreen = prefs.getBoolean("fullscreen", false)
        controlsCollapsed = prefs.getBoolean("controls_collapsed", false)
        applyTouchMode()
        applyFullScreen()
        applyHidpiAvailability()
        applyControlsCollapsed(animate = false)
        binding.surfaceView.holder.addCallback(this)
        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateSurfaceBounds(snapshot.width, snapshot.height)
        }
        setupControls()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { finish() }
        })
        startSession()
    }

    private fun setupControls() {
        binding.backButton.setOnClickListener { finish() }
        binding.titleGroup.setOnClickListener { showInfo() }
        binding.fullscreenButton.setOnClickListener { setFullScreen(!fullScreen) }
        binding.infoButton.setOnClickListener { showInfo() }

        binding.modeButton.setOnClickListener { toggleTouchMode() }
        binding.keyboardButton.setOnClickListener { setDockVisible(!dockVisible) }
        binding.pasteButton.setOnClickListener { pasteClipboard() }
        binding.pasteButton.setOnLongClickListener { showPasteMenu(it); true }
        binding.hidpiButton.setOnClickListener { showHidpiMenu(it) }
        binding.moreButton.setOnClickListener { showMoreMenu(it) }
        binding.exitFullscreenButton.setOnClickListener { setFullScreen(false) }
        binding.foldButton.setOnClickListener { setControlsCollapsed(!controlsCollapsed) }

        TooltipCompat.setTooltipText(binding.keyboardButton, "键盘")
        TooltipCompat.setTooltipText(binding.pasteButton, "粘贴")
        TooltipCompat.setTooltipText(binding.hidpiButton, "显示缩放")
        TooltipCompat.setTooltipText(binding.moreButton, "更多")
        TooltipCompat.setTooltipText(binding.exitFullscreenButton, "退出全屏")

        binding.dockClose.setOnClickListener { setDockVisible(false) }
        binding.panelClose.setOnClickListener { finish() }
        binding.panelRetry.setOnClickListener { startSession() }
        binding.modCmd.setOnClickListener { modifierChanged(R.id.modCmd, binding.modCmd, Keysyms.SUPER_LEFT) }
        binding.modOpt.setOnClickListener { modifierChanged(R.id.modOpt, binding.modOpt, Keysyms.META_LEFT) }
        binding.modCtrl.setOnClickListener { modifierChanged(R.id.modCtrl, binding.modCtrl, Keysyms.CONTROL_LEFT) }
        binding.modShift.setOnClickListener { modifierChanged(R.id.modShift, binding.modShift, Keysyms.SHIFT_LEFT) }
        binding.keyEsc.setOnClickListener { engine?.sendKeyTap(Keysyms.ESCAPE) }
        binding.keyTab.setOnClickListener { engine?.sendKeyTap(Keysyms.TAB) }
        binding.keyLeft.setOnClickListener { engine?.sendKeyTap(Keysyms.LEFT) }
        binding.keyUp.setOnClickListener { engine?.sendKeyTap(Keysyms.UP) }
        binding.keyDown.setOnClickListener { engine?.sendKeyTap(Keysyms.DOWN) }
        binding.keyRight.setOnClickListener { engine?.sendKeyTap(Keysyms.RIGHT) }
        binding.keyBackspace.setOnClickListener { engine?.sendKeyTap(Keysyms.BACKSPACE) }
        binding.keyReturn.setOnClickListener { engine?.sendKeyTap(Keysyms.RETURN) }
        binding.sendTextButton.setOnClickListener { sendTypedText() }
        binding.typeInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                sendTypedText(); true
            } else false
        }
    }

    private fun startSession() {
        if (!::computer.isInitialized) return
        engine?.stop()
        infoDialog?.dismiss(); infoDialog = null
        binding.statsHud.visibility = View.GONE
        binding.surfaceView.visibility = View.GONE
        binding.imageView.visibility = View.GONE
        binding.pointerOverlay.setOverlayVisible(false)
        binding.connectingPanel.visibility = View.VISIBLE
        binding.panelProgress.visibility = View.VISIBLE
        binding.panelRetry.visibility = View.GONE
        binding.panelClose.visibility = View.VISIBLE
        binding.panelClose.text = "取消"
        binding.panelDetail.visibility = View.GONE
        binding.panelTitle.text = computer.name.ifBlank { computer.host }
        val ts = BlizkoApp.tailscale(this)
        val useTailscale = TailscaleRouting.shouldUseTailscale(
            host = computer.host,
            forceTailscale = computer.useTailscale,
            tailscaleConfiguredAndEnabled = ts.store.isConfiguredAndEnabled(),
            status = ts.status(),
        )
        val transportFactory = if (useTailscale) TailscaleTransportFactory(ts) else DirectTransportFactory
        binding.panelStatus.text = if (useTailscale) {
            "正在通过 Tailscale 连接 ${computer.host}:${computer.port}…"
        } else {
            "正在连接 ${computer.host}:${computer.port}…"
        }
        binding.statusText.text = "正在连接…"
        initialThumbnailScheduled = false
        mainHandler.removeCallbacks(captureThumbnailRunnable)
        snapshot = SessionSnapshot(
            host = computer.host, port = computer.port, username = computer.username,
            transportLabel = transportFactory.label,
        )
        applyHidpiAvailability()
        val newEngine = SessionEngine(computer.toSessionOptions(), currentDeviceScreen(), this, transportFactory)
        engine = newEngine
        if (hasSurface) newEngine.attachSurface(binding.surfaceView.holder.surface)
        newEngine.start()
    }

    private fun currentDeviceScreen(): DeviceScreen {
        val metrics = resources.displayMetrics
        val widthDp = (metrics.widthPixels / metrics.density + 0.5f).toInt().coerceAtLeast(1)
        val heightDp = (metrics.heightPixels / metrics.density + 0.5f).toInt().coerceAtLeast(1)
        @Suppress("DEPRECATION")
        val d = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) display else windowManager.defaultDisplay
        val refreshHz = d?.refreshRate?.takeIf { it in 30f..240f } ?: 60f
        val vsyncPeriodNs = (1_000_000_000.0 / refreshHz).toLong()
        val rawLead = if (d != null) d.presentationDeadlineNanos + d.appVsyncOffsetNanos else vsyncPeriodNs
        val presentationLeadNs = rawLead.coerceIn(vsyncPeriodNs, 35_000_000L)
        return DeviceScreen(
            widthDp, heightDp, metrics.density, portrait = heightDp > widthDp,
            vsyncPeriodNs = vsyncPeriodNs, presentationLeadNs = presentationLeadNs,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        engine?.updateDeviceScreen(currentDeviceScreen())
    }

    override fun onResume() {
        super.onResume()
        if (engine != null) {
            if (hasSurface && (snapshot.activeMode == SessionMode.HIGH_PERFORMANCE || snapshot.targetMode == SessionMode.HIGH_PERFORMANCE)) {
                engine?.attachSurface(binding.surfaceView.holder.surface)
            }
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.post(pollRunnable)
        }
        scheduleHandleFadeIfNeeded()
    }

    override fun onPause() {
        super.onPause()
        captureThumbnail()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(handleFadeRunnable)
        mainHandler.removeCallbacks(captureThumbnailRunnable)
        engine?.releaseTouches()
        engine?.attachSurface(null)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(handleFadeRunnable)
        mainHandler.removeCallbacks(captureThumbnailRunnable)
        thumbThread?.quitSafely()
        thumbThread = null
        thumbBgHandler = null
        infoDialog?.dismiss()
        engine?.stop()
        engine = null
        super.onDestroy()
    }

    private fun thumbHandler(): Handler {
        thumbBgHandler?.let { return it }
        val thread = HandlerThread("blizko-thumb").apply { start() }
        thumbThread = thread
        return Handler(thread.looper).also { thumbBgHandler = it }
    }

    private fun captureThumbnail() {
        if (!::computer.isInitialized || snapshot.phase != SessionPhase.STREAMING) return
        val id = computer.id
        when (snapshot.activeMode) {
            SessionMode.STANDARD -> {
                val bmp = (binding.imageView.drawable as? BitmapDrawable)?.bitmap ?: return
                if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
                val copy = try { bmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null } ?: return
                thumbHandler().post {
                    try { store.saveThumbnail(id, copy) } finally { copy.recycle() }
                }
            }
            SessionMode.HIGH_PERFORMANCE -> {
                if (!hasSurface || binding.surfaceView.visibility != View.VISIBLE) return
                val surface = binding.surfaceView.holder.surface
                val sw = binding.surfaceView.width
                val sh = binding.surfaceView.height
                if (!surface.isValid || sw <= 0 || sh <= 0) return
                val targetW = minOf(640, sw)
                val targetH = (sh.toFloat() * targetW / sw).roundToInt().coerceAtLeast(1)
                val out = try { Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888) } catch (_: Throwable) { null } ?: return
                try {
                    PixelCopy.request(binding.surfaceView, out, { result ->
                        try {
                            if (result == PixelCopy.SUCCESS) store.saveThumbnail(id, out)
                        } finally {
                            out.recycle()
                        }
                    }, thumbHandler())
                } catch (_: Throwable) {
                    out.recycle()
                }
            }
            null -> {}
        }
    }

    // MARK: Surface

    override fun surfaceCreated(holder: SurfaceHolder) {
        hasSurface = true
        engine?.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        hasSurface = true
        engine?.attachSurface(holder.surface)
    }

    private fun updateSurfaceBounds(videoW: Int, videoH: Int) {
        val rootW = binding.root.width
        val rootH = binding.root.height
        if (rootW <= 0 || rootH <= 0 || videoW <= 0 || videoH <= 0) return
        val fit = VideoGeometry.fit(rootW, rootH, videoW, videoH)
        val w = fit.width.roundToInt().coerceAtLeast(1)
        val h = fit.height.roundToInt().coerceAtLeast(1)
        val lp = binding.surfaceView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w || lp.height != h || lp.gravity != Gravity.CENTER) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            binding.surfaceView.layoutParams = lp
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        hasSurface = false
        engine?.attachSurface(null)
    }

    // MARK: SessionEvents

    override fun onSnapshot(snapshot: SessionSnapshot) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            applySnapshot(snapshot)
        }
    }

    override fun onFramebufferAvailable(bitmap: Bitmap) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (binding.imageView.tag !== bitmap) {
                binding.imageView.setImageBitmap(bitmap)
                binding.imageView.tag = bitmap
            }
            binding.imageView.invalidate()
        }
    }

    override fun onClosed(message: String?, canReconnect: Boolean) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            applySnapshot(engine?.snapshot() ?: snapshot)
        }
    }

    override fun onLog(line: String) {}

    private var lastLoggedPhase: Pair<SessionPhase, SessionMode?>? = null
    private fun applySnapshot(s: SessionSnapshot) {
        snapshot = s
        if (lastLoggedPhase?.first != s.phase || lastLoggedPhase?.second != s.activeMode) {
            lastLoggedPhase = s.phase to s.activeMode
            android.util.Log.i("BlizkoUI", "phase=${s.phase} mode=${s.activeMode} ${s.width}x${s.height} msg=${s.connectionMessage}")
        }
        binding.titleText.text = computer.name.ifBlank { computer.host }
        binding.statusText.text = statusLine(s)
        binding.touchView.setNativeTouch(s.nativeTouchSupported, s.nativeTouchMaxContacts)
        applyTouchMode()
        applyHidpiAvailability()
        if (s.width > 0 && s.height > 0) {
            binding.touchView.setVideoSize(s.width, s.height, s.scale.toFloat())
            binding.pointerOverlay.setVideoSize(s.width, s.height)
            binding.pointerOverlay.setPointer(binding.touchView.trackpadX(), binding.touchView.trackpadY())
            updateSurfaceBounds(s.width, s.height)
        }
        val showPointerOverlay = s.activeMode == SessionMode.HIGH_PERFORMANCE &&
            s.phase == SessionPhase.STREAMING &&
            !(touchMode == RemoteTouchView.TouchMode.DIRECT && s.nativeTouchSupported)
        when (s.activeMode) {
            SessionMode.HIGH_PERFORMANCE -> {
                if (binding.surfaceView.visibility != View.VISIBLE) binding.surfaceView.visibility = View.VISIBLE
                if (binding.imageView.visibility != View.GONE) binding.imageView.visibility = View.GONE
                binding.pointerOverlay.setOverlayVisible(showPointerOverlay)
            }
            SessionMode.STANDARD -> {
                if (binding.surfaceView.visibility != View.GONE) binding.surfaceView.visibility = View.GONE
                if (binding.imageView.visibility != View.VISIBLE) binding.imageView.visibility = View.VISIBLE
                binding.pointerOverlay.setOverlayVisible(false)
            }
            null -> {
                // Keep SurfaceView visible behind the opaque connectingPanel while negotiating
                // High Performance so MediaCodec already has a live Surface when the first keyframe arrives.
                val wantSurface = s.targetMode == SessionMode.HIGH_PERFORMANCE &&
                    (s.phase == SessionPhase.CONNECTING || s.phase == SessionPhase.AUTHENTICATING || s.phase == SessionPhase.NEGOTIATING)
                binding.surfaceView.visibility = if (wantSurface) View.VISIBLE else View.GONE
                binding.imageView.visibility = View.GONE
                binding.pointerOverlay.setOverlayVisible(false)
            }
        }
        if (s.phase == SessionPhase.STREAMING) {
            binding.connectingPanel.visibility = View.GONE
            refreshLiveUi()
            scheduleHandleFadeIfNeeded()
            if (!initialThumbnailScheduled) {
                initialThumbnailScheduled = true
                mainHandler.postDelayed(captureThumbnailRunnable, 1500L)
            }
        } else {
            binding.connectingPanel.visibility = View.VISIBLE
            val busy = s.phase == SessionPhase.CONNECTING || s.phase == SessionPhase.AUTHENTICATING ||
                s.phase == SessionPhase.NEGOTIATING || s.phase == SessionPhase.FALLING_BACK
            binding.panelProgress.visibility = if (busy) View.VISIBLE else View.GONE
            binding.panelRetry.visibility = if (busy) View.GONE else View.VISIBLE
            binding.panelClose.visibility = View.VISIBLE
            binding.panelClose.text = if (busy) "取消" else "关闭"
            binding.panelTitle.text = when (s.phase) {
                SessionPhase.FALLING_BACK -> "正在尝试标准模式"
                SessionPhase.FAILED -> "连接失败"
                SessionPhase.CLOSED -> "已断开连接"
                else -> computer.name.ifBlank { computer.host }
            }
            binding.panelStatus.text = when (s.phase) {
                SessionPhase.FAILED, SessionPhase.CLOSED -> s.error ?: s.connectionMessage.ifBlank { "会话已结束。" }
                else -> s.connectionMessage.ifBlank { "正在连接…" }
            }
            val detail = s.fallbackReason
            if (s.phase == SessionPhase.FALLING_BACK && !detail.isNullOrBlank()) {
                binding.panelDetail.text = "高性能模式：$detail"
                binding.panelDetail.visibility = View.VISIBLE
            } else {
                binding.panelDetail.visibility = View.GONE
            }
        }
    }

    private fun statusLine(s: SessionSnapshot): String {
        return when (s.phase) {
            SessionPhase.CONNECTING -> "正在连接…"
            SessionPhase.AUTHENTICATING -> "正在登录…"
            SessionPhase.NEGOTIATING -> if (s.targetMode == SessionMode.HIGH_PERFORMANCE) "正在建立高性能模式…" else "正在准备标准模式…"
            SessionPhase.FALLING_BACK -> "正在回退到标准模式…"
            SessionPhase.FAILED -> "未连接"
            SessionPhase.CLOSED -> "已断开连接"
            SessionPhase.STREAMING -> {
                val parts = ArrayList<String>()
                parts.add(if (s.activeMode == SessionMode.HIGH_PERFORMANCE) "高性能模式" else "标准模式")
                if (!s.encrypted) parts.add("未加密")
                if (s.locked || s.loginWindow) parts.add("锁屏")
                parts.joinToString(" · ")
            }
        }
    }

    private fun refreshLiveUi() {
        val s = engine?.snapshot() ?: return
        if (s.phase == SessionPhase.STREAMING) {
            snapshot = s
            binding.statusText.text = statusLine(s)
            if (binding.statsHud.visibility == View.VISIBLE) binding.statsHud.text = statsText(s)
            infoDialog?.let { dialog ->
                if (dialog.isShowing) (dialog.findViewById<android.widget.TextView>(android.R.id.message) ?: return@let).text = statsText(s, withLogs = true)
            }
        }
    }

    private fun statsText(s: SessionSnapshot, withLogs: Boolean = false): String {
        val st = s.stats
        val sb = StringBuilder()
        val mode = when (s.activeMode) {
            SessionMode.HIGH_PERFORMANCE -> "高性能模式"
            SessionMode.STANDARD -> "标准模式"
            null -> "—"
        }
        sb.appendLine("模式：$mode")
        sb.appendLine("服务器：${s.serverName.ifBlank { computer.host }}")
        sb.appendLine("传输：${s.transportLabel} · ${if (s.encrypted) "AES-128-CBC 加密记录层" else "未加密"}")
        sb.appendLine("画面：${s.width} × ${s.height} px @ ${"%.2f".format(Locale.US, s.scale)}×（${if (s.virtualDisplay) "虚拟显示器" else "物理显示器"}）")
        if (s.activeMode == SessionMode.HIGH_PERFORMANCE) {
            sb.appendLine("请求：${s.requestedPointsWidth} × ${s.requestedPointsHeight} pt → ${s.requestedWidth} × ${s.requestedHeight} px（${s.hidpi.label}）")
            sb.appendLine("编码：${st.codec ?: computer.codec.label}${if (s.hdr) " · 10 位 HDR" else ""}")
            sb.appendLine("解码器：${st.decoder ?: "—"}")
            sb.appendLine("画面：${st.pictures} 帧（${st.keyframes} 个关键帧）· ${st.fps} fps")
            sb.appendLine("数据包：${st.packets}/${st.expectedPackets} · 丢包 ${st.losses} · 拒绝 ${st.rejected}")
            val mbps = st.bandwidthKbps / 1000.0
            sb.appendLine("链路估计：${"%.1f".format(Locale.US, mbps)} Mbit/s · 单向延迟 ${"%.0f".format(Locale.US, st.oneWayDelayMs)} ms")
        } else {
            sb.appendLine("编码：${st.codec ?: "无损 zlib"}")
            sb.appendLine("解码器：${st.decoder ?: "—"}")
        }
        sb.appendLine("触控：${if (s.nativeTouchSupported) "macOS 原生触摸屏（最多 ${s.nativeTouchMaxContacts} 指）" else "指针模拟"}")
        sb.appendLine("按下的修饰键：${if (heldModifierKeysyms.isEmpty()) "无" else heldModifierKeysyms.values.joinToString { "%04x".format(it) }}")
        if (withLogs) {
            sb.appendLine()
            sb.appendLine("最近日志")
            val logs = engine?.logs()?.takeLast(18) ?: emptyList()
            for (line in logs) sb.appendLine("• $line")
        }
        return sb.toString().trimEnd()
    }

    private fun showInfo() {
        val s = engine?.snapshot() ?: snapshot
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("会话详情")
            .setMessage(statsText(s, withLogs = true))
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制日志") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Blizko log", (engine?.logs() ?: emptyList()).joinToString("\n")))
                Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
            }
            .show()
        infoDialog = dialog
        dialog.setOnDismissListener { if (infoDialog === dialog) infoDialog = null }
    }

    // MARK: Control Strip (mirrors iOS ControlStrip)

    private fun isTouchExplorationEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isTouchExplorationEnabled == true
    }

    private fun setControlsCollapsed(collapsed: Boolean) {
        controlsCollapsed = collapsed
        controlsHandleVisible = true
        getSharedPreferences("session_ui", MODE_PRIVATE).edit().putBoolean("controls_collapsed", collapsed).apply()
        applyControlsCollapsed(animate = true)
        scheduleHandleFadeIfNeeded()
    }

    private fun applyControlsCollapsed(animate: Boolean) {
        if (animate) {
            TransitionManager.beginDelayedTransition(
                binding.controlStripContainer,
                AutoTransition().apply { duration = 220L },
            )
        }
        binding.controlCapsule.visibility = if (controlsCollapsed) View.GONE else View.VISIBLE
        val rowLp = binding.controlStripRow.layoutParams as FrameLayout.LayoutParams
        val targetGravity = if (controlsCollapsed) Gravity.END else Gravity.CENTER_HORIZONTAL
        if (rowLp.gravity != targetGravity) {
            rowLp.gravity = targetGravity
            binding.controlStripRow.layoutParams = rowLp
        }
        val foldLp = binding.foldButton.layoutParams as LinearLayout.LayoutParams
        val targetMarginStart = if (controlsCollapsed) 0 else (10 * resources.displayMetrics.density).toInt()
        if (foldLp.marginStart != targetMarginStart) {
            foldLp.marginStart = targetMarginStart
            binding.foldButton.layoutParams = foldLp
        }
        binding.foldButton.setImageResource(if (controlsCollapsed) R.drawable.ic_chevron_left else R.drawable.ic_chevron_right)
        val label = if (controlsCollapsed) "展开操作栏" else "收起操作栏"
        binding.foldButton.contentDescription = label
        TooltipCompat.setTooltipText(binding.foldButton, label)

        val showHandle = !controlsCollapsed || controlsHandleVisible || dockVisible || isTouchExplorationEnabled()
        binding.foldButton.animate().cancel()
        if (showHandle) {
            binding.foldButton.alpha = 1f
            binding.foldButton.visibility = View.VISIBLE
        } else {
            binding.foldButton.visibility = View.GONE
        }
    }

    private fun scheduleHandleFadeIfNeeded() {
        mainHandler.removeCallbacks(handleFadeRunnable)
        if (controlsCollapsed && controlsHandleVisible && !dockVisible &&
            snapshot.phase == SessionPhase.STREAMING && !isTouchExplorationEnabled()) {
            mainHandler.postDelayed(handleFadeRunnable, HANDLE_FADE_TIMEOUT_MS)
        }
    }

    private fun fadeOutCollapsedHandle() {
        if (isDestroyed || !controlsCollapsed || dockVisible || isTouchExplorationEnabled()) return
        controlsHandleVisible = false
        binding.foldButton.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction {
                if (!controlsHandleVisible && controlsCollapsed && !dockVisible) {
                    binding.foldButton.visibility = View.GONE
                }
            }
            .start()
    }

    private fun toggleTouchMode() {
        touchMode = if (touchMode == RemoteTouchView.TouchMode.TRACKPAD) {
            RemoteTouchView.TouchMode.DIRECT
        } else {
            RemoteTouchView.TouchMode.TRACKPAD
        }
        getSharedPreferences("session_ui", MODE_PRIVATE)
            .edit()
            .putString("touch_mode", if (touchMode == RemoteTouchView.TouchMode.DIRECT) "direct" else "trackpad")
            .apply()
        applyTouchMode()
        if (touchMode == RemoteTouchView.TouchMode.TRACKPAD) {
            engine?.releaseTouches()
            val x = binding.touchView.trackpadX().toInt()
            val y = binding.touchView.trackpadY().toInt()
            binding.pointerOverlay.setPointer(x.toFloat(), y.toFloat())
            engine?.sendPointer(x, y, 0)
        }
        val showOverlay = snapshot.activeMode == SessionMode.HIGH_PERFORMANCE &&
            snapshot.phase == SessionPhase.STREAMING &&
            !(touchMode == RemoteTouchView.TouchMode.DIRECT && snapshot.nativeTouchSupported)
        binding.pointerOverlay.setOverlayVisible(showOverlay)
    }

    private fun applyTouchMode() {
        binding.touchView.mode = touchMode
        val direct = touchMode == RemoteTouchView.TouchMode.DIRECT
        val nativeTouch = direct && snapshot.nativeTouchSupported
        binding.modeButton.setImageResource(if (direct) R.drawable.ic_touch else R.drawable.ic_trackpad)
        val desc = when {
            nativeTouch -> "原生触屏"
            direct -> "直接点按"
            else -> "触控板"
        }
        binding.modeButton.contentDescription = desc
        TooltipCompat.setTooltipText(binding.modeButton, desc)
    }

    private fun applyHidpiAvailability() {
        val available = snapshot.activeMode == SessionMode.HIGH_PERFORMANCE &&
            computer.displaySource == DisplaySource.DEVICE
        binding.hidpiButton.isEnabled = available
        binding.hidpiButton.alpha = if (available) 1f else 0.35f
    }

    private fun showHidpiMenu(anchor: View) {
        if (!binding.hidpiButton.isEnabled) return
        val menu = PopupMenu(this, anchor)
        val modes = listOf(HidpiMode.AUTO, HidpiMode.RETINA_2X, HidpiMode.STANDARD_1X)
        modes.forEachIndexed { index, mode ->
            val prefix = if (snapshot.hidpi == mode) "✓ " else "   "
            menu.menu.add(0, index, index, "$prefix${mode.label}")
        }
        menu.setOnMenuItemClickListener { item ->
            val chosen = modes.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
            engine?.updateHidpi(chosen)
            true
        }
        menu.show()
    }

    private fun clipboardText(): String {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = clipboard.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
    }

    private fun pasteClipboard() {
        val text = clipboardText()
        if (text.isEmpty()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            return
        }
        engine?.sendText(text)
    }

    private fun showPasteMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val text = clipboardText()
        menu.menu.add(0, 1, 0, "粘贴剪贴板").isEnabled = text.isNotEmpty()
        menu.menu.add(0, 2, 1, "输入登录密码").isEnabled = computer.password.isNotEmpty()
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { if (text.isNotEmpty()) engine?.sendText(text); true }
                2 -> { if (computer.password.isNotEmpty()) engine?.sendText(computer.password); true }
                else -> false
            }
        }
        menu.show()
    }

    private fun showMoreMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, MENU_SHORTCUTS, 0, "快捷键…")
        menu.menu.add(0, MENU_RIGHT_CLICK, 1, "右键点击")
        menu.menu.add(0, MENU_INFO, 2, "会话详情")
        menu.menu.add(0, MENU_FULLSCREEN, 3, if (fullScreen) "退出全屏" else "全屏")
        menu.menu.add(0, MENU_DISCONNECT, 4, "断开连接")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_SHORTCUTS -> { showShortcutsDialog(); true }
                MENU_RIGHT_CLICK -> { clickAtPointer(right = true); true }
                MENU_INFO -> { showInfo(); true }
                MENU_FULLSCREEN -> { setFullScreen(!fullScreen); true }
                MENU_DISCONNECT -> { finish(); true }
                else -> false
            }
        }
        menu.show()
    }

    private fun showShortcutsDialog() {
        val labels = SHORTCUTS.map { "${it.title}   ${it.symbols}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("快捷键")
            .setItems(labels) { _, which ->
                val shortcut = SHORTCUTS.getOrNull(which) ?: return@setItems
                sendShortcut(shortcut.modifiers, shortcut.key)
            }
            .show()
    }

    private fun sendShortcut(modifiers: IntArray, key: Int) {
        val eng = engine ?: return
        for (mod in modifiers) eng.sendKeyDown(mod)
        eng.sendKeyDown(key)
        mainHandler.postDelayed({
            if (isDestroyed) return@postDelayed
            eng.sendKeyUp(key)
            for (i in modifiers.indices.reversed()) eng.sendKeyUp(modifiers[i])
        }, SHORTCUT_HOLD_MS)
    }

    private fun setFullScreen(full: Boolean) {
        if (fullScreen == full) return
        fullScreen = full
        getSharedPreferences("session_ui", MODE_PRIVATE).edit().putBoolean("fullscreen", full).apply()
        applyFullScreen()
    }

    private fun applyFullScreen() {
        binding.topBar.visibility = if (fullScreen) View.GONE else View.VISIBLE
        binding.exitFullscreenButton.visibility = if (fullScreen) View.VISIBLE else View.GONE
    }

    private fun clickAtPointer(right: Boolean) {
        val (x, y) = if (touchMode == RemoteTouchView.TouchMode.TRACKPAD) {
            binding.touchView.trackpadX() to binding.touchView.trackpadY()
        } else {
            binding.pointerOverlay.currentRemoteX() to binding.pointerOverlay.currentRemoteY()
        }
        performClick(x, y, right)
    }

    private fun performClick(rx: Float, ry: Float, right: Boolean) {
        val x = rx.toInt(); val y = ry.toInt()
        binding.pointerOverlay.setPointer(rx, ry)
        val button = if (right) 2 else 1
        val eng = engine ?: return
        eng.sendPointer(x, y, 0)
        eng.sendPointer(x, y, button)
        eng.sendPointer(x, y, 0)
    }

    private fun setDockVisible(visible: Boolean) {
        dockVisible = visible
        binding.keyboardDock.visibility = if (visible) View.VISIBLE else View.GONE
        binding.keyboardButton.setBackgroundResource(if (visible) R.drawable.bg_strip_item_active else R.drawable.bg_strip_item)
        if (!visible) {
            releaseAllModifiers()
            binding.typeInput.clearFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(binding.typeInput.windowToken, 0)
        } else {
            binding.typeInput.requestFocus()
            binding.typeInput.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(binding.typeInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        applyControlsCollapsed(animate = false)
        scheduleHandleFadeIfNeeded()
    }

    private fun modifierChanged(id: Int, button: com.google.android.material.button.MaterialButton, keysym: Int) {
        if (suppressModifiers) return
        val eng = engine ?: return
        if (button.isChecked) { heldModifierKeysyms[id] = keysym; eng.sendKeyDown(keysym) }
        else if (heldModifierKeysyms.remove(id) != null) eng.sendKeyUp(keysym)
    }

    private fun releaseAllModifiers() {
        suppressModifiers = true
        val eng = engine
        for (button in listOf(binding.modCmd, binding.modOpt, binding.modCtrl, binding.modShift)) {
            if (button.isChecked) button.isChecked = false
        }
        for (keysym in heldModifierKeysyms.values) eng?.sendKeyUp(keysym)
        heldModifierKeysyms.clear()
        suppressModifiers = false
    }

    private fun sendTypedText() {
        val text = binding.typeInput.text?.toString().orEmpty()
        if (text.isNotEmpty()) engine?.sendText(text)
        binding.typeInput.setText("")
    }

    // MARK: Touch listener

    override fun onScreenTouched() {
        if (!controlsCollapsed) return
        binding.foldButton.animate().cancel()
        if (!controlsHandleVisible || binding.foldButton.visibility != View.VISIBLE) {
            controlsHandleVisible = true
            binding.foldButton.alpha = 0f
            binding.foldButton.visibility = View.VISIBLE
            binding.foldButton.animate().alpha(1f).setDuration(180L).start()
        }
        scheduleHandleFadeIfNeeded()
    }

    override fun onPointerMove(x: Int, y: Int) {
        binding.pointerOverlay.setPointer(x.toFloat(), y.toFloat())
        engine?.sendPointer(x, y, 0)
    }

    override fun onPointerButton(x: Int, y: Int, buttonMask: Int) {
        binding.pointerOverlay.setPointer(x.toFloat(), y.toFloat())
        engine?.sendPointer(x, y, buttonMask)
    }

    override fun onClick(x: Int, y: Int, right: Boolean) {
        performClick(x.toFloat(), y.toFloat(), right)
    }

    override fun onScroll(deltaX: Int, deltaY: Int, phase: Int, momentumPhase: Int) {
        engine?.sendScroll(deltaX, deltaY, phase, momentumPhase)
    }

    override fun onPointerPosition(x: Float, y: Float) {
        binding.pointerOverlay.setPointer(x, y)
    }

    override fun onTrackpadDragStarted(x: Float, y: Float) {
        binding.pointerOverlay.setPointer(x, y)
    }

    override fun onTouchContacts(contacts: List<TouchContact>) {
        engine?.sendTouches(contacts)
    }

    // MARK: Hardware keyboard

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (dockVisible && binding.typeInput.hasFocus()) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount > 0) {
                hardwareKeysyms[code]?.let { engine?.sendKeyDown(it) }
                return true
            }
            val keysym = androidKeyToKeysym(event) ?: return super.dispatchKeyEvent(event)
            hardwareKeysyms[code] = keysym
            engine?.sendKeyDown(keysym)
            return true
        }
        if (event.action == KeyEvent.ACTION_UP) {
            val keysym = hardwareKeysyms.remove(code) ?: return super.dispatchKeyEvent(event)
            engine?.sendKeyUp(keysym)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun androidKeyToKeysym(event: KeyEvent): Int? {
        return when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Keysyms.RETURN
            KeyEvent.KEYCODE_DEL -> Keysyms.BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> Keysyms.DELETE
            KeyEvent.KEYCODE_ESCAPE -> Keysyms.ESCAPE
            KeyEvent.KEYCODE_TAB -> Keysyms.TAB
            KeyEvent.KEYCODE_SPACE -> 0x20
            KeyEvent.KEYCODE_DPAD_LEFT -> Keysyms.LEFT
            KeyEvent.KEYCODE_DPAD_UP -> Keysyms.UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> Keysyms.RIGHT
            KeyEvent.KEYCODE_DPAD_DOWN -> Keysyms.DOWN
            KeyEvent.KEYCODE_MOVE_HOME -> Keysyms.HOME
            KeyEvent.KEYCODE_MOVE_END -> Keysyms.END
            KeyEvent.KEYCODE_PAGE_UP -> Keysyms.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> Keysyms.PAGE_DOWN
            KeyEvent.KEYCODE_INSERT -> Keysyms.INSERT
            KeyEvent.KEYCODE_SHIFT_LEFT -> Keysyms.SHIFT_LEFT
            KeyEvent.KEYCODE_SHIFT_RIGHT -> Keysyms.SHIFT_RIGHT
            KeyEvent.KEYCODE_CTRL_LEFT -> Keysyms.CONTROL_LEFT
            KeyEvent.KEYCODE_CTRL_RIGHT -> Keysyms.CONTROL_RIGHT
            KeyEvent.KEYCODE_ALT_LEFT -> Keysyms.META_LEFT // Option
            KeyEvent.KEYCODE_ALT_RIGHT -> Keysyms.META_RIGHT
            KeyEvent.KEYCODE_META_LEFT -> Keysyms.SUPER_LEFT // Command
            KeyEvent.KEYCODE_META_RIGHT -> Keysyms.SUPER_RIGHT
            KeyEvent.KEYCODE_F1 -> Keysyms.functionKey(1)
            KeyEvent.KEYCODE_F2 -> Keysyms.functionKey(2)
            KeyEvent.KEYCODE_F3 -> Keysyms.functionKey(3)
            KeyEvent.KEYCODE_F4 -> Keysyms.functionKey(4)
            KeyEvent.KEYCODE_F5 -> Keysyms.functionKey(5)
            KeyEvent.KEYCODE_F6 -> Keysyms.functionKey(6)
            KeyEvent.KEYCODE_F7 -> Keysyms.functionKey(7)
            KeyEvent.KEYCODE_F8 -> Keysyms.functionKey(8)
            KeyEvent.KEYCODE_F9 -> Keysyms.functionKey(9)
            KeyEvent.KEYCODE_F10 -> Keysyms.functionKey(10)
            KeyEvent.KEYCODE_F11 -> Keysyms.functionKey(11)
            KeyEvent.KEYCODE_F12 -> Keysyms.functionKey(12)
            KeyEvent.KEYCODE_CAPS_LOCK -> Keysyms.CAPS_LOCK
            else -> {
                if (event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                    'a'.code + (event.keyCode - KeyEvent.KEYCODE_A)
                } else {
                    val ch = event.getUnicodeChar(0)
                    if (ch in 0x20..0x7e) ch else Keysyms.forCodePoint(ch).firstOrNull()
                }
            }
        }
    }

    companion object {
        const val EXTRA_COMPUTER_ID = "computer_id"
        private const val HANDLE_FADE_TIMEOUT_MS = 4000L
        private const val SHORTCUT_HOLD_MS = 75L

        private const val MENU_SHORTCUTS = 1
        private const val MENU_RIGHT_CLICK = 2
        private const val MENU_INFO = 3
        private const val MENU_FULLSCREEN = 4
        private const val MENU_DISCONNECT = 5

        private val SHORTCUTS = listOf(
            MacShortcut("聚焦搜索", "⌘Space", intArrayOf(Keysyms.SUPER_LEFT), 0x20),
            MacShortcut("切换应用", "⌘⇥", intArrayOf(Keysyms.SUPER_LEFT), Keysyms.TAB),
            MacShortcut("调度中心", "⌃↑", intArrayOf(Keysyms.CONTROL_LEFT), Keysyms.UP),
            MacShortcut("应用窗口", "⌃↓", intArrayOf(Keysyms.CONTROL_LEFT), Keysyms.DOWN),
            MacShortcut("复制", "⌘C", intArrayOf(Keysyms.SUPER_LEFT), 'c'.code),
            MacShortcut("粘贴", "⌘V", intArrayOf(Keysyms.SUPER_LEFT), 'v'.code),
            MacShortcut("撤销", "⌘Z", intArrayOf(Keysyms.SUPER_LEFT), 'z'.code),
            MacShortcut("全选", "⌘A", intArrayOf(Keysyms.SUPER_LEFT), 'a'.code),
            MacShortcut("关闭窗口", "⌘W", intArrayOf(Keysyms.SUPER_LEFT), 'w'.code),
            MacShortcut("退出应用", "⌘Q", intArrayOf(Keysyms.SUPER_LEFT), 'q'.code),
            MacShortcut("强制退出…", "⌥⌘⎋", intArrayOf(Keysyms.META_LEFT, Keysyms.SUPER_LEFT), Keysyms.ESCAPE),
            MacShortcut("锁定屏幕", "⌃⌘Q", intArrayOf(Keysyms.CONTROL_LEFT, Keysyms.SUPER_LEFT), 'q'.code),
        )
    }
}
