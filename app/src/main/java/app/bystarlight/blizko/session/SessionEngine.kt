// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.session

import android.graphics.Bitmap
import android.view.Surface
import app.bystarlight.blizko.crypto.InputCipher
import app.bystarlight.blizko.media.NativeVideoDecoder
import app.bystarlight.blizko.media.SessionVideoDecoder
import app.bystarlight.blizko.protocol.Ard
import app.bystarlight.blizko.protocol.BandwidthProfile
import app.bystarlight.blizko.protocol.ClientMessage
import app.bystarlight.blizko.protocol.DigitizerReport
import app.bystarlight.blizko.protocol.DisplayLayout
import app.bystarlight.blizko.protocol.EncryptedInput
import app.bystarlight.blizko.protocol.Keysyms
import app.bystarlight.blizko.protocol.MediaOffer
import app.bystarlight.blizko.protocol.MediaReply
import app.bystarlight.blizko.protocol.MediaVideoCodec
import app.bystarlight.blizko.protocol.Rectangle
import app.bystarlight.blizko.protocol.RectangleBody
import app.bystarlight.blizko.protocol.ServerEvent
import app.bystarlight.blizko.protocol.TouchContact
import app.bystarlight.blizko.protocol.VirtualDisplayMode
import app.bystarlight.blizko.protocol.VirtualDisplayRequest
import java.io.EOFException
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Inflater

enum class SessionMode(val label: String) { HIGH_PERFORMANCE("High Performance"), STANDARD("Standard") }
enum class ConnectionMode(val label: String) { AUTO("自动"), HIGH_PERFORMANCE("高性能"), STANDARD("标准") }
enum class VideoCodecPreference(val label: String) { HEVC("HEVC 4:4:4"), H264("H.264") }
enum class HidpiMode(val label: String) { AUTO("自动"), RETINA_2X("Retina 2×"), STANDARD_1X("标准 1×") }
enum class DisplaySource(val label: String) { DEVICE("匹配此设备"), MAC_DISPLAYS("匹配 Mac 显示器") }
enum class SessionPhase { CONNECTING, AUTHENTICATING, NEGOTIATING, STREAMING, FALLING_BACK, FAILED, CLOSED }

data class DeviceScreen(
    val widthDp: Int,
    val heightDp: Int,
    val density: Float,
    val portrait: Boolean = heightDp > widthDp,
    val vsyncPeriodNs: Long = 16_666_667L,
    val presentationLeadNs: Long = 20_000_000L,
)

data class SessionOptions(
    val host: String,
    val port: Int = 5900,
    val username: String,
    val password: String,
    val connectionMode: ConnectionMode = ConnectionMode.AUTO,
    val codec: VideoCodecPreference = VideoCodecPreference.HEVC,
    val hidpi: HidpiMode = HidpiMode.AUTO,
    val hdr: Boolean = false,
    val bandwidthProfile: BandwidthProfile = BandwidthProfile.FULL,
    val displaySource: DisplaySource = DisplaySource.DEVICE,
)

data class SessionStats(
    val packets: Int = 0,
    val expectedPackets: Int = 0,
    val pictures: Int = 0,
    val keyframes: Int = 0,
    val losses: Int = 0,
    val rejected: Int = 0,
    val overflowed: Int = 0,
    val bandwidthKbps: Int = 0,
    val oneWayDelayMs: Double = 0.0,
    val fps: Int = 0,
    val codec: String? = null,
    val decoder: String? = null,
    val serverIsSending: Boolean = false,
)

data class SessionSnapshot(
    val phase: SessionPhase = SessionPhase.CONNECTING,
    val targetMode: SessionMode? = null,
    val activeMode: SessionMode? = null,
    val connectionMessage: String = "",
    val fallbackReason: String? = null,
    val host: String = "",
    val port: Int = 5900,
    val username: String = "",
    val transportLabel: String = DirectTransportFactory.label,
    val serverName: String = "",
    val encrypted: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val scale: Double = 1.0,
    val hdr: Boolean = false,
    val virtualDisplay: Boolean = false,
    val locked: Boolean = false,
    val loginWindow: Boolean = false,
    val secureInput: Boolean = false,
    val pointerHidden: Boolean = false,
    val controlAllowed: Boolean = true,
    val nativeTouchSupported: Boolean = false,
    val nativeTouchMaxContacts: Int = 0,
    val requestedWidth: Int = 0,
    val requestedHeight: Int = 0,
    val requestedPointsWidth: Int = 0,
    val requestedPointsHeight: Int = 0,
    val hidpi: HidpiMode = HidpiMode.AUTO,
    val stats: SessionStats = SessionStats(),
    val error: String? = null,
)

interface SessionEvents {
    fun onSnapshot(snapshot: SessionSnapshot)
    /** Standard mode only: the bitmap was changed. It is reused by the engine, so copy before keeping it. */
    fun onFramebufferAvailable(bitmap: Bitmap)
    fun onClosed(message: String?, canReconnect: Boolean)
    fun onLog(line: String)
}

class SessionEngine(
    private val options: SessionOptions,
    deviceScreen: DeviceScreen,
    private val events: SessionEvents,
    private val transportFactory: TransportFactory = DirectTransportFactory,
) {
    @Volatile private var deviceScreen: DeviceScreen = deviceScreen
    @Volatile private var currentOptions: SessionOptions = options
    @Volatile private var stopped = false
    private val stopFlag = AtomicBoolean(false)
    private var worker: Thread? = null

    private val stateLock = Any()
    @Volatile private var state = SessionSnapshot(
        host = options.host, port = options.port, username = options.username,
        transportLabel = transportFactory.label, hidpi = options.hidpi,
    )
    private val logLines = ArrayDeque<String>()

    @Volatile private var connection: ArdConnection? = null
    @Volatile private var inputCipher: InputCipher? = null
    @Volatile private var mediaReceiver: MediaStreamReceiver? = null
    private var scheduler: ScheduledThreadPoolExecutor? = null

    // Input state
    private val inputLock = Any()
    private val heldInput = ArrayDeque<ByteArray>()
    @Volatile private var loginInputOpensAt = Long.MAX_VALUE
    @Volatile private var displayInputHoldUntil = 0L
    private var lastInputEventNanos = 0L
    @Volatile private var pointerX = 0
    @Volatile private var pointerY = 0
    @Volatile private var serverAcceptsHidReport = false
    @Volatile private var serverObserveOnly = false
    private var heldTouches: Pair<Long, List<DigitizerReport.Contact>>? = null
    private var loggedNativeTouch = false

    // Standard mode state
    private var inflater: Inflater? = null
    private var standardBitmap: Bitmap? = null
    private var standardLayout: DisplayLayout? = null
    private var standardDirty = false
    private var hasServerLayout = false
    private var awaitingStandardSelection = false
    private var layout: DisplayLayout? = null
    private var lastServerEventNanos = 0L
    private var layoutGraceDeadline = 0L
    private var physicalLayoutDeadline = 0L
    private var awaitingPhysicalLayout = false

    // High Performance state
    private var hp: HighPerformance? = null
    private val decoders = ArrayList<SessionVideoDecoder>()
    private var decodeQueue: java.util.concurrent.LinkedBlockingQueue<MediaStreamEvent.Picture>? = null
    private var decodeThread: Thread? = null
    private var pendingFrameSurface: Surface? = null
    private var frameTimes = ArrayDeque<Long>()
    private var lastDecoderErrorLog = 0L
    @Volatile private var pendingFailure: String? = null
    @Volatile private var streamIs420 = false

    private var activeMode: SessionMode? = null
    private var establishedServerAddress: java.net.InetAddress? = null
    private var tickCount = 0

    private inner class HighPerformance {
        lateinit var template: MediaOffer
        var requests: List<VirtualDisplayRequest> = emptyList()
        var offer: MediaOffer? = null
        var ports: MediaStreamReceiver.Ports? = null
        var boundPorts: MediaStreamReceiver.Ports? = null
        var portsAnnounced = false
        var offerOutstanding = false
        var changeOutstanding = false
        var layoutSinceChange = false
        var hasStreamed = false
        var desired: List<VirtualDisplayMode> = emptyList()
        var applied: List<VirtualDisplayMode> = emptyList()
        var reassertPending = false
        var reassertsWithoutVirtualLayout = 0
        var unansweredOffers = 0
        var requestSerial = 0L
        var allowsHdr = false
        var hdrPorts: List<Boolean> = emptyList()
        var changeDeadlineNanos = 0L
        var offerDeadlineNanos = 0L
        var lastAnswerAtNanos = 0L
        var watchEpochNanos = 0L
        var firstPictureSeen = false
        var unackedFailures = 0
        var triedH264Fallback = false
        var decoderName = NativeVideoDecoder.decoderName
    }

    private sealed class AttemptOutcome {
        data class Finished(val message: String?, val canReconnect: Boolean) : AttemptOutcome()
        data class RetryStandard(val message: String) : AttemptOutcome()
        data class Fatal(val message: String?, val canReconnect: Boolean) : AttemptOutcome()
    }

    private class FallbackException(message: String) : Exception(message)
    private class FatalSessionException(message: String) : Exception(message)

    fun start() {
        if (worker != null) return
        worker = Thread({ run() }, "blizko-session").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!stopFlag.compareAndSet(false, true)) return
        val releases = synchronized(inputLock) { buildReleaseTouchesLocked() }
        val conn = connection
        if (conn != null && releases.isNotEmpty()) {
            for (msg in releases) try { conn.send(msg) } catch (_: Exception) {}
        }
        stopped = true
        connection?.close()
        scheduler?.shutdownNow()
        worker?.interrupt()
    }

    fun isStopped(): Boolean = stopFlag.get()

    fun snapshot(): SessionSnapshot {
        val base = synchronized(stateLock) {
            val now = System.nanoTime()
            while (frameTimes.isNotEmpty() && now - frameTimes.first() > 1_000_000_000L) frameTimes.removeFirst()
            val fps = frameTimes.size
            state.copy(stats = state.stats.copy(fps = fps))
        }
        val receiver = mediaReceiver ?: return base
        if (base.activeMode != SessionMode.HIGH_PERFORMANCE) return base
        val video = try { receiver.videoStatistics(0) } catch (_: Exception) { return base }
        val stats = base.stats.copy(
            packets = video.packets,
            expectedPackets = video.expectedPackets,
            pictures = video.pictures,
            keyframes = video.keyframes,
            losses = video.losses,
            rejected = video.rejected,
            overflowed = video.overflowed,
            bandwidthKbps = video.bandwidthEstimate,
            oneWayDelayMs = video.oneWayDelay * 1000.0,
            codec = video.codec?.let {
                if (it == MediaVideoCodec.HEVC) (if (streamIs420) "HEVC 4:2:0" else "HEVC 4:4:4") else "H.264"
            } ?: base.stats.codec,
            serverIsSending = video.serverIsSending,
        )
        return base.copy(stats = stats)
    }

    fun logs(): List<String> = synchronized(logLines) { logLines.toList() }

    private fun log(line: String) {
        val stamped = "%.2f %s".format((System.nanoTime() % 1_000_000_000L) / 1e9, line)
        synchronized(logLines) {
            logLines.addLast(line)
            while (logLines.size > 200) logLines.removeFirst()
        }
        android.util.Log.i("BlizkoSession", line)
        events.onLog(line)
    }

    private fun updateState(transform: (SessionSnapshot) -> SessionSnapshot) {
        synchronized(stateLock) { state = transform(state) }
        events.onSnapshot(snapshot())
    }

    private fun pushSnapshot() = events.onSnapshot(snapshot())

    // MARK: Lifecycle

    private fun run() {
        val modes = when (currentOptions.connectionMode) {
            ConnectionMode.AUTO -> listOf(SessionMode.HIGH_PERFORMANCE, SessionMode.STANDARD)
            ConnectionMode.HIGH_PERFORMANCE -> listOf(SessionMode.HIGH_PERFORMANCE)
            ConnectionMode.STANDARD -> listOf(SessionMode.STANDARD)
        }
        var fallbackReason: String? = null
        for ((index, mode) in modes.withIndex()) {
            if (stopped) return
            if (index > 0) {
                log("Falling back to Standard mode: ${fallbackReason ?: "High Performance was unavailable"}")
                updateState {
                    it.copy(
                        phase = SessionPhase.FALLING_BACK, targetMode = mode, activeMode = null,
                        fallbackReason = fallbackReason, error = null,
                        connectionMessage = "高性能模式不可用，正在尝试标准模式…",
                    )
                }
            }
            when (val outcome = runAttempt(mode)) {
                is AttemptOutcome.Finished -> { finish(outcome.message, outcome.canReconnect); return }
                is AttemptOutcome.RetryStandard -> {
                    fallbackReason = outcome.message
                    if (mode == SessionMode.HIGH_PERFORMANCE && currentOptions.connectionMode == ConnectionMode.AUTO) continue
                    finish(outcome.message, canReconnect = true); return
                }
                is AttemptOutcome.Fatal -> { finish(outcome.message, outcome.canReconnect); return }
            }
        }
    }

    private fun finish(message: String?, canReconnect: Boolean) {
        cleanupAttempt()
        val phase = if (message == null) SessionPhase.CLOSED else SessionPhase.FAILED
        updateState { it.copy(phase = phase, error = message, connectionMessage = message ?: "已断开连接") }
        events.onClosed(message, canReconnect && !stopped)
    }

    private fun runAttempt(mode: SessionMode): AttemptOutcome {
        val opts = currentOptions
        val connectingPrefix = if (transportFactory === DirectTransportFactory) "正在连接" else "正在通过 ${transportFactory.label} 连接"
        updateState {
            it.copy(
                phase = SessionPhase.CONNECTING, targetMode = mode, activeMode = null, serverName = "",
                encrypted = false, error = null, connectionMessage = "$connectingPrefix ${opts.host}:${opts.port}…",
                host = opts.host, port = opts.port, username = opts.username,
                transportLabel = transportFactory.label, hidpi = opts.hidpi,
            )
        }
        val conn = ArdConnection(opts.host, opts.port, opts.username, opts.password, transportFactory) { line -> log(line) }
        connection = conn
        try {
            conn.connect()
        } catch (e: ArdException) {
            conn.close()
            val fatal = e.kind == ArdException.Kind.AUTHENTICATION || e.kind == ArdException.Kind.REFUSED
            return if (!fatal && mode == SessionMode.HIGH_PERFORMANCE && opts.connectionMode == ConnectionMode.AUTO) AttemptOutcome.RetryStandard(e.message ?: "无法连接")
            else AttemptOutcome.Fatal(e.message, !fatal)
        }
        updateState { it.copy(phase = SessionPhase.AUTHENTICATING, connectionMessage = "正在登录 ${opts.host}…") }
        try {
            conn.handshake()
        } catch (e: ArdException) {
            conn.close()
            val fatal = e.kind == ArdException.Kind.AUTHENTICATION || e.kind == ArdException.Kind.REFUSED || e.kind == ArdException.Kind.NOT_MAC
            return if (!fatal && mode == SessionMode.HIGH_PERFORMANCE && opts.connectionMode == ConnectionMode.AUTO) AttemptOutcome.RetryStandard(e.message ?: "登录失败")
            else AttemptOutcome.Fatal(e.message, e.kind == ArdException.Kind.TRANSPORT)
        }
        val est = conn.established ?: run { conn.close(); return AttemptOutcome.Fatal("Mac 未完成握手。", true) }
        if (mode == SessionMode.HIGH_PERFORMANCE && !est.serverInit.supportsHighPerformance) {
            conn.close()
            val msg = "这台 Mac 不支持高性能模式。"
            return if (opts.connectionMode == ConnectionMode.AUTO) AttemptOutcome.RetryStandard(msg) else AttemptOutcome.Fatal(msg, false)
        }
        try {
            runSession(conn, est, mode)
            if (stopped) return AttemptOutcome.Fatal(null, false)
            val failure = pendingFailure
            if (failure != null) {
                conn.close()
                return if (mode == SessionMode.HIGH_PERFORMANCE && opts.connectionMode == ConnectionMode.AUTO) AttemptOutcome.RetryStandard(failure)
                else AttemptOutcome.Fatal(failure, canReconnect = true)
            }
            return AttemptOutcome.Finished(null, canReconnect = true)
        } catch (e: FallbackException) {
            conn.close()
            return AttemptOutcome.RetryStandard(e.message ?: "高性能模式连接失败")
        } catch (e: FatalSessionException) {
            conn.close()
            return AttemptOutcome.Fatal(e.message, true)
        } catch (e: ArdException) {
            conn.close()
            return if (mode == SessionMode.HIGH_PERFORMANCE && opts.connectionMode == ConnectionMode.AUTO) AttemptOutcome.RetryStandard(e.message ?: "高性能模式连接失败")
            else AttemptOutcome.Fatal(e.message, e.kind == ArdException.Kind.TRANSPORT)
        } catch (e: Exception) {
            conn.close()
            if (stopped) return AttemptOutcome.Fatal(null, false)
            val msg = e.message ?: e.javaClass.simpleName
            return if (mode == SessionMode.HIGH_PERFORMANCE && opts.connectionMode == ConnectionMode.AUTO) AttemptOutcome.RetryStandard(msg)
            else AttemptOutcome.Fatal("连接中断：$msg", true)
        } finally {
            cleanupAttempt()
        }
    }

    private fun cleanupAttempt() {
        scheduler?.shutdownNow()
        scheduler = null
        mediaReceiver?.stop()
        mediaReceiver = null
        decodeThread?.interrupt()
        try { decodeThread?.join(500) } catch (_: InterruptedException) {}
        decodeThread = null
        decodeQueue?.clear()
        decodeQueue = null
        decoders.forEach { try { it.close() } catch (_: Exception) {} }
        decoders.clear()
        standardBitmap?.recycle()
        standardBitmap = null
        try { inflater?.end() } catch (_: Exception) {}
        inflater = null
        hp = null
        activeMode = null
        awaitingPhysicalLayout = false
        awaitingStandardSelection = false
        hasServerLayout = false
        layout = null
        standardLayout = null
        synchronized(inputLock) {
            heldInput.clear()
            heldTouches = null
        }
        serverAcceptsHidReport = false
        serverObserveOnly = false
        loggedNativeTouch = false
        loginInputOpensAt = Long.MAX_VALUE
        displayInputHoldUntil = 0L
        try { connection?.close() } catch (_: Exception) {}
    }

    private fun runSession(conn: ArdConnection, est: ArdConnection.Established, mode: SessionMode) {
        val init = est.serverInit
        activeMode = mode
        establishedServerAddress = est.serverAddress
        inputCipher = conn.inputCipher
        serverAcceptsHidReport = init.acceptedMessages?.contains(Ard.C_HID_REPORT) == true
        serverObserveOnly = init.observeOnly
        synchronized(inputLock) { heldTouches = null }
        loggedNativeTouch = false
        hasServerLayout = false; layout = null; standardLayout = null; standardBitmap = null
        frameTimes.clear()
        lastServerEventNanos = System.nanoTime()
        loginInputOpensAt = lastServerEventNanos + 2_600_000_000L
        displayInputHoldUntil = 0L
        lastInputEventNanos = lastServerEventNanos
        pendingFailure = null
        awaitingPhysicalLayout = false
        awaitingStandardSelection = false
        layoutGraceDeadline = 0L
        physicalLayoutDeadline = 0L
        inflater = Inflater()
        tickCount = 0
        val opts = currentOptions
        updateState {
            it.copy(
                phase = SessionPhase.NEGOTIATING, targetMode = mode, activeMode = null, error = null,
                serverName = init.name, encrypted = est.encrypted,
                nativeTouchSupported = false, nativeTouchMaxContacts = 0,
                connectionMessage = if (mode == SessionMode.HIGH_PERFORMANCE) "正在建立高性能模式…" else "正在准备标准模式…",
                stats = SessionStats(decoder = if (mode == SessionMode.HIGH_PERFORMANCE) NativeVideoDecoder.decoderName else "Android Canvas (lossless zlib)"),
            )
        }
        log("handshake finished (${est.encrypted.let { if (it) "encrypted" else "not encrypted" }}, login type ${est.usedSecurityType}, hidTouch=$serverAcceptsHidReport); starting ${mode.label}")

        val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "session-tick").apply { isDaemon = true } }
        scheduler = executor
        executor.scheduleAtFixedRate({ try { tick() } catch (e: Exception) { log("timer: ${e.message}") } }, 100, 100, TimeUnit.MILLISECONDS)

        when (mode) {
            SessionMode.STANDARD -> {
                conn.setPixelFormat(app.bystarlight.blizko.protocol.PixelFormat.BGRX)
                conn.send(ClientMessage.setEncodings(Ard.ENCODINGS_STANDARD_FULL))
                conn.send(ClientMessage.setDisplay(null))
                layoutGraceDeadline = System.nanoTime() + 1_500_000_000L
            }
            SessionMode.HIGH_PERFORMANCE -> beginHighPerformanceFlow(conn, init)
        }

        while (!stopped) {
            val event: ServerEvent? = try {
                conn.nextEvent()
            } catch (e: EOFException) {
                if (stopped || pendingFailure != null) return
                return
            } catch (e: SocketTimeoutException) {
                if (stopped) return
                throw ArdException("Mac 没有响应。", ArdException.Kind.TRANSPORT, e)
            } catch (e: java.net.SocketException) {
                if (stopped) return
                pendingFailure?.let { throw ArdException(it, ArdException.Kind.TRANSPORT, e) }
                return
            } catch (e: ArdException) {
                if (stopped) return
                throw e
            } catch (e: Exception) {
                if (stopped) return
                throw ArdException("连接失败：${e.message ?: e.javaClass.simpleName}", ArdException.Kind.TRANSPORT, e)
            }
            lastServerEventNanos = System.nanoTime()
            if (event == null) return
            handleEvent(conn, event, mode)
        }
    }

    // MARK: High Performance start

    private fun beginHighPerformanceFlow(conn: ArdConnection, init: app.bystarlight.blizko.protocol.ServerInit) {
        val opts = currentOptions
        if (opts.displaySource == DisplaySource.MAC_DISPLAYS) {
            awaitingPhysicalLayout = true
            log("asking for the Mac's own displays, to make the virtual display like them")
            conn.setPixelFormat(app.bystarlight.blizko.protocol.PixelFormat.BGRX)
            conn.send(ClientMessage.setEncodings(Ard.ENCODINGS_STANDARD_FULL))
            physicalLayoutDeadline = System.nanoTime() + 2_000_000_000L
            return
        }
        beginHighPerformance(requestsForDevice())
    }

    private fun requestsForDevice(): List<VirtualDisplayRequest> {
        val screen = deviceScreen
        val scalePref = when (currentOptions.hidpi) {
            HidpiMode.AUTO -> if (screen.density >= 1.5f) 2 else 1
            HidpiMode.RETINA_2X -> 2
            HidpiMode.STANDARD_1X -> 1
        }
        // Keep the Mac's desktop readable: at 2x, use half the physical resolution in points when
        // the screen is large enough. Point size is the device's size in dp, capped only by fitting.
        return listOf(VirtualDisplayRequest(screen.widthDp, screen.heightDp, scalePref, 60.0, currentOptions.hdr))
    }

    private fun physicalLayoutArrived(found: DisplayLayout?) {
        if (!awaitingPhysicalLayout) return
        awaitingPhysicalLayout = false
        physicalLayoutDeadline = 0L
        if (found != null) {
            log("Mac layout flags=0x${found.flags.toString(16)} screens=" + found.screens.joinToString(", ") {
                "id=${it.id} ${it.pointWidth}x${it.pointHeight}pt ${it.pixelWidth}x${it.pixelHeight}px density=${it.density} flags=0x${it.flags.toString(16)}"
            })
        }
        var requests = found?.let { requestsMatching(it) } ?: emptyList()
        if (requests.isEmpty()) {
            log("the Mac did not say what its displays are; making one of 1440 × 900 points")
            requests = listOf(VirtualDisplayRequest(1440, 900, 1, 60.0, currentOptions.hdr))
        } else {
            log("the Mac's displays: " + requests.joinToString(", ") { "${it.pointWidth} × ${it.pointHeight} pt @${it.scale}x" })
            requests = requests.map { it.copy(wantsHDR = currentOptions.hdr) }
        }
        beginHighPerformance(requests)
    }

    private fun requestsMatching(layout: DisplayLayout): List<VirtualDisplayRequest> {
        // Another viewer's virtual displays are no guide, so prefer the Mac's own screens. A
        // Mac's console display can itself carry the dynamic-virtual flag (seen on an M2 Air),
        // and when it is the only screen it is still the one to copy.
        val screens = layout.screens.filter { !it.isDynamicVirtual }.ifEmpty { layout.screens }
            .sortedWith(compareBy({ if (it.isMain) 0 else 1 }, { it.pointLeft }, { it.pointTop }))
        return screens.take(1).map { screen ->
            val density = if (screen.density >= 1.5) 2 else 1
            val fits = screen.pointWidth * density <= VirtualDisplayMode.MAX_PIXEL_WIDTH &&
                screen.pointHeight * density <= VirtualDisplayMode.MAX_PIXEL_HEIGHT
            VirtualDisplayRequest(screen.pointWidth, screen.pointHeight, if (fits) density else 1, 60.0, currentOptions.hdr)
        }
    }

    private fun modeFor(request: VirtualDisplayRequest, profile: BandwidthProfile, allowsHDR: Boolean): VirtualDisplayMode {
        var width = request.pointWidth
        var height = request.pointHeight
        if (profile == BandwidthProfile.CONSTRAINED) {
            width = maxOf(16, width / 16 * 16)
            height = maxOf(16, height / 16 * 16)
        }
        var mode = VirtualDisplayMode.fitting(width, height, request.scale, request.refreshRate, request.wantsHDR && allowsHDR)
        if (profile == BandwidthProfile.CONSTRAINED) {
            val scale = mode.pixelWidth / maxOf(1, mode.pointWidth)
            mode = mode.copy(
                pointWidth = (mode.pointWidth / 16 * 16).coerceAtLeast(16),
                pointHeight = (mode.pointHeight / 16 * 16).coerceAtLeast(16),
            ).let { it.copy(pixelWidth = it.pointWidth * scale, pixelHeight = it.pointHeight * scale) }
        }
        return mode
    }

    private fun beginHighPerformance(requests: List<VirtualDisplayRequest>) {
        val opts = currentOptions
        val codec = if (opts.codec == VideoCodecPreference.HEVC) MediaVideoCodec.HEVC else MediaVideoCodec.H264
        val allowsHDR = opts.hdr && opts.bandwidthProfile == BandwidthProfile.FULL
        val desired = requests.map { modeFor(it, opts.bandwidthProfile, allowsHDR) }
        val firstMode = desired.firstOrNull()
        val useHw420 = !allowsHDR && firstMode != null &&
            SessionVideoDecoder.findHardwareDecoder(codec, firstMode.pixelWidth, firstMode.pixelHeight) != null
        val pixelFormats = if (useHw420) app.bystarlight.blizko.protocol.MediaOfferVideo.PIXEL_FORMATS_420_ONLY
            else app.bystarlight.blizko.protocol.MediaOfferVideo.PIXEL_FORMATS_ALL
        val template = MediaOffer.make(1, codec, opts.bandwidthProfile, pixelFormats)
        val state = HighPerformance()
        state.template = template
        state.requests = requests
        state.desired = desired
        state.applied = desired
        state.allowsHdr = allowsHDR
        state.changeOutstanding = true
        state.changeDeadlineNanos = System.nanoTime() + 8_000_000_000L
        state.requestSerial = 1
        hp = state
        val conn = connection ?: throw FatalSessionException("连接已结束")
        conn.send(ClientMessage.setDisplayConfiguration(desired, dynamic = true))
        conn.send(ClientMessage.setEncodings(Ard.ENCODINGS_HIGH_PERFORMANCE))
        updateRequested(desired)
        val label = if (opts.codec == VideoCodecPreference.HEVC) (if (useHw420) "HEVC 4:2:0" else "HEVC 4:4:4") else "H.264"
        log("asking for $label pictures on " + describe(desired))
    }

    private fun describe(modes: List<VirtualDisplayMode>): String =
        modes.joinToString(" and ") { "${it.pointWidth} × ${it.pointHeight} pt (${it.pixelWidth} × ${it.pixelHeight} px${if (it.isHDR) ", HDR" else ""})" }

    private fun updateRequested(modes: List<VirtualDisplayMode>) {
        val first = modes.firstOrNull() ?: return
        updateState {
            it.copy(
                requestedWidth = first.pixelWidth, requestedHeight = first.pixelHeight,
                requestedPointsWidth = first.pointWidth, requestedPointsHeight = first.pointHeight,
                hidpi = currentOptions.hidpi,
            )
        }
    }

    private fun sendOpeningDisplays() {
        val state = hp ?: return
        val modes = List(maxOf(1, state.template.videos.size)) { VirtualDisplayMode.OPENING }
        val conn = connection ?: return
        conn.send(ClientMessage.setDisplayConfiguration(modes, dynamic = false))
        log("asked for virtual displays at the opening size: ${describe(modes)}")
        state.desired = modes; state.applied = modes
        state.changeOutstanding = true; state.layoutSinceChange = false
        state.requestSerial++
        state.changeDeadlineNanos = System.nanoTime() + 15_000_000_000L
        updateRequested(modes)
    }

    private fun sendDisplayChange(isReassertion: Boolean = false) {
        val state = hp ?: return
        val conn = connection ?: return
        val legs = state.template.videos.size
        val modes = state.desired.take(legs)
        if (modes.size != legs) return
        conn.send(ClientMessage.setDisplayConfiguration(modes, dynamic = true))
        state.applied = state.desired
        state.changeOutstanding = true
        state.layoutSinceChange = false
        state.requestSerial++
        state.changeDeadlineNanos = System.nanoTime() + 15_000_000_000L
        // The Mac re-centres its pointer on a reconfiguration and discards input briefly. Hold
        // only a moment here: when the size is unchanged the Mac answers with ports and no new
        // layout, so waiting for a layout to lift the hold would swallow input for 15 seconds.
        displayInputHoldUntil = System.nanoTime() + 1_000_000_000L
        log((if (isReassertion) "asked again for virtual displays: " else "asked for virtual displays: ") + describe(modes))
        updateRequested(modes)
        if (!isReassertion) {
            state.lastAnswerAtNanos = 0L
            state.unackedFailures = 0
        }
        pushSnapshot()
    }

    private fun reassertVirtualDisplays() {
        val state = hp ?: return
        if (!state.hasStreamed) return
        if (state.changeOutstanding || state.offerOutstanding) { state.reassertPending = true; return }
        sendDisplayChange(isReassertion = true)
    }

    // MARK: Events

    private fun handleEvent(conn: ArdConnection, event: ServerEvent, mode: SessionMode) {
        when (event) {
            is ServerEvent.UpdateBegan -> {}
            ServerEvent.UpdateEnded -> {
                if (mode == SessionMode.STANDARD && standardDirty) {
                    standardDirty = false
                    standardBitmap?.let { events.onFramebufferAvailable(it) }
                }
            }
            ServerEvent.Bell -> log("bell from the Mac")
            is ServerEvent.CutText -> log("cut text (${event.text.length} chars)")
            is ServerEvent.Status -> handleStatus(event.code)
            is ServerEvent.Pasteboard -> log("pasteboard announcement (${event.compressedLength} bytes)")
            is ServerEvent.Notice -> log("notice: ${event.description}")
            is ServerEvent.RectangleEvent -> handleRectangle(conn, event.rectangle, mode)
        }
    }

    private fun handleStatus(code: Int) {
        when (code) {
            1 -> log("the Mac's user ended the session")
            2 -> {}
            4 -> {}
            9 -> { updateState { it.copy(controlAllowed = true) }; refreshTouchCapability() }
            10 -> { updateState { it.copy(controlAllowed = false) }; refreshTouchCapability(); log("the Mac does not allow control right now") }
            11 -> updateState { it.copy(pointerHidden = true) }
            12 -> updateState { it.copy(pointerHidden = false) }
            17 -> log("a login or logout happened at the Mac")
            else -> {}
        }
    }

    private fun handleRectangle(conn: ArdConnection, rect: Rectangle, mode: SessionMode) {
        val body = rect.body
        if (mode == SessionMode.STANDARD && layout == null && !hasServerLayout && (body is RectangleBody.Raw || body is RectangleBody.Zlib)) {
            applyStandardLayout(conn, DisplayLayout.single(conn.established!!.serverInit.framebufferWidth, conn.established!!.serverInit.framebufferHeight))
        }
        when (body) {
            is RectangleBody.DisplayLayoutBody -> {
                if (mode == SessionMode.HIGH_PERFORMANCE && awaitingPhysicalLayout) {
                    physicalLayoutArrived(body.layout)
                } else {
                    hasServerLayout = true
                    when (mode) {
                        SessionMode.STANDARD -> applyStandardLayout(conn, body.layout)
                        SessionMode.HIGH_PERFORMANCE -> applyHighPerformanceLayout(conn, body.layout)
                    }
                }
            }
            RectangleBody.DesktopSize -> {
                if (mode == SessionMode.STANDARD && !hasServerLayout && rect.header.width > 0 && rect.header.height > 0) {
                    applyStandardLayout(conn, DisplayLayout.single(rect.header.width, rect.header.height))
                }
            }
            is RectangleBody.MediaStream -> if (mode == SessionMode.HIGH_PERFORMANCE) {
                try { handleMediaReply(conn, MediaReply.parse(body.body)) }
                catch (e: Exception) { throw FallbackException("无法解析媒体回复：${e.message}") }
            }
            is RectangleBody.Raw -> if (mode == SessionMode.STANDARD) writeStandardPixels(rect.header.x, rect.header.y, rect.header.width, rect.header.height, body.pixels)
            is RectangleBody.Zlib -> if (mode == SessionMode.STANDARD) writeStandardZlib(rect.header.x, rect.header.y, rect.header.width, rect.header.height, body.chunk)
            RectangleBody.CursorPosition -> {}
            is RectangleBody.CursorImage -> {}
            is RectangleBody.KeyboardSource -> updateState { it.copy(secureInput = body.secureInputActive) }
            is RectangleBody.Adaptive, is RectangleBody.Zrle -> log("stepped over picture encoding ${rect.header.encoding} in Standard mode")
            is RectangleBody.Rekey -> throw FallbackException("服务器在会话中途更换了密钥。")
            is RectangleBody.Unusable -> log("stepped over ${rect.header.encoding}: ${body.reason}")
            RectangleBody.LastRectangle, RectangleBody.Ignored -> {}
        }
    }

    // MARK: Standard mode

    private fun applyStandardLayout(conn: ArdConnection, newLayout: DisplayLayout) {
        layout = newLayout
        val maxPixels = 24_000_000L
        if (newLayout.screens.size > 1 && newLayout.currentScreen == null &&
            newLayout.framebufferWidth.toLong() * newLayout.framebufferHeight > 16_000_000L && !awaitingStandardSelection) {
            val chosen = newLayout.screens.firstOrNull { it.isMain } ?: newLayout.screens.first()
            awaitingStandardSelection = true
            log("framebuffer is large (${newLayout.framebufferWidth} × ${newLayout.framebufferHeight}); asking for the main display ${chosen.id}")
            conn.send(ClientMessage.setDisplay(chosen.id))
        }
        val w = newLayout.framebufferWidth; val h = newLayout.framebufferHeight
        if (w <= 0 || h <= 0 || w.toLong() * h > maxPixels) {
            throw FatalSessionException("Mac 的显示器（${w} × ${h} 像素）超出此设备支持的范围。")
        }
        awaitingStandardSelection = false
        layoutGraceDeadline = 0L
        val existing = standardBitmap
        if (existing == null || existing.width != w || existing.height != h) {
            try {
                existing?.recycle()
                standardBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                throw FatalSessionException("内存不足，无法创建 ${w} × ${h} 的画面。")
            }
        }
        standardLayout = newLayout
        updateState {
            it.copy(
                phase = SessionPhase.STREAMING, activeMode = SessionMode.STANDARD,
                width = w, height = h, scale = newLayout.outputScale, virtualDisplay = newLayout.onVirtualDisplay,
                locked = newLayout.lockScreen, loginWindow = newLayout.loginWindow,
                connectionMessage = "标准模式 · ${w} × ${h}",
                stats = it.stats.copy(codec = "Lossless zlib (BGRX)"), error = null,
            )
        }
        refreshTouchCapability()
        standardDirty = true
        conn.send(ClientMessage.autoFramebufferUpdate(0L, w, h))
        conn.send(ClientMessage.framebufferUpdateRequest(false, 0, 0, w, h))
        log("Standard mode layout: ${newLayout.screens.joinToString(", ") { "${it.pixelWidth} × ${it.pixelHeight} px @${"%.1f".format(it.density)}x" }}, flags 0x${newLayout.flags.toString(16)}")
        standardBitmap?.let { events.onFramebufferAvailable(it) }
    }

    private fun writeStandardPixels(x: Int, y: Int, w: Int, h: Int, raw: ByteArray) {
        val bitmap = standardBitmap ?: return
        if (x < 0 || y < 0 || x + w > bitmap.width || y + h > bitmap.height) { log("rectangle $x,$y ${w}x$h outside framebuffer"); return }
        if (w <= 0 || h <= 0) return
        if (raw.size != w * h * 4) throw ArdException("Uncompressed rectangle of ${raw.size} bytes for ${w}x$h pixels", ArdException.Kind.PROTOCOL)
        val pixels = IntArray(w * h)
        var src = 0
        for (i in pixels.indices) {
            val b = raw[src].toInt() and 0xff; val g = raw[src + 1].toInt() and 0xff; val r = raw[src + 2].toInt() and 0xff
            pixels[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            src += 4
        }
        try { bitmap.setPixels(pixels, 0, w, x, y, w, h) } catch (e: Exception) { log("setPixels failed: ${e.message}"); return }
        standardDirty = true
    }

    private fun writeStandardZlib(x: Int, y: Int, w: Int, h: Int, chunk: ByteArray) {
        val bitmap = standardBitmap ?: return
        if (x < 0 || y < 0 || x + w > bitmap.width || y + h > bitmap.height) { log("zlib rectangle outside framebuffer"); return }
        val expected = w * h * 4
        if (expected <= 0) return
        val inf = inflater ?: Inflater().also { inflater = it }
        val raw = ByteArray(expected)
        try {
            inf.setInput(chunk)
            var offset = 0
            while (offset < expected) {
                val n = inf.inflate(raw, offset, expected - offset)
                offset += n
                if (n == 0) {
                    if (inf.needsDictionary()) throw ArdException("zlib stream needs a dictionary", ArdException.Kind.PROTOCOL)
                    if (inf.needsInput() || inf.finished()) break
                }
            }
            if (offset != expected) throw ArdException("zlib rectangle inflated to $offset of $expected bytes", ArdException.Kind.PROTOCOL)
        } catch (e: java.util.zip.DataFormatException) {
            throw ArdException("Corrupt zlib rectangle: ${e.message}", ArdException.Kind.PROTOCOL, e)
        }
        writeStandardPixels(x, y, w, h, raw)
    }

    // MARK: High Performance negotiation

    private fun applyHighPerformanceLayout(conn: ArdConnection, newLayout: DisplayLayout) {
        layout = newLayout
        val isVirtual = newLayout.onVirtualDisplay
        updateState {
            it.copy(
                width = newLayout.framebufferWidth, height = newLayout.framebufferHeight,
                scale = newLayout.outputScale, virtualDisplay = isVirtual,
                locked = newLayout.lockScreen, loginWindow = newLayout.loginWindow,
            )
        }
        refreshTouchCapability()
        conn.setPixelFormat(app.bystarlight.blizko.protocol.PixelFormat.BGRX)
        // The picture never travels this way; arming paces cursor shapes and layouts.
        conn.send(ClientMessage.autoFramebufferUpdate(0L, newLayout.framebufferWidth, newLayout.framebufferHeight))
        conn.send(ClientMessage.autoPasteboard(true))
        val state = hp ?: return
        if (isVirtual) {
            // The Mac re-centres its pointer on the new displays and discards input from the
            // request until about half a second after the layout. The hold placed while waiting
            // for a change is replaced here by one second after every layout, even when the port
            // message cleared changeOutstanding before this layout arrived.
            displayInputHoldUntil = System.nanoTime() + 1_000_000_000L
            state.layoutSinceChange = true
            state.reassertsWithoutVirtualLayout = 0
            offerIfReady(conn)
        } else if (state.reassertsWithoutVirtualLayout < 1) {
            state.reassertsWithoutVirtualLayout++
            reassertVirtualDisplays()
        } else {
            log("the layout is not of this session's displays, and asking for them again did not bring them back")
        }
    }

    private fun handleMediaReply(conn: ArdConnection, reply: MediaReply) {
        val state = hp ?: return
        when (reply) {
            is MediaReply.Ports -> {
                val videoPorts = ArrayList<Int>(); videoPorts.add(reply.video)
                reply.secondVideo?.let { videoPorts.add(it) }
                val all = listOf(reply.audio) + videoPorts
                if (all.any { it < 1024 } || all.toSet().size != all.size) {
                    throw FallbackException("Mac 指定的媒体端口不可用。")
                }
                if (state.offerOutstanding) { log("the Mac named its media ports again while an offer is out"); return }
                state.ports = MediaStreamReceiver.Ports(reply.audio, videoPorts)
                state.hdrPorts = reply.hdr
                state.portsAnnounced = true
                state.changeOutstanding = false
                state.changeDeadlineNanos = 0L
                log("the Mac named its media ports: sound ${reply.audio}, pictures $videoPorts" + if (reply.hdr.any { it }) ", HDR ${reply.hdr}" else "")
                if (!offerIfReady(conn) && state.reassertPending) {
                    state.reassertPending = false
                    sendDisplayChange(isReassertion = true)
                }
            }
            is MediaReply.Answer -> {
                if (!state.offerOutstanding) { log("the Mac answered an offer that is not out"); return }
                log("the Mac accepted the media offer")
                state.offerOutstanding = false
                state.offerDeadlineNanos = 0L
                state.portsAnnounced = false
                state.unansweredOffers = 0
                state.lastAnswerAtNanos = System.nanoTime()
                state.watchEpochNanos = state.lastAnswerAtNanos
                state.unackedFailures = 0
                state.hasStreamed = true
                conn.send(ClientMessage.setEncodings(Ard.ENCODINGS_HIGH_PERFORMANCE))
                if (state.desired != state.applied) sendDisplayChange()
                else if (state.reassertPending) { state.reassertPending = false; sendDisplayChange(isReassertion = true) }
            }
            is MediaReply.Failure -> {
                log("the Mac refused the media offer: kind=${reply.kind}, subCode=${reply.subCode}")
                val offeredCodec = state.template.videos.firstOrNull()?.codec
                if (!reply.heldByAnotherViewer && offeredCodec == MediaVideoCodec.HEVC && !state.triedH264Fallback) {
                    // Some Macs cannot configure an HEVC 4:4:4 stream for the display they just made
                    // (kind 2, subCode 0). High Performance also offers H.264; ask for a fresh media
                    // configuration with H.264 rather than dropping to Standard mode.
                    state.triedH264Fallback = true
                    state.offerOutstanding = false
                    state.offerDeadlineNanos = 0L
                    state.portsAnnounced = false
                    state.template = MediaOffer.make(1, MediaVideoCodec.H264, currentOptions.bandwidthProfile)
                    log("the Mac could not configure HEVC; retrying High Performance with H.264")
                    sendDisplayChange(isReassertion = true)
                    return
                }
                val reason = when {
                    reply.heldByAnotherViewer -> "另一个查看器正在使用这台 Mac 的高性能媒体流。"
                    reply.noConfiguration -> "Mac 无法根据所请求的显示器创建媒体流（kind=${reply.kind}, subCode=${reply.subCode}）。"
                    else -> "Mac 拒绝了高性能媒体报价（kind=${reply.kind}, subCode=${reply.subCode}）。"
                }
                throw FallbackException(reason)
            }
            is MediaReply.Unknown -> {}
        }
    }

    private fun offerIfReady(conn: ArdConnection): Boolean {
        val state = hp ?: return false
        val layout = layout ?: return false
        val ports = state.ports ?: return false
        if (!state.portsAnnounced || state.offerOutstanding || !layout.onVirtualDisplay) return false
        val legs = state.template.videos.size
        val screens = layout.screens.take(legs)
        if (screens.size != legs) return false
        if (!state.layoutSinceChange) {
            val showing = screens.map { it.pixelWidth to it.pixelHeight }
            val asked = state.applied.map { it.pixelWidth to it.pixelHeight }
            if (showing != asked) return false
        }
        if (ports.video.size < legs) throw FallbackException("Mac 为显示器指定的画面端口数量不匹配。")
        val offer = MediaOffer.renewed(state.template)
        for ((index, screen) in screens.withIndex()) {
            val video = offer.videos[index]
            video.width = screen.pixelWidth; video.height = screen.pixelHeight
            val macMarkedHDR = index < state.hdrPorts.size && state.hdrPorts[index]
            val askedForHDR = index < state.applied.size && state.applied[index].isHDR
            video.offersHDR = macMarkedHDR && askedForHDR
            val useHw420 = !video.offersHDR &&
                SessionVideoDecoder.findHardwareDecoder(video.codec, video.width, video.height) != null
            offer.videos[index] = video.copy(
                pixelFormats = if (useHw420) app.bystarlight.blizko.protocol.MediaOfferVideo.PIXEL_FORMATS_420_ONLY
                else app.bystarlight.blizko.protocol.MediaOfferVideo.PIXEL_FORMATS_ALL
            )
        }
        val usedPorts = MediaStreamReceiver.Ports(ports.audio, ports.video.take(legs))
        state.portsAnnounced = false
        state.offerOutstanding = true
        state.requestSerial++
        val serial = state.requestSerial
        state.offerDeadlineNanos = System.nanoTime() + 10_000_000_000L
        val host = establishedServerAddress ?: throw FallbackException("没有可用的媒体地址。")
        var receiver = mediaReceiver
        try {
            if (receiver != null && state.boundPorts != usedPorts) {
                log("the Mac's media ports changed; binding the new ones")
                receiver.stop(); mediaReceiver = null; receiver = null
            }
            if (receiver == null) {
                val created = MediaStreamReceiver(host, usedPorts, offer, ::onMediaEvent, transportFactory) { line -> log(line) }
                try {
                    created.beginStream(offer)
                    created.start()
                } catch (e: Exception) {
                    created.stop(); throw e
                }
                mediaReceiver = created
                receiver = created
                state.boundPorts = usedPorts
            } else {
                receiver.beginStream(offer)
            }
        } catch (e: MediaAddressInUseException) {
            state.offerOutstanding = false
            throw FallbackException("此设备到这台 Mac 的另一个高性能会话正在占用媒体端口。")
        } catch (e: Exception) {
            state.offerOutstanding = false
            if (e is FallbackException) throw e
            throw FallbackException("无法打开媒体端口：${e.message ?: e.javaClass.simpleName}")
        }
        state.offer = offer
        if (decoders.isEmpty()) {
            for (i in 0 until legs) {
                val legIdx = i
                val decoder = SessionVideoDecoder(
                    onHardwareFrameRendered = { ssrc, pts, codec ->
                        if (!stopped) {
                            hp?.unackedFailures = 0
                            mediaReceiver?.acknowledge(legIdx, ssrc, pts)
                            onPictureDecoded(legIdx, codec, 0, isKeyframe = false)
                        }
                    },
                    onDecoderChanged = { name, is420 ->
                        streamIs420 = is420
                        hp?.decoderName = name
                        updateState { it.copy(stats = it.stats.copy(decoder = name)) }
                    },
                    onLog = { line -> log(line) },
                    vsyncPeriodNs = deviceScreen.vsyncPeriodNs,
                    presentationLeadNs = deviceScreen.presentationLeadNs,
                )
                decoders.add(decoder)
            }
        } else {
            decoders.forEach { it.resetForNewStream() }
        }
        if (decodeQueue == null) {
            val queue = java.util.concurrent.LinkedBlockingQueue<MediaStreamEvent.Picture>(256)
            decodeQueue = queue
            decodeThread = Thread({ decodeLoop(queue) }, "blizko-decode").apply { isDaemon = true; start() }
        } else {
            decodeQueue?.clear()
        }
        pendingFrameSurface?.let { surface -> decoders.firstOrNull()?.setSurface(surface) }
        state.firstPictureSeen = false
        state.unackedFailures = 0
        state.lastAnswerAtNanos = 0L
        state.watchEpochNanos = 0L
        conn.send(offer.message())
        log("offered ${offer.videos.first().codec.name} media for ${offer.videos.joinToString(" and ") { "${it.width} × ${it.height}${if (it.offersHDR) " HDR" else ""}" }}")
        pushSnapshot()
        return true
    }

    private fun expireChange() {
        val state = hp ?: return
        if (!state.changeOutstanding) return
        log("the Mac did not take up the display configuration in time")
        val unanswered = state.applied
        state.changeOutstanding = false
        state.changeDeadlineNanos = 0L
        state.applied = emptyList()
        state.reassertPending = false
        displayInputHoldUntil = 0L
        val opening = List(state.template.videos.size) { VirtualDisplayMode.OPENING }
        if (!state.hasStreamed && unanswered != opening) {
            sendOpeningDisplays()
        } else if (state.desired != unanswered && state.hasStreamed) {
            sendDisplayChange()
        }
    }

    private fun expireOffer() {
        val state = hp ?: return
        if (!state.offerOutstanding) return
        log("the Mac did not answer the media offer")
        state.offerOutstanding = false
        state.offerDeadlineNanos = 0L
        state.unansweredOffers++
        if (state.unansweredOffers > 1 || !state.hasStreamed) {
            failHighPerformance("The Mac did not answer the media offer.")
        } else {
            sendDisplayChange(isReassertion = true)
        }
    }

    private fun failHighPerformance(message: String) {
        if (pendingFailure != null || stopped) return
        pendingFailure = message
        connection?.close()
    }

    // MARK: Media events and decoder

    private fun decodeLoop(queue: java.util.concurrent.LinkedBlockingQueue<MediaStreamEvent.Picture>) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Throwable) {}
        try {
            while (!stopped) {
                val event = queue.take()
                if (stopped) return
                decodePicture(event)
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun decodePicture(event: MediaStreamEvent.Picture) {
        if (stopped) return
        val decoder = synchronized(stateLock) { decoders.getOrNull(event.leg) } ?: return
        val state = hp
        val curLayout = layout
        val w = curLayout?.screens?.getOrNull(event.leg)?.pixelWidth ?: this.state.width.coerceAtLeast(this.state.requestedWidth)
        val h = curLayout?.screens?.getOrNull(event.leg)?.pixelHeight ?: this.state.height.coerceAtLeast(this.state.requestedHeight)
        val pts = try {
            decoder.decode(event.unit, w, h)
        } catch (e: Throwable) {
            val now = System.nanoTime()
            if (now - lastDecoderErrorLog > 2_000_000_000L) {
                lastDecoderErrorLog = now
                log("decoder error: ${e.message ?: e.javaClass.simpleName}")
            }
            -1L
        }
        if (pts == SessionVideoDecoder.RESULT_ASYNC) {
            return
        }
        if (pts == SessionVideoDecoder.RESULT_WAITING) {
            if (state != null && pendingFrameSurface != null) {
                state.unackedFailures++
                if (state.unackedFailures >= 10) {
                    state.unackedFailures = 0
                    mediaReceiver?.requestKeyframe(event.leg)
                }
            }
            return
        }
        if (pts >= 0) {
            if (state != null) state.unackedFailures = 0
            mediaReceiver?.acknowledge(event.leg, event.unit.ssrc, pts)
            onPictureDecoded(event.leg, event.unit.codec, event.unit.totalBytes, event.unit.isKeyframe)
        } else if (state != null) {
            state.unackedFailures++
            // Frame-threaded decoding holds up to thread_count-1 pictures before its first output,
            // so wait for that pipeline to fill before asking the Mac for a fresh picture.
            if (state.unackedFailures == 8) {
                log("decoder produced no picture; asking the Mac to refresh")
                mediaReceiver?.requestRefresh(event.leg)
            } else if (state.unackedFailures >= 14) {
                state.unackedFailures = 0
                decoder.requestKeyframe()
                mediaReceiver?.requestKeyframe(event.leg)
            }
        }
    }

    private fun onMediaEvent(event: MediaStreamEvent) {
        when (event) {
            is MediaStreamEvent.Picture -> {
                if (stopped) return
                val queue = decodeQueue
                if (queue != null) {
                    if (!queue.offer(event)) {
                        log("decode queue full; requesting refresh")
                        mediaReceiver?.requestRefresh(event.leg)
                    }
                } else {
                    decodePicture(event)
                }
            }
            is MediaStreamEvent.Audio -> {}
            is MediaStreamEvent.PictureLoss -> { if (event.leg == 0) log("leg 0: packets lost; asked the Mac for a picture to restart from") }
            is MediaStreamEvent.Failed -> {
                if (!stopped) {
                    failHighPerformance(event.message)
                }
            }
        }
    }

    private fun onPictureDecoded(leg: Int, codec: MediaVideoCodec, totalBytes: Int, isKeyframe: Boolean) {
        var becameStreaming = false
        var shouldLog = false
        synchronized(stateLock) {
            val now = System.nanoTime()
            frameTimes.addLast(now)
            while (frameTimes.size > 240) frameTimes.removeFirst()
            val state = hp
            if (state != null && !state.firstPictureSeen) {
                state.firstPictureSeen = true
                becameStreaming = true
            }
            val current = this.state
            if (current.phase != SessionPhase.STREAMING || current.activeMode != SessionMode.HIGH_PERFORMANCE) {
                val layout = this.layout
                val firstW = layout?.framebufferWidth ?: current.requestedWidth
                val firstH = layout?.framebufferHeight ?: current.requestedHeight
                this.state = current.copy(
                    phase = SessionPhase.STREAMING, activeMode = SessionMode.HIGH_PERFORMANCE,
                    width = if (firstW > 0) firstW else current.width, height = if (firstH > 0) firstH else current.height,
                    connectionMessage = "高性能模式 · ${codec.name}",
                    error = null,
                )
                shouldLog = true
            }
        }
        if (becameStreaming) {
            val sizeNote = if (totalBytes > 0) " ($totalBytes bytes${if (isKeyframe) ", keyframe" else ""})" else ""
            log("first ${codec.name} picture decoded$sizeNote")
            updateState {
                it.copy(
                    phase = SessionPhase.STREAMING, activeMode = SessionMode.HIGH_PERFORMANCE,
                    hdr = (hp?.hdrPorts?.firstOrNull() == true) && (hp?.desired?.firstOrNull()?.isHDR == true),
                    connectionMessage = "高性能模式 · ${hp?.template?.videos?.firstOrNull()?.codec?.name ?: codec.name} 媒体流",
                )
            }
        } else if (shouldLog) {
            pushSnapshot()
        }
    }

    fun attachSurface(surface: Surface?) {
        val wasNull = pendingFrameSurface == null
        pendingFrameSurface = surface
        synchronized(stateLock) { decoders.firstOrNull()?.setSurface(surface) }
        if (wasNull && surface != null && hp?.hasStreamed == true) {
            mediaReceiver?.requestKeyframe(0)
        }
    }

    // MARK: Timer

    private fun tick() {
        if (stopped) return
        val now = System.nanoTime()
        flushHeldInputIfDue(now)
        tickCount++
        val mode = activeMode ?: return
        // A Mac sends a heartbeat every 2.1 s in every mode, idle or not.
        if (lastServerEventNanos > 0 && now - lastServerEventNanos >= 15_000_000_000L) {
            val message = "与 Mac 的连接没有响应了。"
            if (mode == SessionMode.HIGH_PERFORMANCE) failHighPerformance(message)
            else { pendingFailure = message; connection?.close() }
            return
        }
        if (mode == SessionMode.STANDARD) {
            if (layoutGraceDeadline > 0 && now >= layoutGraceDeadline && standardLayout == null) {
                layoutGraceDeadline = 0L
                val conn = connection ?: return
                log("no display layout arrived; going by the framebuffer's size")
                try { applyStandardLayout(conn, DisplayLayout.single(conn.established!!.serverInit.framebufferWidth, conn.established!!.serverInit.framebufferHeight)) }
                catch (e: Exception) { failStandard(e.message ?: "Could not prepare the framebuffer") }
            }
            return
        }
        val state = hp ?: return
        if (awaitingPhysicalLayout && physicalLayoutDeadline > 0 && now >= physicalLayoutDeadline) {
            physicalLayoutArrived(null)
        }
        if (state.changeOutstanding && state.changeDeadlineNanos > 0 && now >= state.changeDeadlineNanos) expireChange()
        if (state.offerOutstanding && state.offerDeadlineNanos > 0 && now >= state.offerDeadlineNanos) expireOffer()
        if (state.hasStreamed && state.lastAnswerAtNanos > 0) {
            val receiver = mediaReceiver ?: return
            val stats = try { receiver.videoStatistics(0) } catch (_: Exception) { return }
            val lastDatagram = receiver.videoLastDatagramNanos(0)
            val lastHeard = maxOf(stats.lastAuthenticPacketNanos, lastDatagram, state.lastAnswerAtNanos, state.watchEpochNanos)
            if (now - lastHeard >= 8_000_000_000L) {
                failHighPerformance("高性能媒体流没有数据了。")
                return
            }
            val waiting = stats.waitingForRestartSinceNanos
            if (waiting > 0 && now - maxOf(waiting, state.watchEpochNanos) >= 15_000_000_000L) {
                failHighPerformance("丢包后无法恢复高性能画面。")
                return
            }
            if (now - lastHeard > 3_000_000_000L && pendingFrameSurface == null) {
                // No surface is attached yet (app in the background); pictures are not shown, so
                // silence is expected and must not end the session.
                state.watchEpochNanos = now
            }
        }
    }

    private fun failStandard(message: String) {
        if (pendingFailure != null || stopped) return
        pendingFailure = message
        connection?.close()
    }

    // MARK: Input

    private fun effectiveInputOpenNanos(): Long = maxOf(loginInputOpensAt, displayInputHoldUntil)

    private fun flushHeldInputIfDue(now: Long) {
        if (now < effectiveInputOpenNanos()) return
        val conn = connection ?: return
        val batch = synchronized(inputLock) {
            if (heldInput.isEmpty()) return
            val list = ArrayList<ByteArray>(heldInput)
            heldInput.clear()
            list
        }
        for (message in batch) conn.send(message)
    }

    private fun deliverInput(messages: List<ByteArray>) {
        if (messages.isEmpty() || stopped) return
        val now = System.nanoTime()
        val conn = connection ?: return
        synchronized(inputLock) {
            if (now < effectiveInputOpenNanos()) {
                for (message in messages) {
                    heldInput.addLast(message)
                    while (heldInput.size > 4096) heldInput.removeFirst()
                }
            } else {
                // A waiting move or click goes out ahead of new events, in order.
                while (heldInput.isNotEmpty()) conn.send(heldInput.removeFirst())
                for (message in messages) conn.send(message)
            }
        }
    }

    private fun elapsedMicros(): Long = synchronized(inputLock) {
        val now = System.nanoTime()
        val delta = if (lastInputEventNanos == 0L) 0L else (now - lastInputEventNanos) / 1000L
        lastInputEventNanos = now
        delta.coerceIn(0L, 0xffff_ffffL)
    }

    private fun canSendInput(): Boolean = activeMode != null && !stopped && connection != null

    /** Apple's numbering: bit 0 left, bit 1 right, bit 2 centre. Coordinates are framebuffer pixels. */
    fun sendPointer(x: Int, y: Int, buttonMask: Int) {
        if (!canSendInput()) return
        val cx = x.coerceIn(0, 65535); val cy = y.coerceIn(0, 65535)
        pointerX = cx; pointerY = cy
        val elapsed = elapsedMicros()
        val cipher = inputCipher
        val message = if (cipher != null) {
            EncryptedInput.message(EncryptedInput.PLAIN_FLAGS, cipher.sealBlock(EncryptedInput.pointerBlock(buttonMask, cx, cy, elapsed)))
        } else {
            ClientMessage.pointerEvent(buttonMask, cx, cy)
        }
        deliverInput(listOf(message))
    }

    fun sendKeyDown(keysym: Int) = sendKey(keysym, true)
    fun sendKeyUp(keysym: Int) = sendKey(keysym, false)

    fun sendKey(keysym: Int, isDown: Boolean) {
        if (!canSendInput()) return
        val elapsed = elapsedMicros()
        val cipher = inputCipher
        val message = if (cipher != null) {
            EncryptedInput.message(EncryptedInput.PLAIN_FLAGS, cipher.sealBlock(EncryptedInput.keyBlock(keysym, isDown, elapsed)))
        } else {
            ClientMessage.keyEvent(keysym, isDown)
        }
        deliverInput(listOf(message))
    }

    fun sendKeyTap(keysym: Int) { sendKey(keysym, true); sendKey(keysym, false) }

    /** Types text as Unicode keysyms, one press and release each. */
    fun sendText(text: String) {
        if (!canSendInput() || text.isEmpty()) return
        val messages = ArrayList<ByteArray>()
        for (keysym in Keysyms.keysymsForText(text)) {
            val elapsed = elapsedMicros()
            val cipher = inputCipher
            val down: ByteArray
            val up: ByteArray
            val elapsed2 = elapsedMicros()
            if (cipher != null) {
                down = EncryptedInput.message(EncryptedInput.PLAIN_FLAGS, cipher.sealBlock(EncryptedInput.keyBlock(keysym, true, elapsed)))
                up = EncryptedInput.message(EncryptedInput.PLAIN_FLAGS, cipher.sealBlock(EncryptedInput.keyBlock(keysym, false, elapsed2)))
            } else {
                down = ClientMessage.keyEvent(keysym, true)
                up = ClientMessage.keyEvent(keysym, false)
            }
            messages.add(down); messages.add(up)
        }
        deliverInput(messages)
    }

    private fun activeTouchScreen(): DisplayLayout.Screen? {
        val currentLayout = layout ?: return null
        if (!currentLayout.onConsole) return null
        if (activeMode == SessionMode.HIGH_PERFORMANCE) {
            return currentLayout.screens.firstOrNull()
        }
        val selected = currentLayout.currentScreen
        if (selected != null) {
            return currentLayout.screens.firstOrNull { it.id == selected }
        }
        // Screen Sharing.app withholds touches when multiple displays are combined in one window.
        return currentLayout.screens.singleOrNull()
    }

    private fun refreshTouchCapability() {
        val screen = activeTouchScreen()
        val allowed = synchronized(stateLock) { state.controlAllowed }
        val available = serverAcceptsHidReport && !serverObserveOnly && allowed && screen != null
        val maxContacts = if (available) DigitizerReport.MAXIMUM_CONTACTS else 0
        val releaseMessages = synchronized(inputLock) {
            val held = heldTouches
            if (held != null && (!available || held.first != screen?.id)) {
                buildReleaseTouchesLocked()
            } else {
                emptyList()
            }
        }
        if (releaseMessages.isNotEmpty()) deliverInput(releaseMessages)
        var changed = false
        synchronized(stateLock) {
            if (state.nativeTouchSupported != available || state.nativeTouchMaxContacts != maxContacts) {
                state = state.copy(nativeTouchSupported = available, nativeTouchMaxContacts = maxContacts)
                changed = true
            }
        }
        if (available && !loggedNativeTouch) {
            loggedNativeTouch = true
            log("native macOS touch screen available (0x26, display=${screen!!.id}, up to $maxContacts contacts)")
        }
        if (changed) pushSnapshot()
    }

    private fun buildReleaseTouchesLocked(): List<ByteArray> {
        val held = heldTouches ?: return emptyList()
        heldTouches = null
        val cancelled = held.second.map { it.copy(isTouching = false, isInRange = false, isCancelled = true) }
        return listOf(ClientMessage.hidReport(held.first, DigitizerReport(cancelled).toBytes()))
    }

    /** Sends a macOS native touch screen digitizer report (0x26) for the active display. */
    fun sendTouches(contacts: List<TouchContact>) {
        if (!canSendInput() || contacts.isEmpty()) return
        val supported = synchronized(stateLock) { state.nativeTouchSupported }
        if (!supported) return
        val screen = activeTouchScreen()
        if (screen == null) {
            releaseTouches()
            return
        }
        val messages = ArrayList<ByteArray>(2)
        synchronized(inputLock) {
            val held = heldTouches
            if (held != null && held.first != screen.id) {
                messages.addAll(buildReleaseTouchesLocked())
            }
            val scaled = DigitizerReport.fromTouchContacts(contacts, screen.pixelWidth, screen.pixelHeight)
            if (scaled.isEmpty()) return
            val down = scaled.filter { it.isTouching }
            heldTouches = if (down.isEmpty()) null else (screen.id to down)
            messages.add(ClientMessage.hidReport(screen.id, DigitizerReport(scaled).toBytes()))
        }
        deliverInput(messages)
    }

    /** Cancels any fingers currently held down on the Mac's virtual touch screen. */
    fun releaseTouches() {
        if (stopped || connection == null) return
        val messages = synchronized(inputLock) { buildReleaseTouchesLocked() }
        if (messages.isNotEmpty()) deliverInput(messages)
    }

    fun sendScroll(deltaX: Int, deltaY: Int, phase: Int = 0, momentumPhase: Int = 0, flags: Int = ClientMessage.FLAG_CONTINUOUS) {
        if (!canSendInput()) return
        deliverInput(listOf(ClientMessage.scroll(deltaX, deltaY, pointerX, pointerY, phase, momentumPhase, flags)))
    }

    fun sendSmartMagnify() = deliverInput(listOf(ClientMessage.gestureSmartMagnify(pointerX, pointerY)))
    fun sendLookUp() = deliverInput(listOf(ClientMessage.gestureLookUp(pointerX, pointerY)))
    fun sendMagnify(magnification: Double, phase: Long) =
        deliverInput(listOf(ClientMessage.gestureMagnify(magnification, phase, 4, pointerX, pointerY)))
    fun sendRotate(degrees: Double, phase: Long) =
        deliverInput(listOf(ClientMessage.gestureRotate(degrees, phase, 4, pointerX, pointerY)))

    // MARK: Live preferences

    /** Updates the device geometry after a rotation, reconfiguring the virtual display when needed. */
    fun updateDeviceScreen(screen: DeviceScreen) {
        deviceScreen = screen
        val state = hp ?: return
        if (activeMode != SessionMode.HIGH_PERFORMANCE || currentOptions.displaySource != DisplaySource.DEVICE) return
        val requests = requestsForDevice()
        val desired = requests.map { modeFor(it, currentOptions.bandwidthProfile, state.allowsHdr) }
        val changed = desired != state.applied || state.applied.isEmpty()
        state.requests = requests
        state.desired = desired
        updateRequested(desired)
        if (!changed && !state.changeOutstanding && !state.offerOutstanding) return
        if (state.hasStreamed && !state.changeOutstanding && !state.offerOutstanding) {
            try { sendDisplayChange() } catch (_: Exception) {}
        }
    }

    /** Changes HiDPI scaling for the live session, growing or shrinking its virtual display. */
    fun updateHidpi(mode: HidpiMode) {
        currentOptions = currentOptions.copy(hidpi = mode)
        updateState { it.copy(hidpi = mode) }
        updateDeviceScreen(deviceScreen)
    }

}
