package svenmeier.coxswain

import android.content.Context
import androidx.core.content.edit
import java.text.DateFormat
import java.util.Date
import org.json.JSONArray
import org.json.JSONObject

object DiagnosticsLog {
    private const val FILE = "diagnostics"
    private const val MESSAGE = "last_message"
    private const val TIME = "last_time"
    private const val HEART_MESSAGE = "heart_message"
    private const val HEART_TIME = "heart_time"
    private const val HEART_FAILURE = "heart_failure"
    private const val HEART_FAILURE_TIME = "heart_failure_time"
    private const val HEART_HISTORY = "heart_history"
    private const val MAX_EVENTS = 2000

    @JvmStatic fun recordHeart(context: Context, message: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit {
            putString(HEART_MESSAGE, message)
            putLong(HEART_TIME, System.currentTimeMillis())
        }
        recordHeartEvent(context, message)
    }

    @JvmStatic fun recordHeartFailure(context: Context, message: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit {
            putString(HEART_FAILURE, message)
            putLong(HEART_FAILURE_TIME, System.currentTimeMillis())
        }
        recordHeart(context, message)
    }

    // Persist transitions, not every BPM packet. A successful row must not erase
    // the setup failures needed to diagnose an earlier row.
    @JvmStatic @Synchronized fun recordHeartEvent(context: Context, message: String) {
        val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val old = runCatching { JSONArray(preferences.getString(HEART_HISTORY, "[]")) }
            .getOrDefault(JSONArray())
        val events = JSONArray()
        val now = System.currentTimeMillis()
        val cutoff = now - 14L * 24 * 60 * 60 * 1000
        for (index in maxOf(0, old.length() - MAX_EVENTS + 1) until old.length()) {
            val event = old.optJSONObject(index) ?: continue
            if (event.optLong("time") >= cutoff) events.put(event)
        }
        events.put(JSONObject().put("time", now).put("message", message))
        preferences.edit { putString(HEART_HISTORY, events.toString()) }
    }

    @JvmStatic fun record(context: Context, message: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit {
            putString(MESSAGE, message)
            putLong(TIME, System.currentTimeMillis())
        }
    }

    @JvmStatic fun latest(context: Context): String {
        val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val keys = mutableListOf(MESSAGE to TIME, HEART_MESSAGE to HEART_TIME)
        if (preferences.getString(HEART_FAILURE, null) != preferences.getString(HEART_MESSAGE, null)) {
            keys.add(HEART_FAILURE to HEART_FAILURE_TIME)
        }
        return keys.mapNotNull { (key, timeKey) ->
            preferences.getString(key, null)?.let { message ->
                val time = preferences.getLong(timeKey, 0L)
                val label = if (key == HEART_FAILURE) "Last heart-rate issue: $message" else message
                "$label · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))}"
            }
        }.joinToString("\n").ifBlank { "No recent issues recorded" }
    }
}
