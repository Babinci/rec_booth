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

    /** The folder last picked for folder exports (a Storage Access Framework tree URI), offered again next time. */
    var exportTree: String?
        get() = prefs.getString("exportTree", null)
        set(v) = prefs.edit().putString("exportTree", v).apply()

    /**
     * Line takes up by the beat the microphone hears: "bt" (when playback is over Bluetooth, the default),
     * "always" (any loudspeaker, also the phone's own) or "off".
     */
    var alignMode: String
        get() = prefs.getString("alignMode", "bt") ?: "bt"
        set(v) = prefs.edit().putString("alignMode", v).apply()

    /** What Record records (1.13): MIC, BOTH (microphone and what the phone plays) or PHONE. */
    var sources: String
        get() = prefs.getString("sources", "MIC") ?: "MIC"
        set(v) = prefs.edit().putString("sources", v).apply()

    /**
     * A session with headphones: how long after the phone-audio track holds a sound the microphone would hear it
     * (ms), by output. Measured by the phone-audio click test for that output ("click") or learned from a session
     * where the music was heard in the microphone on that output ("take"); until then the usual size for the kind
     * of output ("assumed"). With a loudspeaker this is not used: the delay is measured from the music in each take.
     */
    class CaptureLag(val ms: Float, val source: String, val at: Long) {
        val measured: Boolean get() = source != "assumed"
    }
    fun captureLag(routeKey: String): CaptureLag {
        val src = prefs.getString("capLagSrc:$routeKey", null)
        if (src != null && prefs.contains("capLag:$routeKey")) return CaptureLag(prefs.getFloat("capLag:$routeKey", 0f), src, prefs.getLong("capLagAt:$routeKey", 0L))
        return CaptureLag(when {
            ">bt:" in routeKey -> 220f
            routeKey.endsWith(">speaker") -> 60f
            else -> 65f
        }, "assumed", 0L)
    }
    fun setCaptureLag(routeKey: String, ms: Float, source: String, at: Long) =
        prefs.edit().putFloat("capLag:$routeKey", ms).putString("capLagSrc:$routeKey", source).putLong("capLagAt:$routeKey", at).apply()
    fun clearCaptureLag(routeKey: String) = prefs.edit().remove("capLag:$routeKey").remove("capLagSrc:$routeKey").remove("capLagAt:$routeKey").apply()

    /** 1.16: the note that points at "What do you record?" has been seen (or the choice was used). */
    var sourcesSeen: Boolean
        get() = prefs.getBoolean("sourcesSeen", false)
        set(v) = prefs.edit().putBoolean("sourcesSeen", v).apply()
    var notificationAsked: Boolean
        get() = prefs.getBoolean("notifAsked", false)
        set(v) = prefs.edit().putBoolean("notifAsked", v).apply()

    /**
     * Extra shift applied to new takes, in ms (negative = earlier), remembered per mic + output combination
     * because every hardware path has its own unreported delay.
     */
    fun offsetMs(routeKey: String): Float =
        // Bluetooth outputs are keyed by device name since 1.11; before, all shared one "bt" entry, which still applies
        // to a device that has none of its own
        if (!prefs.contains("offset:$routeKey") && ">bt:" in routeKey) prefs.getFloat("offset:" + routeKey.substringBefore(">bt:") + ">bt", 0f)
        else prefs.getFloat("offset:$routeKey", 0f)

    /** When the click test's result was last taken over for this route (ms since 1970), or 0: never measured. */
    fun calibratedAt(routeKey: String): Long = prefs.getLong("calAt:$routeKey", 0L)
    fun setCalibratedAt(routeKey: String, at: Long) = prefs.edit().putLong("calAt:$routeKey", at).apply()
    fun setOffsetMs(routeKey: String, ms: Float) = prefs.edit().putFloat("offset:$routeKey", ms).apply()
    fun isCalibrated(routeKey: String): Boolean = prefs.contains("offset:$routeKey")
}
