package app.booth.data

import android.content.Context

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("booth", Context.MODE_PRIVATE)

    var monitor: Boolean
        get() = prefs.getBoolean("monitor", false)
        set(v) = prefs.edit().putBoolean("monitor", v).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keepScreenOn", true)
        set(v) = prefs.edit().putBoolean("keepScreenOn", v).apply()

    var inputKey: String?
        get() = prefs.getString("inputKey", null)
        set(v) = prefs.edit().putString("inputKey", v).apply()

    var notificationAsked: Boolean
        get() = prefs.getBoolean("notifAsked", false)
        set(v) = prefs.edit().putBoolean("notifAsked", v).apply()

    /**
     * Extra shift applied to new takes, in ms (negative = earlier), remembered per mic + output combination
     * because every hardware path has its own unreported delay.
     */
    fun offsetMs(routeKey: String): Float = prefs.getFloat("offset:$routeKey", 0f)
    fun setOffsetMs(routeKey: String, ms: Float) = prefs.edit().putFloat("offset:$routeKey", ms).apply()
    fun isCalibrated(routeKey: String): Boolean = prefs.contains("offset:$routeKey")
}
