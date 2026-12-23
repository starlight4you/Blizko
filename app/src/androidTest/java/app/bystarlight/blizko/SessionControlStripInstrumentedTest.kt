// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.bystarlight.blizko.data.Computer
import app.bystarlight.blizko.data.ComputerStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks the iOS-style floating bottom control strip: collapsing and expanding its capsule,
 * moving the handle to the trailing edge when collapsed, keeping the strip above the keyboard
 * dock, and showing the exit-full-screen glyph only in full screen.
 */
@RunWith(AndroidJUnit4::class)
class SessionControlStripInstrumentedTest {
    @Test fun controlStripCollapsesExpandsAndAdaptsToFullScreenAndKeyboardDock() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ComputerStore(context)
        val prefs = context.getSharedPreferences("session_ui", Context.MODE_PRIVATE)
        val savedCollapsed = prefs.getBoolean("controls_collapsed", false)
        val savedFullScreen = prefs.getBoolean("fullscreen", false)
        val savedTouchMode = prefs.getString("touch_mode", "direct")
        prefs.edit()
            .putBoolean("controls_collapsed", false)
            .putBoolean("fullscreen", false)
            .putString("touch_mode", "direct")
            .apply()

        val temp = Computer(name = "Test Mac", host = "127.0.0.1", port = 1, username = "test")
        store.save(temp)
        val intent = Intent(context, SessionActivity::class.java)
            .putExtra(SessionActivity.EXTRA_COMPUTER_ID, temp.id)

        try {
            ActivityScenario.launch<SessionActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    val capsule = activity.findViewById<View>(R.id.controlCapsule)
                    val row = activity.findViewById<View>(R.id.controlStripRow)
                    val fold = activity.findViewById<View>(R.id.foldButton)
                    val keyboard = activity.findViewById<View>(R.id.keyboardButton)
                    val dock = activity.findViewById<View>(R.id.keyboardDock)
                    val topBar = activity.findViewById<View>(R.id.topBar)
                    val fullscreen = activity.findViewById<View>(R.id.fullscreenButton)
                    val exitFullscreen = activity.findViewById<View>(R.id.exitFullscreenButton)

                    // Expanded by default: capsule visible and centered, exit-full-screen hidden.
                    assertEquals(View.VISIBLE, capsule.visibility)
                    assertEquals(View.VISIBLE, fold.visibility)
                    assertEquals(Gravity.CENTER_HORIZONTAL, (row.layoutParams as FrameLayout.LayoutParams).gravity)
                    assertEquals(View.GONE, exitFullscreen.visibility)

                    // Collapsing hides the capsule and moves the circular handle to the trailing edge.
                    fold.performClick()
                    assertEquals(View.GONE, capsule.visibility)
                    assertEquals(View.VISIBLE, fold.visibility)
                    assertEquals(Gravity.END, (row.layoutParams as FrameLayout.LayoutParams).gravity)

                    // Expanding restores the capsule centered at the bottom.
                    fold.performClick()
                    assertEquals(View.VISIBLE, capsule.visibility)
                    assertEquals(Gravity.CENTER_HORIZONTAL, (row.layoutParams as FrameLayout.LayoutParams).gravity)

                    // Opening the keyboard dock keeps the control strip visible above it.
                    keyboard.performClick()
                    assertEquals(View.VISIBLE, dock.visibility)
                    assertEquals(View.VISIBLE, capsule.visibility)
                    keyboard.performClick()
                    assertEquals(View.GONE, dock.visibility)

                    // Full screen hides the top bar and adds exit-full-screen to the control capsule.
                    fullscreen.performClick()
                    assertEquals(View.GONE, topBar.visibility)
                    assertEquals(View.VISIBLE, exitFullscreen.visibility)
                    exitFullscreen.performClick()
                    assertEquals(View.VISIBLE, topBar.visibility)
                    assertEquals(View.GONE, exitFullscreen.visibility)
                    assertTrue(true)
                }
            }
        } finally {
            store.delete(temp.id)
            prefs.edit()
                .putBoolean("controls_collapsed", savedCollapsed)
                .putBoolean("fullscreen", savedFullScreen)
                .putString("touch_mode", savedTouchMode)
                .apply()
        }
    }
}
