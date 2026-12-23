// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies toggling between the iOS-style thumbnail grid and list style on MainActivity. */
@RunWith(AndroidJUnit4::class)
class LibraryViewModeInstrumentedTest {
    @Test fun topRightButtonTogglesBetweenGridAndListAndPersistsPreference() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("library_ui", Context.MODE_PRIVATE)
        val saved = prefs.getString("view_mode", null)
        prefs.edit().putString("view_mode", "grid").apply()

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val list = activity.findViewById<RecyclerView>(R.id.list)
                    val discovered = activity.findViewById<RecyclerView>(R.id.discoveryList)
                    val toggle = activity.findViewById<View>(R.id.viewModeButton)

                    assertTrue(list.layoutManager is GridLayoutManager)
                    assertTrue(discovered.layoutManager is GridLayoutManager)

                    toggle.performClick()
                    assertTrue(list.layoutManager is LinearLayoutManager)
                    assertFalse(list.layoutManager is GridLayoutManager)
                    assertFalse(discovered.layoutManager is GridLayoutManager)
                    assertEquals("list", prefs.getString("view_mode", null))

                    toggle.performClick()
                    assertTrue(list.layoutManager is GridLayoutManager)
                    assertTrue(discovered.layoutManager is GridLayoutManager)
                    assertEquals("grid", prefs.getString("view_mode", null))
                }
            }
        } finally {
            prefs.edit().apply {
                if (saved == null) remove("view_mode") else putString("view_mode", saved)
            }.apply()
        }
    }
}
