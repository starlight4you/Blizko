// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.bystarlight.blizko.ui.RemoteTouchView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises RemoteTouchView's gesture state machine directly with synthetic MotionEvents:
 * the same tap, double-tap, long-press, drag, two-finger tap and scroll rules as the original
 * TouchInterpreter/TrackpadInterpreter.
 */
@RunWith(AndroidJUnit4::class)
class RemoteTouchViewInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private class Recorder : RemoteTouchView.Listener {
        val clicks = ArrayList<Triple<Int, Int, Boolean>>()
        val pointerMoves = ArrayList<Pair<Int, Int>>()
        val buttons = ArrayList<Triple<Int, Int, Int>>()
        val scrolls = ArrayList<Triple<Int, Int, Int>>()
        val touchReports = ArrayList<List<app.bystarlight.blizko.protocol.TouchContact>>()

        override fun onPointerMove(x: Int, y: Int) { pointerMoves.add(x to y) }
        override fun onPointerButton(x: Int, y: Int, buttonMask: Int) { buttons.add(Triple(x, y, buttonMask)) }
        override fun onClick(x: Int, y: Int, right: Boolean) { clicks.add(Triple(x, y, right)) }
        override fun onScroll(deltaX: Int, deltaY: Int, phase: Int, momentumPhase: Int) {
            scrolls.add(Triple(deltaX, deltaY, phase))
        }
        override fun onPointerPosition(x: Float, y: Float) {}
        override fun onTrackpadDragStarted(x: Float, y: Float) {}
        override fun onTouchContacts(contacts: List<app.bystarlight.blizko.protocol.TouchContact>) {
            touchReports.add(contacts)
        }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun newView(mode: RemoteTouchView.TouchMode): Pair<RemoteTouchView, Recorder> {
        val context = instrumentation.targetContext
        lateinit var view: RemoteTouchView
        val recorder = Recorder()
        onMain {
            view = RemoteTouchView(context)
            view.layout(0, 0, 1000, 1000)
            view.setVideoSize(1000, 1000, 2f)
            view.mode = mode
            view.listener = recorder
        }
        return view to recorder
    }

    private fun properties(ids: IntArray) = Array(ids.size) { i ->
        MotionEvent.PointerProperties().apply { id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER }
    }

    private fun coordinates(xs: FloatArray, ys: FloatArray) = Array(xs.size) { i ->
        MotionEvent.PointerCoords().apply { x = xs[i]; y = ys[i]; pressure = 1f; size = 1f }
    }

    private fun event(
        downTime: Long, time: Long, action: Int, ids: IntArray, xs: FloatArray, ys: FloatArray,
    ): MotionEvent = MotionEvent.obtain(
        downTime, time, action, ids.size, properties(ids), coordinates(xs, ys),
        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
    )

    private fun touch(view: RemoteTouchView, event: MotionEvent) {
        onMain {
            view.onTouchEvent(event)
            event.recycle()
        }
    }

    @Test fun directTapAndDoubleTapClickAtTheSamePixel() {
        val (view, r) = newView(RemoteTouchView.TouchMode.DIRECT)
        touch(view, event(1000, 1000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(200f), floatArrayOf(200f)))
        touch(view, event(1000, 1050, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(200f), floatArrayOf(200f)))
        assertEquals(listOf(Triple(200, 200, false)), r.clicks)
        touch(view, event(1200, 1200, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(212f), floatArrayOf(205f)))
        touch(view, event(1200, 1250, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(212f), floatArrayOf(205f)))
        assertEquals(2, r.clicks.size)
        assertEquals(Triple(200, 200, false), r.clicks[1])
    }

    @Test fun directDragMovesPointerWithoutClicking() {
        val (view, r) = newView(RemoteTouchView.TouchMode.DIRECT)
        touch(view, event(1000, 1000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(300f), floatArrayOf(300f)))
        touch(view, event(1000, 1080, MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(420f), floatArrayOf(350f)))
        touch(view, event(1000, 1160, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(420f), floatArrayOf(350f)))
        assertTrue(r.clicks.isEmpty())
        assertTrue(r.buttons.isEmpty())
        assertEquals(420 to 350, r.pointerMoves.last())
    }

    @Test fun directLongPressRightClicksAndLongPressDragStartsAtDownPoint() {
        val (view, r) = newView(RemoteTouchView.TouchMode.DIRECT)
        touch(view, event(1000, 1000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(500f), floatArrayOf(500f)))
        Thread.sleep(500)
        instrumentation.waitForIdleSync()
        touch(view, event(1000, 1600, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(500f), floatArrayOf(500f)))
        assertEquals(listOf(Triple(500, 500, true)), r.clicks)

        r.clicks.clear(); r.buttons.clear()
        touch(view, event(2000, 2000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(400f), floatArrayOf(400f)))
        Thread.sleep(500)
        instrumentation.waitForIdleSync()
        touch(view, event(2000, 2600, MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(500f), floatArrayOf(450f)))
        touch(view, event(2000, 2700, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(500f), floatArrayOf(450f)))
        assertEquals(Triple(400, 400, 1), r.buttons.first())
        assertEquals(Triple(500, 450, 1), r.buttons[1])
        assertEquals(Triple(500, 450, 0), r.buttons.last())
        assertTrue(r.clicks.isEmpty())
    }

    @Test fun trackpadTapMoveLongPressAndDoubleTapDrag() {
        val (view, r) = newView(RemoteTouchView.TouchMode.TRACKPAD)
        // Starts at the centre (500, 500); a tap anywhere clicks at the pointer.
        touch(view, event(1000, 1000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        touch(view, event(1000, 1050, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        assertEquals(listOf(Triple(500, 500, false)), r.clicks)

        // Moving the finger moves the pointer relatively and never clicks on lift.
        touch(view, event(2000, 2000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        touch(view, event(2000, 2050, MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(200f), floatArrayOf(100f)))
        touch(view, event(2000, 2100, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(200f), floatArrayOf(100f)))
        assertEquals(1, r.clicks.size)
        assertTrue(r.pointerMoves.isNotEmpty())
        val moved = r.pointerMoves.last()
        assertTrue(moved.first in 651..659 && moved.second == 500)

        // Long-press then lift is a secondary click at the pointer, not a primary drag.
        r.clicks.clear(); r.buttons.clear()
        touch(view, event(3000, 3000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        Thread.sleep(500)
        instrumentation.waitForIdleSync()
        touch(view, event(3000, 3600, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        assertTrue(r.buttons.isEmpty())
        assertEquals(listOf(Triple(moved.first, 500, true)), r.clicks)

        // Double-tap then drag holds the primary button and moves the pointer.
        r.clicks.clear(); r.buttons.clear()
        touch(view, event(4000, 4000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        touch(view, event(4000, 4050, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        touch(view, event(4150, 4150, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(100f), floatArrayOf(100f)))
        touch(view, event(4150, 4200, MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(200f), floatArrayOf(100f)))
        touch(view, event(4150, 4250, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(200f), floatArrayOf(100f)))
        assertEquals(Triple(moved.first, 500, 1), r.buttons.first { it.third == 1 })
        assertTrue(r.buttons.count { it.third == 1 } >= 2)
        assertEquals(0, r.buttons.last().third)
        assertTrue(r.buttons.last().first > moved.first)
    }

    @Test fun twoFingerTapRightClicksAndTwoFingerMoveScrolls() {
        val (direct, rd) = newView(RemoteTouchView.TouchMode.DIRECT)
        touch(direct, event(1000, 1000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(300f), floatArrayOf(300f)))
        touch(direct, event(1000, 1040, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            intArrayOf(0, 1), floatArrayOf(300f, 400f), floatArrayOf(300f, 300f)))
        touch(direct, event(1000, 1080, MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            intArrayOf(0, 1), floatArrayOf(300f, 400f), floatArrayOf(300f, 300f)))
        touch(direct, event(1000, 1120, MotionEvent.ACTION_UP, intArrayOf(1), floatArrayOf(400f), floatArrayOf(300f)))
        assertEquals(listOf(Triple(350, 300, true)), rd.clicks)

        val (trackpad, rt) = newView(RemoteTouchView.TouchMode.TRACKPAD)
        touch(trackpad, event(2000, 2000, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(300f), floatArrayOf(300f)))
        touch(trackpad, event(2000, 2040, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            intArrayOf(0, 1), floatArrayOf(300f, 400f), floatArrayOf(300f, 300f)))
        touch(trackpad, event(2000, 2100, MotionEvent.ACTION_MOVE, intArrayOf(0, 1),
            floatArrayOf(350f, 450f), floatArrayOf(300f, 300f)))
        touch(trackpad, event(2000, 2160, MotionEvent.ACTION_MOVE, intArrayOf(0, 1),
            floatArrayOf(362f, 462f), floatArrayOf(300f, 300f)))
        touch(trackpad, event(2000, 2200, MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            intArrayOf(0, 1), floatArrayOf(362f, 462f), floatArrayOf(300f, 300f)))
        touch(trackpad, event(2000, 2240, MotionEvent.ACTION_UP, intArrayOf(1), floatArrayOf(462f), floatArrayOf(300f)))
        assertEquals(25, rt.scrolls.first().first)
        assertEquals(RemoteTouchView.PHASE_BEGAN, rt.scrolls.first().third)
        assertTrue(rt.scrolls.any { it.third == RemoteTouchView.PHASE_CHANGED })
        assertEquals(RemoteTouchView.PHASE_ENDED, rt.scrolls.last().third)
        assertFalse(rt.scrolls.any { it.second != 0 })
    }

    @Test fun directNativeTouchForwardsMultiTouchContactsWithoutPointerEvents() {
        val (view, r) = newView(RemoteTouchView.TouchMode.DIRECT)
        onMain { view.setNativeTouch(true, 5) }
        touch(view, event(1000, 1000, MotionEvent.ACTION_DOWN, intArrayOf(10), floatArrayOf(100f), floatArrayOf(200f)))
        touch(
            view,
            event(
                1000, 1020,
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                intArrayOf(10, 11), floatArrayOf(100f, 300f), floatArrayOf(200f, 400f),
            ),
        )
        touch(view, event(1000, 1040, MotionEvent.ACTION_MOVE, intArrayOf(10, 11), floatArrayOf(120f, 320f), floatArrayOf(210f, 410f)))
        touch(
            view,
            event(
                1000, 1060,
                MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                intArrayOf(10, 11), floatArrayOf(120f, 320f), floatArrayOf(210f, 410f),
            ),
        )
        touch(view, event(1000, 1080, MotionEvent.ACTION_UP, intArrayOf(11), floatArrayOf(330f), floatArrayOf(420f)))

        assertTrue(r.clicks.isEmpty())
        assertTrue(r.pointerMoves.isEmpty())
        assertTrue(r.buttons.isEmpty())
        assertTrue(r.scrolls.isEmpty())
        assertEquals(5, r.touchReports.size)
        // Finger 10 got slot 0, finger 11 got slot 1; lifting finger 10 sends LIFTED for slot 0 while slot 1 stays TOUCHING.
        assertEquals(1, r.touchReports[0].size)
        assertEquals(2, r.touchReports[1].size)
        assertEquals(app.bystarlight.blizko.protocol.TouchContact.Phase.LIFTED, r.touchReports[3][0].phase)
        assertEquals(app.bystarlight.blizko.protocol.TouchContact.Phase.TOUCHING, r.touchReports[3][1].phase)
        assertEquals(1, r.touchReports[4].size)
        assertEquals(1, r.touchReports[4][0].id)
        assertEquals(app.bystarlight.blizko.protocol.TouchContact.Phase.LIFTED, r.touchReports[4][0].phase)
    }
}
