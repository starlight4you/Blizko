// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.ui

import android.content.Context
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import app.bystarlight.blizko.protocol.DigitizerReport
import app.bystarlight.blizko.protocol.TouchContact
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

/**
 * Receives touches over the remote picture and turns them into pointer, click, drag and scroll
 * events, following the gesture rules of the original Marionette TouchInterpreter and
 * TrackpadInterpreter:
 *
 *  - Touch (direct): the finger is the pointer. Tap or double-tap clicks at the finger; a drag
 *    moves the pointer without clicking; long-press then lift is a secondary click; long-press then
 *    move drags from where the finger went down; two-finger tap is a secondary click; two-finger
 *    move scrolls.
 *  - Trackpad: one finger moves the pointer relatively; tap clicks at the pointer; double-tap then
 *    move drags; long-press then lift is a secondary click; long-press then move drags;
 *    two-finger tap is a secondary click; two-finger move scrolls.
 */
class RemoteTouchView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    interface Listener {
        fun onPointerMove(x: Int, y: Int)
        fun onPointerButton(x: Int, y: Int, buttonMask: Int)
        fun onClick(x: Int, y: Int, right: Boolean)
        fun onScroll(deltaX: Int, deltaY: Int, phase: Int, momentumPhase: Int)
        fun onPointerPosition(x: Float, y: Float)
        fun onTrackpadDragStarted(x: Float, y: Float)
        /** Called in DIRECT mode when macOS native touch screen (0x26) is enabled. */
        fun onTouchContacts(contacts: List<TouchContact>) {}
        /** Called whenever a finger touches the remote screen (used to wake a faded control handle). */
        fun onScreenTouched() {}
    }

    enum class TouchMode { DIRECT, TRACKPAD }

    var listener: Listener? = null
    private var nativeTouchEnabled = false
    private val directTouchTracker = DirectTouchTracker(DigitizerReport.MAXIMUM_CONTACTS)

    var mode: TouchMode = TouchMode.DIRECT
        set(value) {
            if (field != value) {
                cancelGesture()
                field = value
                lastTap = null
            }
        }

    /** Enables or disables macOS native multi-touch screen pass-through in [TouchMode.DIRECT]. */
    fun setNativeTouch(enabled: Boolean, maxContacts: Int = DigitizerReport.MAXIMUM_CONTACTS) {
        val clampedMax = maxContacts.coerceIn(0, DigitizerReport.MAXIMUM_CONTACTS)
        val effective = enabled && clampedMax > 0
        if (nativeTouchEnabled == effective && directTouchTracker.maximumContacts == clampedMax) return
        if (!directTouchTracker.isIdle || state != State.IDLE) {
            cancelGesture()
        }
        nativeTouchEnabled = effective
        directTouchTracker.maximumContacts = if (clampedMax > 0) clampedMax else DigitizerReport.MAXIMUM_CONTACTS
    }

    private var videoW = 0
    private var videoH = 0
    private var pointScale = 1f // remote pixels per remote display point; scroll deltas are in points

    private val density = resources.displayMetrics.density
    // The same tuning as the original iOS GestureConfiguration, in dp (view points).
    private val tapSlop = 10f * density
    private val pointerMoveSlop = 4f * density
    private val doubleTapSlop = 24f * density
    private val scrollThreshold = 8f * density
    private val longPressDurationMs = 450L
    private val doubleTapIntervalMs = 300L
    private val maximumTapDurationMs = 300L

    private enum class State {
        IDLE,
        PENDING,
        MOVING,
        LONG_PRESSED,
        DRAGGING,
        TWO_DECIDING,
        TWO_SCROLLING,
        TWO_TAP_WAITING,
        IGNORING,
    }

    private data class Tap(val time: Long, val viewX: Float, val viewY: Float, val remoteX: Float, val remoteY: Float)

    // Trackpad pointer in remote pixels.
    private var tpX = Float.NaN
    private var tpY = Float.NaN

    private var state = State.IDLE
    private var activeId = MotionEvent.INVALID_POINTER_ID
    private var secondId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var downTime = 0L
    private var maxTravel = 0f
    private var followsTap = false
    private var lastTap: Tap? = null

    // Two-finger gesture state.
    private var twoStartTime = 0L
    private var twoStartCentroidX = 0f; private var twoStartCentroidY = 0f
    private var twoLastCentroidX = 0f; private var twoLastCentroidY = 0f
    private var twoStartAX = 0f; private var twoStartAY = 0f
    private var twoStartBX = 0f; private var twoStartBY = 0f
    private var twoMaxFingerTravel = 0f
    private var twoRemainingId = MotionEvent.INVALID_POINTER_ID
    private var twoTapRemainingStartX = 0f; private var twoTapRemainingStartY = 0f
    private var twoTapCentroidX = 0f; private var twoTapCentroidY = 0f
    private var scrollRemainderX = 0f; private var scrollRemainderY = 0f
    private var scrollBegan = false

    // Last position sent while dragging, in remote pixels.
    private var dragRemoteX = 0f; private var dragRemoteY = 0f

    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        if (state == State.PENDING && activeId != MotionEvent.INVALID_POINTER_ID) {
            state = State.LONG_PRESSED
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    fun setVideoSize(width: Int, height: Int, pointScale: Float = 1f) {
        if (width <= 0 || height <= 0) return
        if (videoW != width || videoH != height) {
            if (!directTouchTracker.isIdle) {
                directTouchTracker.cancel()?.let { listener?.onTouchContacts(it) }
            }
            val oldW = videoW; val oldH = videoH
            videoW = width; videoH = height
            this.pointScale = pointScale.coerceAtLeast(1f)
            if (tpX.isNaN() || oldW == 0) { tpX = width / 2f; tpY = height / 2f }
            else { tpX = tpX * width / oldW; tpY = tpY * height / oldH }
        } else {
            this.pointScale = pointScale.coerceAtLeast(1f)
        }
    }

    fun setPointScale(scale: Float) { pointScale = scale.coerceAtLeast(1f) }

    fun resetPointerPosition() {
        if (videoW > 0) { tpX = videoW / 2f; tpY = videoH / 2f }
    }

    fun trackpadX(): Float = if (tpX.isNaN()) videoW / 2f else tpX
    fun trackpadY(): Float = if (tpY.isNaN()) videoH / 2f else tpY

    private fun geometry(): VideoGeometry = VideoGeometry.fit(width, height, videoW, videoH)

    private fun cancelLongPressTimer() {
        handler.removeCallbacks(longPressRunnable)
    }

    private fun clearGesture() {
        cancelLongPressTimer()
        state = State.IDLE
        activeId = MotionEvent.INVALID_POINTER_ID
        secondId = MotionEvent.INVALID_POINTER_ID
        twoRemainingId = MotionEvent.INVALID_POINTER_ID
        maxTravel = 0f
        twoMaxFingerTravel = 0f
        scrollBegan = false
        followsTap = false
    }

    private fun cancelGesture() {
        cancelLongPressTimer()
        if (!directTouchTracker.isIdle) {
            directTouchTracker.cancel()?.let { listener?.onTouchContacts(it) }
        }
        if (state == State.DRAGGING) {
            listener?.onPointerButton(dragRemoteX.toInt(), dragRemoteY.toInt(), 0)
        }
        if (state == State.TWO_SCROLLING && scrollBegan) {
            listener?.onScroll(0, 0, PHASE_CANCELLED, MOMENTUM_NONE)
        }
        clearGesture()
    }

    private fun centroid(event: MotionEvent, a: Int, b: Int): PointF? {
        val ia = event.findPointerIndex(a)
        val ib = event.findPointerIndex(b)
        if (ia < 0 || ib < 0) return null
        return PointF((event.getX(ia) + event.getX(ib)) / 2f, (event.getY(ia) + event.getY(ib)) / 2f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            listener?.onScreenTouched()
        }
        if (videoW <= 0 || videoH <= 0) return false
        if (mode == TouchMode.DIRECT && nativeTouchEnabled) {
            handleNativeTouch(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event)
            MotionEvent.ACTION_POINTER_DOWN -> handleSecondaryDown(event)
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event)
            MotionEvent.ACTION_UP -> handleUp(event)
            MotionEvent.ACTION_CANCEL -> cancelGesture()
        }
        return true
    }

    private fun handleNativeTouch(event: MotionEvent) {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            directTouchTracker.cancel()?.let { listener?.onTouchContacts(it) }
            return
        }
        val geo = geometry()
        val actionIndex = event.actionIndex
        val count = event.pointerCount
        val samples = ArrayList<DirectTouchTracker.Sample>(count)
        for (i in 0 until count) {
            val pointerId = event.getPointerId(i)
            val (rx, ry) = geo.viewToRemote(event.getX(i), event.getY(i))
            val phase = when {
                (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) && i == actionIndex ->
                    DirectTouchTracker.SamplePhase.BEGAN
                (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) && i == actionIndex ->
                    DirectTouchTracker.SamplePhase.ENDED
                else ->
                    DirectTouchTracker.SamplePhase.MOVED
            }
            samples.add(DirectTouchTracker.Sample(pointerId, phase, rx, ry))
        }
        directTouchTracker.handle(samples, videoW, videoH)?.let { listener?.onTouchContacts(it) }
    }

    // MARK: Single-finger gesture begins

    private fun handleDown(event: MotionEvent) {
        cancelLongPressTimer()
        val x = event.x; val y = event.y
        state = State.PENDING
        activeId = event.getPointerId(0)
        secondId = MotionEvent.INVALID_POINTER_ID
        downX = x; downY = y; lastX = x; lastY = y
        downTime = event.eventTime
        maxTravel = 0f
        val previous = lastTap
        followsTap = previous != null &&
            event.eventTime - previous.time in 0..doubleTapIntervalMs &&
            when (mode) {
                TouchMode.TRACKPAD -> true
                TouchMode.DIRECT -> hypot((x - previous.viewX).toDouble(), (y - previous.viewY).toDouble()) <= doubleTapSlop
            }
        handler.postDelayed(longPressRunnable, longPressDurationMs)
    }

    // MARK: Two fingers

    private fun handleSecondaryDown(event: MotionEvent) {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        // Extra fingers never disturb a latched drag or long-press.
        if (state != State.PENDING && state != State.MOVING) return
        val ia = event.findPointerIndex(activeId)
        if (ia < 0) return
        cancelLongPressTimer()
        lastTap = null
        secondId = id
        state = State.TWO_DECIDING
        twoStartTime = event.eventTime
        twoStartAX = event.getX(ia); twoStartAY = event.getY(ia)
        twoStartBX = event.getX(index); twoStartBY = event.getY(index)
        twoStartCentroidX = (twoStartAX + twoStartBX) / 2f
        twoStartCentroidY = (twoStartAY + twoStartBY) / 2f
        twoLastCentroidX = twoStartCentroidX
        twoLastCentroidY = twoStartCentroidY
        twoMaxFingerTravel = 0f
    }

    private fun beginTwoFingerScroll() {
        state = State.TWO_SCROLLING
        scrollRemainderX = 0f; scrollRemainderY = 0f
        scrollBegan = false
        if (mode == TouchMode.DIRECT) {
            // Scrolling goes to whatever is under the fingers: put the pointer at the gesture's start.
            val (rx, ry) = geometry().viewToRemote(twoStartCentroidX, twoStartCentroidY)
            listener?.onPointerPosition(rx, ry)
            listener?.onPointerMove(rx.toInt(), ry.toInt())
        }
    }

    private fun sendScrollDelta(dxView: Float, dyView: Float) {
        val geo = geometry()
        val dxPx = dxView * geo.videoPixelsPerViewPixel
        val dyPx = dyView * geo.videoPixelsPerViewPixel
        val x = dxPx / pointScale + scrollRemainderX
        val y = dyPx / pointScale + scrollRemainderY
        val wholeX = if (x >= 0) floor(x.toDouble()).toInt() else ceil(x.toDouble()).toInt()
        val wholeY = if (y >= 0) floor(y.toDouble()).toInt() else ceil(y.toDouble()).toInt()
        scrollRemainderX = x - wholeX
        scrollRemainderY = y - wholeY
        if (wholeX != 0 || wholeY != 0) {
            val phase = if (!scrollBegan) { scrollBegan = true; PHASE_BEGAN } else PHASE_CHANGED
            listener?.onScroll(wholeX, wholeY, phase, MOMENTUM_NONE)
        }
    }

    // MARK: Moves

    private fun handleMove(event: MotionEvent) {
        when (state) {
            State.PENDING, State.MOVING, State.LONG_PRESSED, State.DRAGGING -> handleSingleMove(event)
            State.TWO_DECIDING -> handleTwoDecidingMove(event)
            State.TWO_SCROLLING -> handleTwoScrollMove(event)
            State.TWO_TAP_WAITING -> handleTwoTapRemainingMove(event)
            State.IDLE, State.IGNORING -> {}
        }
    }

    private fun handleSingleMove(event: MotionEvent) {
        val index = event.findPointerIndex(activeId)
        if (index < 0) return
        val x = event.getX(index); val y = event.getY(index)
        val deltaX = x - lastX; val deltaY = y - lastY
        val travel = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
        val priorTravel = maxTravel
        maxTravel = max(maxTravel, travel)
        // The timer normally fires first; if a busy frame let the event arrive late, the event's
        // own timestamp still decides when the press became a long press.
        if (state == State.PENDING && event.eventTime - downTime >= longPressDurationMs && priorTravel <= tapSlop) {
            cancelLongPressTimer()
            state = State.LONG_PRESSED
        }
        when (state) {
            State.PENDING -> when (mode) {
                TouchMode.DIRECT -> if (maxTravel > tapSlop) {
                    lastTap = null
                    state = State.MOVING
                    val (rx, ry) = geometry().viewToRemote(x, y)
                    listener?.onPointerPosition(rx, ry)
                    listener?.onPointerMove(rx.toInt(), ry.toInt())
                }
                TouchMode.TRACKPAD -> if (maxTravel > pointerMoveSlop) {
                    lastTap = null
                    if (followsTap) {
                        state = State.DRAGGING
                        dragRemoteX = trackpadX(); dragRemoteY = trackpadY()
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        listener?.onTrackpadDragStarted(dragRemoteX, dragRemoteY)
                        listener?.onPointerButton(dragRemoteX.toInt(), dragRemoteY.toInt(), BUTTON_LEFT)
                        moveTrackpadPointer(deltaX, deltaY, dragging = true)
                    } else {
                        state = State.MOVING
                        moveTrackpadPointer(deltaX, deltaY, dragging = false)
                    }
                }
            }
            State.MOVING -> when (mode) {
                TouchMode.DIRECT -> {
                    val (rx, ry) = geometry().viewToRemote(x, y)
                    listener?.onPointerPosition(rx, ry)
                    listener?.onPointerMove(rx.toInt(), ry.toInt())
                }
                TouchMode.TRACKPAD -> moveTrackpadPointer(deltaX, deltaY, dragging = false)
            }
            State.LONG_PRESSED -> {
                val slop = if (mode == TouchMode.DIRECT) tapSlop else pointerMoveSlop
                if (maxTravel > slop) {
                    lastTap = null
                    state = State.DRAGGING
                    when (mode) {
                        TouchMode.DIRECT -> {
                            val (sr, st) = geometry().viewToRemote(downX, downY)
                            val (rx, ry) = geometry().viewToRemote(x, y)
                            dragRemoteX = rx; dragRemoteY = ry
                            listener?.onPointerPosition(sr, st)
                            listener?.onPointerButton(sr.toInt(), st.toInt(), BUTTON_LEFT)
                            listener?.onPointerButton(rx.toInt(), ry.toInt(), BUTTON_LEFT)
                        }
                        TouchMode.TRACKPAD -> {
                            dragRemoteX = trackpadX(); dragRemoteY = trackpadY()
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            listener?.onTrackpadDragStarted(dragRemoteX, dragRemoteY)
                            listener?.onPointerButton(dragRemoteX.toInt(), dragRemoteY.toInt(), BUTTON_LEFT)
                            moveTrackpadPointer(deltaX, deltaY, dragging = true)
                        }
                    }
                }
            }
            State.DRAGGING -> when (mode) {
                TouchMode.DIRECT -> {
                    val (rx, ry) = geometry().viewToRemote(x, y)
                    dragRemoteX = rx; dragRemoteY = ry
                    listener?.onPointerButton(rx.toInt(), ry.toInt(), BUTTON_LEFT)
                }
                TouchMode.TRACKPAD -> moveTrackpadPointer(deltaX, deltaY, dragging = true)
            }
            else -> {}
        }
        lastX = x; lastY = y
    }

    private fun moveTrackpadPointer(dxView: Float, dyView: Float, dragging: Boolean) {
        if (dxView == 0f && dyView == 0f) return
        val geo = geometry()
        val factor = 1.55f * geo.videoPixelsPerViewPixel
        tpX = (trackpadX() + dxView * factor).coerceIn(0f, (videoW - 1).coerceAtLeast(0).toFloat())
        tpY = (trackpadY() + dyView * factor).coerceIn(0f, (videoH - 1).coerceAtLeast(0).toFloat())
        dragRemoteX = tpX; dragRemoteY = tpY
        listener?.onPointerPosition(tpX, tpY)
        if (dragging) listener?.onPointerButton(tpX.toInt(), tpY.toInt(), BUTTON_LEFT)
        else listener?.onPointerMove(tpX.toInt(), tpY.toInt())
    }

    private fun handleTwoDecidingMove(event: MotionEvent) {
        val ia = event.findPointerIndex(activeId)
        val ib = event.findPointerIndex(secondId)
        if (ia < 0 || ib < 0) return
        val ax = event.getX(ia); val ay = event.getY(ia)
        val bx = event.getX(ib); val by = event.getY(ib)
        twoMaxFingerTravel = max(
            twoMaxFingerTravel,
            max(
                hypot((ax - twoStartAX).toDouble(), (ay - twoStartAY).toDouble()).toFloat(),
                hypot((bx - twoStartBX).toDouble(), (by - twoStartBY).toDouble()).toFloat(),
            ),
        )
        val cx = (ax + bx) / 2f; val cy = (ay + by) / 2f
        val travel = hypot((cx - twoStartCentroidX).toDouble(), (cy - twoStartCentroidY).toDouble()).toFloat()
        if (travel > scrollThreshold) {
            beginTwoFingerScroll()
            sendScrollDelta(cx - twoLastCentroidX, cy - twoLastCentroidY)
        }
        twoLastCentroidX = cx; twoLastCentroidY = cy
    }

    private fun handleTwoScrollMove(event: MotionEvent) {
        val c = centroid(event, activeId, secondId) ?: return
        sendScrollDelta(c.x - twoLastCentroidX, c.y - twoLastCentroidY)
        twoLastCentroidX = c.x; twoLastCentroidY = c.y
    }

    private fun handleTwoTapRemainingMove(event: MotionEvent) {
        val index = event.findPointerIndex(twoRemainingId)
        if (index < 0) return
        val x = event.getX(index); val y = event.getY(index)
        val travel = hypot((x - twoTapRemainingStartX).toDouble(), (y - twoTapRemainingStartY).toDouble()).toFloat()
        if (travel > tapSlop) {
            state = State.IGNORING
        }
    }

    // MARK: Lifts

    private fun handlePointerUp(event: MotionEvent) {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        when (state) {
            State.PENDING, State.MOVING, State.LONG_PRESSED, State.DRAGGING -> {
                if (id == activeId) {
                    finishSingle(event.getX(index), event.getY(index), event.eventTime)
                    state = if (event.pointerCount > 1) State.IGNORING else State.IDLE
                    cancelLongPressTimer()
                }
            }
            State.TWO_DECIDING -> {
                if (id != activeId && id != secondId) return
                val remainingIndex = if (index == 0) 1 else 0
                val remainingId = if (remainingIndex < event.pointerCount) event.getPointerId(remainingIndex) else MotionEvent.INVALID_POINTER_ID
                val tap = twoMaxFingerTravel <= tapSlop &&
                    event.pointerCount == 2 &&
                    event.eventTime - twoStartTime <= maximumTapDurationMs
                if (tap) {
                    val rx = if (remainingIndex < event.pointerCount) event.getX(remainingIndex) else 0f
                    val ry = if (remainingIndex < event.pointerCount) event.getY(remainingIndex) else 0f
                    state = State.TWO_TAP_WAITING
                    twoRemainingId = remainingId
                    twoTapRemainingStartX = rx; twoTapRemainingStartY = ry
                    twoTapCentroidX = twoStartCentroidX; twoTapCentroidY = twoStartCentroidY
                } else {
                    if (remainingId == MotionEvent.INVALID_POINTER_ID) state = State.IDLE else state = State.IGNORING
                }
                activeId = MotionEvent.INVALID_POINTER_ID
                secondId = MotionEvent.INVALID_POINTER_ID
            }
            State.TWO_SCROLLING -> {
                if (scrollBegan) {
                    listener?.onScroll(0, 0, PHASE_ENDED, MOMENTUM_NONE)
                    scrollBegan = false
                }
                activeId = MotionEvent.INVALID_POINTER_ID
                secondId = MotionEvent.INVALID_POINTER_ID
                state = if (event.pointerCount > 1) State.IGNORING else State.IDLE
            }
            else -> {}
        }
    }

    private fun handleUp(event: MotionEvent) {
        cancelLongPressTimer()
        val id = event.getPointerId(0)
        when (state) {
            State.PENDING, State.MOVING, State.LONG_PRESSED, State.DRAGGING -> {
                if (id == activeId) finishSingle(event.x, event.y, event.eventTime)
            }
            State.TWO_TAP_WAITING -> {
                if (id == twoRemainingId && event.eventTime - twoStartTime <= maximumTapDurationMs) {
                    when (mode) {
                        TouchMode.DIRECT -> {
                            val (rx, ry) = geometry().viewToRemote(twoTapCentroidX, twoTapCentroidY)
                            listener?.onPointerPosition(rx, ry)
                            listener?.onClick(rx.toInt(), ry.toInt(), right = true)
                        }
                        TouchMode.TRACKPAD -> listener?.onClick(trackpadX().toInt(), trackpadY().toInt(), right = true)
                    }
                }
            }
            State.TWO_SCROLLING -> {
                if (scrollBegan) {
                    listener?.onScroll(0, 0, PHASE_ENDED, MOMENTUM_NONE)
                    scrollBegan = false
                }
            }
            else -> {}
        }
        clearGesture()
    }

    private fun finishSingle(x: Float, y: Float, time: Long) {
        val effectiveState = if (state == State.PENDING && time - downTime >= longPressDurationMs && maxTravel <= tapSlop) {
            State.LONG_PRESSED
        } else {
            state
        }
        when (effectiveState) {
            State.PENDING -> {
                when (mode) {
                    TouchMode.DIRECT -> {
                        val (rx, ry) = geometry().viewToRemote(x, y)
                        val previous = lastTap
                        if (followsTap && previous != null) {
                            listener?.onPointerPosition(previous.remoteX, previous.remoteY)
                            listener?.onClick(previous.remoteX.toInt(), previous.remoteY.toInt(), right = false)
                            // Keep the first tap's position, as the original does for a chain of taps.
                            lastTap = previous.copy(time = time)
                        } else {
                            listener?.onPointerPosition(rx, ry)
                            listener?.onClick(rx.toInt(), ry.toInt(), right = false)
                            lastTap = Tap(time, x, y, rx, ry)
                        }
                    }
                    TouchMode.TRACKPAD -> {
                        listener?.onClick(trackpadX().toInt(), trackpadY().toInt(), right = false)
                        lastTap = Tap(time, x, y, trackpadX(), trackpadY())
                    }
                }
            }
            State.LONG_PRESSED -> {
                lastTap = null
                when (mode) {
                    TouchMode.DIRECT -> {
                        val (rx, ry) = geometry().viewToRemote(downX, downY)
                        listener?.onPointerPosition(rx, ry)
                        listener?.onClick(rx.toInt(), ry.toInt(), right = true)
                    }
                    TouchMode.TRACKPAD -> listener?.onClick(trackpadX().toInt(), trackpadY().toInt(), right = true)
                }
            }
            State.DRAGGING -> {
                lastTap = null
                if (mode == TouchMode.DIRECT) {
                    val (rx, ry) = geometry().viewToRemote(x, y)
                    dragRemoteX = rx; dragRemoteY = ry
                }
                listener?.onPointerButton(dragRemoteX.toInt(), dragRemoteY.toInt(), 0)
            }
            else -> {}
        }
        activeId = MotionEvent.INVALID_POINTER_ID
        secondId = MotionEvent.INVALID_POINTER_ID
        state = State.IDLE
    }

    override fun onDetachedFromWindow() {
        cancelGesture()
        super.onDetachedFromWindow()
    }

    companion object {
        const val BUTTON_LEFT = 1
        const val BUTTON_RIGHT = 2
        const val PHASE_BEGAN = 1
        const val PHASE_CHANGED = 2
        const val PHASE_ENDED = 4
        const val PHASE_CANCELLED = 8
        const val MOMENTUM_NONE = 0
    }
}
