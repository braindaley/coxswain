package svenmeier.coxswain

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsLogTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)

    @Test fun successfulReconnectAndRowerDisconnectPreserveEarlierHeartFailure() {
        DiagnosticsLog.recordHeartFailure(context, "Timed out while discovering services")
        DiagnosticsLog.recordHeartEvent(context, "Subscribed; waiting for first reading")
        DiagnosticsLog.recordHeart(context, "Heart-rate readings received")
        DiagnosticsLog.record(context, "Rower connection was lost")
        val latest = DiagnosticsLog.latest(context)
        assertTrue(latest.contains("Last heart-rate issue: Timed out while discovering services"))
        assertTrue(latest.contains("Heart-rate readings received"))
        assertTrue(latest.contains("Rower connection was lost"))
        val events = JSONArray(prefs.getString("heart_history", "[]"))
        assertEquals(3, events.length())
        assertEquals("Timed out while discovering services", events.getJSONObject(0).getString("message"))
    }

    @Test fun historyRecoversFromMalformedStorageAndBoundsRetainedEvents() {
        prefs.edit().putString("heart_history", "invalid").commit()
        DiagnosticsLog.recordHeartEvent(context, "Recovered")
        assertEquals(1, JSONArray(prefs.getString("heart_history", "[]")).length())
        val events = JSONArray().put(JSONObject().put("time", 1).put("message", "Expired"))
        repeat(2001) { events.put(JSONObject().put("time", System.currentTimeMillis()).put("message", "Event $it")) }
        prefs.edit().putString("heart_history", events.toString()).commit()
        DiagnosticsLog.recordHeartEvent(context, "Latest")
        val retained = JSONArray(prefs.getString("heart_history", "[]"))
        assertEquals(2000, retained.length())
        assertEquals("Latest", retained.getJSONObject(1999).getString("message"))
        assertFalse(retained.toString().contains("Expired"))
    }
}
