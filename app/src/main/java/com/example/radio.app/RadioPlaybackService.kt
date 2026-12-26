package app.radio.prime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class RadioPlaybackService : Service() {
    companion object {
        const val ACTION_PLAY = "app.radio.prime.action.PLAY"
        const val ACTION_TOGGLE = "app.radio.prime.action.TOGGLE"
        const val ACTION_STOP = "app.radio.prime.action.STOP"
        const val ACTION_QUERY = "app.radio.prime.action.QUERY"
        const val ACTION_STATE = "app.radio.prime.action.STATE"
        const val EXTRA_NAME = "station_name"
        const val EXTRA_URL = "station_url"
        const val EXTRA_FALLBACK = "station_fallback"
        const val EXTRA_LOCATION = "station_location"
        private const val CHANNEL_ID = "radio_playback"
        private const val NOTIFICATION_ID = 41
    }

    inner class LocalBinder : Binder() {
        fun service(): RadioPlaybackService = this@RadioPlaybackService
    }

    private val binder = LocalBinder()
    private var mediaPlayer: MediaPlayer? = null
    private var fallbackUrl: String? = null
    private var currentUrl: String = ""
    private var prepared = false
    var stationName: String = "Choose a station"
        private set
    var stationLocation: String = "Live radio"
        private set
    var playbackStatus: String = "READY"
        private set
    var isPlaying: Boolean = false
        private set
    var isActive: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                stationName = intent.getStringExtra(EXTRA_NAME) ?: "Radio station"
                stationLocation = intent.getStringExtra(EXTRA_LOCATION).orEmpty().ifBlank { "Live radio" }
                fallbackUrl = intent.getStringExtra(EXTRA_FALLBACK)
                isActive = true
                isPlaying = false
                playbackStatus = "Connecting…"
                startForeground(NOTIFICATION_ID, buildNotification())
                beginStream(intent.getStringExtra(EXTRA_URL).orEmpty(), fallbackUrl)
            }
            ACTION_TOGGLE -> togglePlayback()
            ACTION_STOP -> stopPlayback()
            ACTION_QUERY -> broadcastState()
        }
        return START_NOT_STICKY
    }

    private fun beginStream(url: String, fallback: String?) {
        releasePlayer()
        currentUrl = url
        isPlaying = false
        playbackStatus = "Connecting…"
        publishState()
        val next = MediaPlayer()
        mediaPlayer = next
        try {
            next.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                next.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
            } else {
                @Suppress("DEPRECATION")
                next.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC)
            }
            next.setDataSource(this, Uri.parse(url))
            next.setOnPreparedListener { mp ->
                if (mediaPlayer === mp) {
                    prepared = true
                    try {
                        mp.start()
                        isPlaying = true
                        playbackStatus = "ON AIR"
                        publishState()
                    } catch (_: IllegalStateException) {
                        handleStreamFailure(url, fallback, 0, 0)
                    }
                }
            }
            next.setOnCompletionListener { stopPlayback() }
            next.setOnErrorListener { mp, what, extra ->
                if (mediaPlayer === mp) handleStreamFailure(url, fallback, what, extra)
                true
            }
            next.prepareAsync()
        } catch (_: Exception) {
            handleStreamFailure(url, fallback, 0, 0)
        }
    }

    private fun handleStreamFailure(url: String, fallback: String?, what: Int, extra: Int) {
        if (!fallback.isNullOrBlank() && fallback != url) {
            playbackStatus = "Trying alternate stream…"
            publishState()
            beginStream(fallback, null)
        } else {
            isPlaying = false
            playbackStatus = "Stream error $what/$extra"
            releasePlayer()
            publishState()
        }
    }

    private fun togglePlayback() {
        val current = mediaPlayer
        if (current == null) {
            if (isActive && currentUrl.isNotBlank()) beginStream(currentUrl, null)
            return
        }
        if (!prepared) return
        try {
            if (isPlaying) {
                current.pause()
                isPlaying = false
                playbackStatus = "Paused"
            } else {
                current.start()
                isPlaying = true
                playbackStatus = "ON AIR"
            }
            publishState()
        } catch (_: IllegalStateException) {
            isPlaying = false
            playbackStatus = "Stream unavailable"
            publishState()
        }
    }

    private fun stopPlayback() {
        releasePlayer()
        isActive = false
        isPlaying = false
        stationName = "Choose a station"
        stationLocation = "Live radio"
        currentUrl = ""
        playbackStatus = "READY"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        broadcastState()
        stopSelf()
    }

    private fun releasePlayer() {
        mediaPlayer?.let { mp ->
            try {
                mp.setOnPreparedListener(null)
                mp.setOnCompletionListener(null)
                mp.setOnErrorListener(null)
                mp.release()
            } catch (_: Exception) { }
        }
        mediaPlayer = null
        prepared = false
    }

    fun sendCurrentState() = broadcastState()

    private fun publishState() {
        if (isActive) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification())
        }
        broadcastState()
    }

    private fun broadcastState() {
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).apply {
            putExtra(EXTRA_NAME, stationName)
            putExtra(EXTRA_LOCATION, stationLocation)
            putExtra("is_playing", isPlaying)
            putExtra("is_active", isActive)
            putExtra("playback_status", playbackStatus)
        })
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), pendingFlags()
        )
        val toggleIntent = PendingIntent.getService(
            this, 2, Intent(this, RadioPlaybackService::class.java).setAction(ACTION_TOGGLE), pendingFlags()
        )
        val stopIntent = PendingIntent.getService(
            this, 3, Intent(this, RadioPlaybackService::class.java).setAction(ACTION_STOP), pendingFlags()
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(stationName)
            .setContentText(playbackStatus)
            .setContentIntent(openIntent)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(isActive)
            .addAction(android.R.drawable.ic_media_pause, if (isPlaying) "Pause" else "Play", toggleIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    private fun pendingFlags(): Int = PendingIntent.FLAG_UPDATE_CURRENT or
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Radio playback", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Controls for the radio station playing in the background"
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        releasePlayer()
        super.onDestroy()
    }
}
