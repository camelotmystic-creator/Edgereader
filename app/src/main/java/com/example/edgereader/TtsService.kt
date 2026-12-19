package com.example.edgereader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume

class TtsService : Service() {

    companion object {
        const val ACTION_PLAY = "edgereader.PLAY"
        const val ACTION_PAUSE = "edgereader.PAUSE"
        const val ACTION_TOGGLE = "edgereader.TOGGLE"
        const val ACTION_NEXT = "edgereader.NEXT"
        const val ACTION_PREV = "edgereader.PREV"
        const val ACTION_SEEK = "edgereader.SEEK"
        const val ACTION_STOP = "edgereader.STOP"
        const val EXTRA_CHUNK = "chunk"
        private const val CHANNEL = "reader"
        private const val NOTIF_ID = 1
        private const val PREFETCH = 2

        fun send(ctx: Context, action: String, chunk: Int = -1) {
            val i = Intent(ctx, TtsService::class.java).setAction(action)
            if (chunk >= 0) i.putExtra(EXTRA_CHUNK, chunk)
            ContextCompat.startForegroundService(ctx, i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var player: MediaPlayer? = null
    private lateinit var session: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val attrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Đọc sách", NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSessionCompat(this, "EdgeReader")
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                startPlayback()
            }

            override fun onPause() {
                pausePlayback()
            }

            override fun onSkipToNext() {
                jump(1)
            }

            override fun onSkipToPrevious() {
                jump(-1)
            }
        })
        session.isActive = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        when (intent?.action) {
            ACTION_PLAY -> startPlayback()
            ACTION_PAUSE -> pausePlayback()
            ACTION_TOGGLE -> if (Book.playing) pausePlayback() else startPlayback()
            ACTION_NEXT -> jump(1)
            ACTION_PREV -> jump(-1)
            ACTION_SEEK -> {
                val c = intent.getIntExtra(EXTRA_CHUNK, 0)
                if (Book.chunks.isNotEmpty()) Book.position = c.coerceIn(0, Book.chunks.size - 1)
                Prefs.setPos(this, Book.position)
                if (Book.playing) startPlayback() else {
                    pausePlayback()
                }
            }
            ACTION_STOP -> {
                pausePlayback()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> if (!Book.playing) pausePlayback()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        releaseWake()
        session.release()
        super.onDestroy()
    }

    // ---------- Điều khiển ----------

    private fun jump(delta: Int) {
        Book.jumpChapter(delta)
        Prefs.setPos(this, Book.position)
        if (Book.playing) startPlayback() else {
            updateNotification()
            Book.notifyChange()
        }
    }

    private fun startPlayback() {
        if (Book.chunks.isEmpty()) {
            pausePlayback("Chưa mở sách")
            return
        }
        job?.cancel()
        requestFocus()
        acquireWake()
        Book.playing = true
        Book.status = ""
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        updateNotification()
        Book.notifyChange()

        job = scope.launch {
            try {
                runLoop()
                Book.position = 0
                Prefs.setPos(this@TtsService, 0)
                pausePlayback("Đã đọc xong")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pausePlayback("Lỗi: ${e.message}")
            }
        }
    }

    private fun pausePlayback(message: String = "") {
        job?.cancel()
        job = null
        Book.playing = false
        if (message.isNotEmpty()) Book.status = message
        abandonFocus()
        releaseWake()
        Prefs.setPos(this, Book.position)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        updateNotification()
        Book.notifyChange()
    }

    // ---------- Vòng đọc ----------

    private suspend fun runLoop() = coroutineScope {
        val pre = HashMap<Int, Deferred<Result<ByteArray>>>()
        var i = Book.position
        while (isActive && i < Book.chunks.size) {
            Book.position = i
            val last = minOf(i + PREFETCH, Book.chunks.size - 1)
            for (k in i..last) {
                if (!pre.containsKey(k)) {
                    pre[k] = async(Dispatchers.IO) { runCatching { fetch(k) } }
                }
            }
            Book.status = "Đang tải giọng đọc…"
            Book.notifyChange()
            val data = pre.remove(i)!!.await().getOrThrow()
            Book.status = ""
            Prefs.setPos(this@TtsService, i)
            updateNotification()
            Book.notifyChange()
            if (data.isNotEmpty()) playBytes(data)
            i++
        }
    }

    private suspend fun fetch(k: Int): ByteArray {
        val text = Book.chunks[k].text
        if (text.none { it.isLetterOrDigit() }) return ByteArray(0)
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return runInterruptible(Dispatchers.IO) {
                    EdgeTts.synthesize(text, Book.voice, Book.rate)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                delay(800L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("Không tải được âm thanh")
    }

    private suspend fun playBytes(data: ByteArray) {
        val f = File.createTempFile("tts", ".mp3", cacheDir)
        val mp = MediaPlayer()
        player = mp
        try {
            f.writeBytes(data)
            mp.setAudioAttributes(attrs)
            mp.setDataSource(f.absolutePath)
            mp.prepare()
            suspendCancellableCoroutine<Unit> { cont ->
                mp.setOnCompletionListener { if (cont.isActive) cont.resume(Unit) }
                mp.setOnErrorListener { _, _, _ ->
                    if (cont.isActive) cont.resume(Unit)
                    true
                }
                mp.start()
            }
        } finally {
            try {
                mp.stop()
            } catch (_: Exception) {
            }
            mp.release()
            if (player === mp) player = null
            f.delete()
        }
    }

    // ---------- Audio focus / wake lock ----------

    private fun requestFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    pausePlayback()
                }
            }
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun acquireWake() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EdgeReader:tts").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWake() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ---------- Thông báo ----------

    private fun chapterTitle(): String {
        val c = Book.chunks.getOrNull(Book.position) ?: return ""
        return Book.chapterTitles.getOrNull(c.chapter) ?: ""
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)

        fun act(icon: Int, title: String, action: String, req: Int) = NotificationCompat.Action(
            icon, title,
            PendingIntent.getForegroundService(
                this, req, Intent(this, TtsService::class.java).setAction(action), flags
            )
        )

        val playPause = if (Book.playing) {
            act(android.R.drawable.ic_media_pause, "Tạm dừng", ACTION_PAUSE, 2)
        } else {
            act(android.R.drawable.ic_media_play, "Đọc", ACTION_PLAY, 2)
        }

        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (Book.title.isEmpty()) "Edge Reader" else Book.title)
            .setContentText(chapterTitle())
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(Book.playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(act(android.R.drawable.ic_media_previous, "Trước", ACTION_PREV, 1))
            .addAction(playPause)
            .addAction(act(android.R.drawable.ic_media_next, "Sau", ACTION_NEXT, 3))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        val state = if (Book.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build()
        )
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapterTitle())
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, Book.title)
                .build()
        )
    }
}
