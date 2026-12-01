package app.booth

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.booth.audio.Transport
import app.booth.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that exists for one reason: while it runs (with the microphone + mediaPlayback types and
 * its ongoing notification) Android lets the process keep capturing and playing after the user switches to
 * another app or turns the screen off. It is always started from the visible activity, as Android 14+ requires
 * for microphone services, and stops itself as soon as the transport stops.
 *
 * The audio itself lives in [Studio]/AudioEngine, not here.
 */
class TransportService : Service() {
    companion object {
        private const val TAG = "BoothService"
        private const val CH_TRANSPORT = "transport"
        private const val CH_ALERTS = "alerts"
        private const val NOTIF_ID = 1
        private const val ALERT_ID = 2
        private const val ACTION_STOP = "app.booth.STOP"
        private const val ACTION_REFRESH = "app.booth.REFRESH"

        @Volatile var lastStartError: String? = null

        /** The user's consent to capture phone audio, waiting for the service to be in the foreground. */
        @Volatile private var captureConsent: Pair<Int, Intent>? = null

        /** Start (or re-type) the service for a session; it calls [Studio.beginSession] once the capture may start. */
        fun startCapture(context: Context, resultCode: Int, data: Intent): Boolean {
            captureConsent = resultCode to data
            lastStartError = null
            return try {
                ContextCompat.startForegroundService(context, Intent(context, TransportService::class.java))
                true
            } catch (e: Exception) {
                Log.e(TAG, "could not start foreground service for capture", e)
                captureConsent = null
                lastStartError = e.message
                false
            }
        }

        /** Redraw the ongoing notification (the phone-audio state changed). */
        fun refresh(context: Context) {
            runCatching { context.startService(Intent(context, TransportService::class.java).setAction(ACTION_REFRESH)) }
        }

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, TransportService::class.java))
            } catch (e: Exception) {
                // Only possible if we were not in the foreground; the take still runs while the app is visible.
                Log.e(TAG, "could not start foreground service", e)
                lastStartError = e.message
            }
        }

        private fun channels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_TRANSPORT, "Recording & playback", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while rec_booth is recording or playing in the background"
                setShowBadge(false)
            })
            nm.createNotificationChannel(NotificationChannel(CH_ALERTS, "Recording problems", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Tells you if a recording was interrupted while you were in another app"
            })
        }

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Heads-up for something that went wrong while the user was looking at another app. */
        fun notifyAlert(context: Context, text: String) {
            channels(context)
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val n = NotificationCompat.Builder(context, CH_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentTitle("Recording stopped")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setColor(ContextCompat.getColor(context, R.color.rec))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(ALERT_ID, n)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var studio: Studio
    private var wakeLock: PowerManager.WakeLock? = null
    private var foreground = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) studio.engine.onBecomingNoisy()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        studio = (application as BoothApp).studio
        channels(this)
        registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        scope.launch { studio.phone.map { it?.state }.distinctUntilChanged().collect { if (foreground) updateNotification() } }
        scope.launch {
            combine(studio.transport, studio.recording, studio.project.map { it?.activeLoop != null }.distinctUntilChanged()) { t, r, _ -> t to r }.collect { (t, _) ->
                if (!foreground) return@collect
                if (t == Transport.STOPPED) shutdown() else updateNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            studio.engine.stop()
            if (!foreground) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH) {
            if (foreground) updateNotification() else stopSelf()
            return START_NOT_STICKY
        }
        // Must be called promptly after startForegroundService(), whatever the transport is doing by now.
        val consent = captureConsent
        captureConsent = null
        goForeground(capture = consent != null || studio.capturing)
        // Android 14: the capture may only be taken over once this service runs with the capture type
        if (consent != null) {
            if (foreground) studio.beginSession(consent.first, consent.second) else studio.beginSession(0, Intent())
            updateNotification()
        }
        if (studio.transport.value == Transport.STOPPED) shutdown()
        return START_NOT_STICKY
    }

    private fun goForeground(capture: Boolean = false) {
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (micGranted) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (capture) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
            foreground = true
            lastStartError = null
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            lastStartError = e.message ?: e.javaClass.simpleName
            studio.alert.value = "Android did not allow background mode to start (${lastStartError}). " +
                "Recording continues, but only while rec_booth stays on screen."
            stopSelf()
            return
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "booth:transport").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // generous upper bound; released when the transport stops
            }
        }
    }

    private fun buildNotification(): Notification {
        val t = studio.transport.value
        val rec = studio.recording.value
        val p = studio.project.value
        val recording = t == Transport.RECORDING
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TransportService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val trackName = p?.track(rec?.trackId)?.name
        val phone = studio.phone.value
        val b = NotificationCompat.Builder(this, CH_TRANSPORT)
            .setSmallIcon(if (recording) R.drawable.ic_stat_mic else R.drawable.ic_stat_play)
            .setContentTitle(
                if (recording && phone != null) (if (phone.mic) "Recording microphone + phone audio" else "Recording phone audio")
                else if (recording && rec?.passes != null) "Recording passes${trackName?.let { " · $it" } ?: ""}"
                else if (recording) "Recording${trackName?.let { " · $it" } ?: ""}${if (p?.activeLoop != null) " · loop paused" else ""}"
                else if (p?.activeLoop != null) "Playing · loop" else "Playing",
            )
            .setContentText(
                if (recording && phone != null) when (phone.state) {
                    app.booth.audio.CaptureWatch.State.RECEIVING -> "Phone audio: receiving"
                    app.booth.audio.CaptureWatch.State.BLOCKED -> "⚠ Phone audio: SILENT — the player does not allow recording"
                    app.booth.audio.CaptureWatch.State.REVOKED -> "Phone audio: Android ended the capture"
                    else -> "Phone audio: waiting for a player to play"
                }
                else if (recording && rec?.passes != null) "Every lap of the loop is kept as a take. ${p?.name ?: ""}"
                else if (recording) "${p?.name ?: ""} — still recording while you use other apps" else p?.name ?: "",
            )
            .setContentIntent(openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (recording && rec?.passes != null) "Stop & save takes" else if (recording) "Stop & save take" else "Stop", stop)
        if (recording) {
            b.setColor(ContextCompat.getColor(this, R.color.rec)).setColorized(true)
            b.setUsesChronometer(true).setShowWhen(true).setWhen(recStartedWallClock())
        } else b.setShowWhen(false)
        return b.build()
    }

    private var recWall = 0L
    private fun recStartedWallClock(): Long {
        if (recWall == 0L) recWall = System.currentTimeMillis()
        return recWall
    }

    private fun updateNotification() {
        if (studio.transport.value != Transport.RECORDING) recWall = 0L
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) }
    }

    private fun shutdown() {
        foreground = false
        recWall = 0L
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(noisyReceiver) }
        wakeLock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }
}
