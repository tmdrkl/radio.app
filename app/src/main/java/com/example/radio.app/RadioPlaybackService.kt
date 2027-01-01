package app.radio.prime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.metadata.Metadata
import com.google.android.exoplayer2.metadata.icy.IcyInfo
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.CertPathValidatorException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class RadioPlaybackService : Service() {
    companion object {
        const val ACTION_PLAY = "app.radio.prime.action.PLAY"
        const val ACTION_TOGGLE = "app.radio.prime.action.TOGGLE"
        const val ACTION_STOP = "app.radio.prime.action.STOP"
        const val ACTION_QUERY = "app.radio.prime.action.QUERY"
        const val ACTION_STATE = "app.radio.prime.action.STATE"
        const val ACTION_SLEEP_TIMER = "app.radio.prime.action.SLEEP_TIMER"
        const val EXTRA_NAME = "station_name"
        const val EXTRA_URL = "station_url"
        const val EXTRA_FALLBACK = "station_fallback"
        const val EXTRA_LOCATION = "station_location"
        const val EXTRA_METADATA = "now_playing_meta"
        const val EXTRA_SLEEP_MINUTES = "sleep_minutes"
        const val EXTRA_SLEEP_REMAINING_MS = "sleep_remaining_ms"
        private const val CHANNEL_ID = "radio_playback"
        private const val NOTIFICATION_ID = 41
    }

    inner class LocalBinder : Binder() {
        fun service(): RadioPlaybackService = this@RadioPlaybackService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var connectWatchdog: Runnable? = null
    private var sleepTimerRunnable: Runnable? = null
    private var sleepTimerEndMs: Long = 0L
    private var player: ExoPlayer? = null
    private var fallbackUrl: String? = null
    private var currentUrl: String = ""
    private var prepared = false
    private var pausedByFocusLoss = false
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> stopPlayback()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (isPlaying) {
                    pausedByFocusLoss = true
                    player?.pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player?.volume = 0.2f
            AudioManager.AUDIOFOCUS_GAIN -> {
                player?.volume = 1f
                if (pausedByFocusLoss && isActive) {
                    pausedByFocusLoss = false
                    player?.play()
                }
            }
        }
    }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                // Headphones unplugged: pause instead of blasting audio from the speaker.
                pausedByFocusLoss = false
                player?.pause()
                playbackStatus = "Paused"
                publishState()
            }
        }
    }
    private var noisyReceiverRegistered = false
    var stationName: String = "Choose a station"
        private set
    var stationLocation: String = "Live radio"
        private set
    var nowPlayingMeta: String = ""
        private set
    var playbackStatus: String = "READY"
        private set
    var isPlaying: Boolean = false
        private set
    var isActive: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        configureTrustAnchors()
        createNotificationChannel()
        val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, noisyFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(noisyReceiver, noisyFilter)
        }
        noisyReceiverRegistered = true
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                stationName = intent.getStringExtra(EXTRA_NAME) ?: "Radio station"
                stationLocation = intent.getStringExtra(EXTRA_LOCATION).orEmpty().ifBlank { "Live radio" }
                fallbackUrl = intent.getStringExtra(EXTRA_FALLBACK)
                nowPlayingMeta = ""
                isActive = true
                isPlaying = false
                playbackStatus = "Connecting…"
                startForeground(NOTIFICATION_ID, buildNotification())
                val primary = intent.getStringExtra(EXTRA_URL).orEmpty()
                val alternates = listOfNotNull(fallbackUrl?.takeIf { it.isNotBlank() && it != primary })
                beginStream(primary, alternates)
            }
            ACTION_TOGGLE -> togglePlayback()
            ACTION_STOP -> stopPlayback()
            ACTION_SLEEP_TIMER -> {
                val minutes = intent.getIntExtra(EXTRA_SLEEP_MINUTES, 0)
                if (minutes <= 0) clearSleepTimer() else scheduleSleepTimer(minutes)
                publishState()
            }
            ACTION_QUERY -> broadcastState()
        }
        return START_NOT_STICKY
    }

    private fun beginStream(url: String, alternates: List<String> = emptyList(), statusText: String = "Connecting…") {
        releasePlayer()
        currentUrl = url
        isPlaying = false
        pausedByFocusLoss = false
        nowPlayingMeta = ""
        playbackStatus = statusText
        publishState()
        if (url.isBlank()) {
            handleStreamFailure(url, alternates, 0, 0)
            return
        }
        if (!requestAudioFocus()) {
            isPlaying = false
            playbackStatus = "Audio focus denied"
            publishState()
            return
        }
        try {
            val httpFactory = createHttpDataSourceFactory()
            val next = ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
                .build()
            player = next
            next.setWakeMode(C.WAKE_MODE_LOCAL)
            next.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (player !== next) return
                    if (state == Player.STATE_READY) {
                        prepared = true
                        if (next.isPlaying) {
                            clearConnectWatchdog()
                            isPlaying = true
                            playbackStatus = "ON AIR"
                            publishState()
                        }
                    }
                    if (state == Player.STATE_ENDED) stopPlayback()
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    if (player !== next) return
                    isPlaying = playing
                    if (playing) {
                        clearConnectWatchdog()
                        playbackStatus = "ON AIR"
                    } else if (prepared && playbackStatus == "ON AIR") {
                        playbackStatus = "Paused"
                    }
                    publishState()
                }

                override fun onMetadata(metadata: Metadata) {
                    if (player !== next) return
                    val title = extractMetadataTitle(metadata)
                    val normalized = if (title.equals(stationName, ignoreCase = true)) "" else title
                    if (normalized != nowPlayingMeta) {
                        nowPlayingMeta = normalized
                        publishState()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player === next) {
                        val nextAlternates = alternates.ifEmpty { guessAlternates(url, error) }
                            .filter { it.isNotBlank() && it != url }
                            .distinct()
                        handleStreamFailure(url, nextAlternates, error.errorCode, 0)
                    }
                }
            })
            next.setMediaItem(MediaItem.fromUri(url))
            next.prepare()
            next.playWhenReady = true
            scheduleConnectWatchdog(next, url, alternates)
        } catch (_: Exception) {
            handleStreamFailure(url, alternates, 0, 0)
        }
    }

    private fun handleStreamFailure(url: String, alternates: List<String>, what: Int, extra: Int) {
        val next = alternates.firstOrNull { it.isNotBlank() && it != url }
        if (next != null) {
            beginStream(next, alternates.dropWhile { it != next }.drop(1), statusText = "Trying alternate stream…")
        } else {
            isPlaying = false
            playbackStatus = if (what == 0 && extra == 0) "Stream unavailable" else "Stream error $what/$extra"
            releasePlayer()
            abandonAudioFocus()
            publishState()
        }
    }

    private fun isRecoverableWithHttp(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is CertPathValidatorException ||
                cause is SSLHandshakeException ||
                cause is SSLException ||
                cause.message.orEmpty().contains("Trust anchor for certification path not found", ignoreCase = true)
            ) return true
            cause = cause.cause
        }
        return false
    }

    private fun guessAlternates(url: String, error: Throwable): List<String> {
        if (!isRecoverableWithHttp(error)) return emptyList()
        val candidates = mutableListOf<String>()
        try {
            val uri = java.net.URI(url)
            val host = uri.host
            val path = uri.path.orEmpty()
            if (!host.isNullOrBlank()) {
                // Common Icecast-behind-nginx pattern: /radio/8000/mount -> http://host:8000/mount
                val m = Regex("^/(?:radio|stream|listen)/(\\d+)(/.*)$").find(path)
                if (m != null) {
                    val port = m.groupValues[1]
                    val rest = m.groupValues[2]
                    if (port != "80" && port != "443") {
                        candidates.add("http://$host:$port$rest")
                    }
                }
            }
        } catch (_: Exception) { }
        if (url.startsWith("https://", ignoreCase = true)) {
            candidates.add(url.replaceFirst("https://", "http://", ignoreCase = true))
        }
        return candidates.distinct().filter { it != url }
    }

    private fun configureTrustAnchors() {
        try {
            val systemTrustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(null as KeyStore?)
            }
            val systemTrustManager = systemTrustManagers.trustManagers
                .filterIsInstance<X509TrustManager>()
                .first()
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                systemTrustManager.acceptedIssuers.forEachIndexed { index, certificate ->
                    setCertificateEntry("system-$index", certificate)
                }
                resources.openRawResource(R.raw.isrg_root_x1).use { input ->
                    val root = CertificateFactory.getInstance("X.509").generateCertificate(input)
                    setCertificateEntry("isrg-root-x1", root)
                }
            }
            val trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }.trustManagers.filterIsInstance<X509TrustManager>().first()
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), null)
            }
            val socketFactory = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT) {
                Tls12SocketFactory(sslContext.socketFactory)
            } else {
                sslContext.socketFactory
            }
            HttpsURLConnection.setDefaultSSLSocketFactory(socketFactory)
        } catch (_: Exception) { }
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private fun patch(socket: java.net.Socket): java.net.Socket {
            if (socket is SSLSocket) {
                val supportedProtocols = socket.supportedProtocols.toSet()
                val protocols = socket.enabledProtocols.toMutableSet()
                protocols.add("TLSv1.1")
                protocols.add("TLSv1.2")
                socket.enabledProtocols = protocols.filter { it in supportedProtocols }.toTypedArray()

                // KitKat disables many TLS 1.2 / ECDHE cipher suites by default; some
                // stations (e.g. Let's Encrypt ECDSA endpoints) need them to handshake.
                val supportedCiphers = socket.supportedCipherSuites
                val enabledCiphers = socket.enabledCipherSuites.toMutableSet()
                for (cipher in supportedCiphers) {
                    if (cipher.contains("_ECDHE_") || cipher.contains("_DHE_") ||
                        cipher.contains("_GCM_") || cipher.endsWith("_SHA256") || cipher.endsWith("_SHA384")
                    ) {
                        enabledCiphers.add(cipher)
                    }
                }
                socket.enabledCipherSuites = supportedCiphers.filter { it in enabledCiphers }.toTypedArray()
            }
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket =
            patch(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): java.net.Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int): java.net.Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress, port: Int): java.net.Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(address: java.net.InetAddress, port: Int, localAddress: java.net.InetAddress, localPort: Int): java.net.Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))
    }

    private fun createHttpDataSourceFactory(): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("RadioWorld/1.0 (Android)")
            .setDefaultRequestProperties(mapOf("Icy-MetaData" to "1"))
    }

    private fun togglePlayback() {
        val current = player
        if (current == null) {
            if (isActive && currentUrl.isNotBlank()) beginStream(currentUrl)
            return
        }
        if (!prepared) return
        try {
            if (isPlaying) {
                pausedByFocusLoss = false
                clearConnectWatchdog()
                current.pause()
                playbackStatus = "Paused"
            } else {
                if (!requestAudioFocus()) {
                    playbackStatus = "Audio focus denied"
                    publishState()
                    return
                }
                current.play()
                playbackStatus = "Connecting…"
                scheduleConnectWatchdog(current, currentUrl, listOfNotNull(fallbackUrl?.takeIf { it.isNotBlank() && it != currentUrl }))
            }
            publishState()
        } catch (_: Exception) {
            isPlaying = false
            playbackStatus = "Stream unavailable"
            publishState()
        }
    }

    private fun stopPlayback() {
        releasePlayer()
        abandonAudioFocus()
        clearSleepTimer()
        isActive = false
        isPlaying = false
        pausedByFocusLoss = false
        fallbackUrl = null
        stationName = "Choose a station"
        stationLocation = "Live radio"
        nowPlayingMeta = ""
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

    private fun clearConnectWatchdog() {
        connectWatchdog?.let { mainHandler.removeCallbacks(it) }
        connectWatchdog = null
    }

    private fun sleepRemainingMs(): Long = (sleepTimerEndMs - System.currentTimeMillis()).coerceAtLeast(0L)

    private fun clearSleepTimer() {
        sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        sleepTimerEndMs = 0L
    }

    private fun scheduleSleepTimer(minutes: Int) {
        clearSleepTimer()
        sleepTimerEndMs = System.currentTimeMillis() + minutes * 60_000L
        val runnable = Runnable {
            sleepTimerRunnable = null
            sleepTimerEndMs = 0L
            if (isActive) stopPlayback() else publishState()
        }
        sleepTimerRunnable = runnable
        mainHandler.postDelayed(runnable, minutes * 60_000L)
    }

    private fun scheduleConnectWatchdog(expectedPlayer: ExoPlayer, url: String, alternates: List<String>) {
        clearConnectWatchdog()
        val watchdog = Runnable {
            if (player === expectedPlayer && !isPlaying && isActive) {
                handleStreamFailure(url, alternates, 0, 0)
            }
        }
        connectWatchdog = watchdog
        mainHandler.postDelayed(watchdog, 12000)
    }

    private fun releasePlayer() {
        clearConnectWatchdog()
        player?.let { current ->
            try { current.release() } catch (_: Exception) { }
        }
        player = null
        prepared = false
    }

    private fun extractMetadataTitle(metadata: Metadata): String {
        for (i in 0 until metadata.length()) {
            val entry = metadata[i]
            if (entry is IcyInfo) {
                val title = entry.title?.trim().orEmpty()
                if (title.isNotBlank() && title != "-") return title
            }
        }
        return ""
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
            putExtra(EXTRA_URL, currentUrl)
            putExtra(EXTRA_LOCATION, stationLocation)
            putExtra(EXTRA_METADATA, nowPlayingMeta)
            putExtra("is_playing", isPlaying)
            putExtra("is_active", isActive)
            putExtra("playback_status", playbackStatus)
            putExtra(EXTRA_SLEEP_REMAINING_MS, sleepRemainingMs())
        })
    }

    private fun formatSleepRemaining(ms: Long): String {
        val totalSeconds = ((ms + 999) / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return if (minutes >= 60) {
            val hours = minutes / 60
            val mins = minutes % 60
            String.format("%d:%02d:%02d", hours, mins, seconds)
        } else {
            String.format("%d:%02d", minutes, seconds)
        }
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
        val meta = nowPlayingMeta.takeIf { it.isNotBlank() }
        val sleepLabel = sleepRemainingMs().takeIf { it > 0L }?.let { "Sleep ${formatSleepRemaining(it)}" }
        val contentText = when {
            meta != null -> meta
            sleepLabel != null -> "$playbackStatus · $sleepLabel"
            else -> playbackStatus
        }
        val toggleIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val notificationBuilder = builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(stationName)
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(isActive)
            .addAction(toggleIcon, if (isPlaying) "Pause" else "Play", toggleIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
        if (meta != null) {
            notificationBuilder.setSubText(listOfNotNull(playbackStatus, sleepLabel).joinToString(" · "))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            notificationBuilder
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
        }
        return notificationBuilder.build()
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
        if (noisyReceiverRegistered) {
            try { unregisterReceiver(noisyReceiver) } catch (_: IllegalArgumentException) { }
            noisyReceiverRegistered = false
        }
        clearSleepTimer()
        releasePlayer()
        abandonAudioFocus()
        isActive = false
        isPlaying = false
        prepared = false
        broadcastState()
        super.onDestroy()
    }

    private fun requestAudioFocus(): Boolean {
        val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        val result = audio.requestAudioFocus(
            audioFocusChangeListener,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN
        )
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audio.abandonAudioFocus(audioFocusChangeListener)
    }
}
