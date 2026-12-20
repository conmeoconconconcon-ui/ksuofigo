package com.hocthuoc.songngu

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
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class TtsForegroundService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val CHANNEL_ID = "hoc_thuoc_tts_channel"
        const val NOTIF_ID = 1001

        const val ACTION_PREV = "com.hocthuoc.songngu.ACTION_PREV"
        const val ACTION_TOGGLE = "com.hocthuoc.songngu.ACTION_TOGGLE"
        const val ACTION_NEXT = "com.hocthuoc.songngu.ACTION_NEXT"
        const val ACTION_STOP = "com.hocthuoc.songngu.ACTION_STOP"

        @Volatile
        var jsBridgeEvaluator: ((String) -> Unit)? = null
    }

    inner class LocalBinder : Binder() {
        fun getService(): TtsForegroundService = this@TtsForegroundService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    @Volatile private var isTtsReady = false
    private var pendingSpeakRunnable: Runnable? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSessionCompat? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private var isPlayingState = false
    private var currentTitle = "Học Thuộc Song Ngữ"
    private var currentSubtitle = "Sẵn sàng đọc ngầm"
    private var isForegroundStarted = false

    private val delayRunnables = mutableMapOf<String, Runnable>()

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
        initMediaSession()
        tts = TextToSpeech(this, this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREV -> sendMediaControl("prev")
            ACTION_TOGGLE -> sendMediaControl("toggle")
            ACTION_NEXT -> sendMediaControl("next")
            ACTION_STOP -> {
                stopSpeaking()
                setPlayingState(false, currentTitle, "Đã dừng")
                sendMediaControl("stop")
            }
        }
        return START_STICKY
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            isTtsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    val uid = utteranceId ?: return
                    evalJs("window._onNativeTtsStart && window._onNativeTtsStart(${JSONObject.quote(uid)});")
                }

                override fun onDone(utteranceId: String?) {
                    val uid = utteranceId ?: return
                    evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(uid)});")
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val uid = utteranceId ?: return
                    evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(uid)});")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    val uid = utteranceId ?: return
                    evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(uid)});")
                }
            })
            // Refresh JS voice list once native TTS is ready
            evalJs("typeof populateVoices === 'function' && populateVoices();")
            pendingSpeakRunnable?.let {
                mainHandler.post(it)
                pendingSpeakRunnable = null
            }
        }
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            jsBridgeEvaluator?.invoke(script)
        }
    }

    private fun sendMediaControl(action: String) {
        evalJs("window.androidMediaControl && window.androidMediaControl(${JSONObject.quote(action)});")
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HocThuocSongNgu::TtsWakeLock")
            wakeLock?.setReferenceCounted(false)
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L) // tối đa 4 tiếng mỗi phiên
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { focusChange ->
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                        sendMediaControl("stop")
                    }
                }
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
    }

    fun speakWithVoice(text: String, langTag: String, voiceName: String, rate: Float, utteranceId: String) {
        val task = Runnable {
            val engine = tts ?: return@Runnable
            requestAudioFocus()
            acquireWakeLock()

            var voiceApplied = false
            if (voiceName.isNotBlank()) {
                val match = engine.voices?.firstOrNull { it.name == voiceName }
                if (match != null) {
                    engine.voice = match
                    voiceApplied = true
                }
            }
            if (!voiceApplied) {
                val locale = when {
                    langTag.startsWith("zh", ignoreCase = true) -> Locale.SIMPLIFIED_CHINESE
                    langTag.startsWith("vi", ignoreCase = true) -> Locale("vi", "VN")
                    else -> Locale.forLanguageTag(langTag)
                }
                engine.language = locale
            }
            engine.setSpeechRate(rate.coerceIn(0.3f, 6.0f))

            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
            }
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        }

        if (isTtsReady) {
            mainHandler.post(task)
        } else {
            pendingSpeakRunnable = task
        }
    }

    fun stopSpeaking() {
        pendingSpeakRunnable = null
        cancelDelays()
        try { tts?.stop() } catch (_: Exception) {}
    }

    fun scheduleDelay(delayMs: Long, delayId: String) {
        val r = Runnable {
            delayRunnables.remove(delayId)
            evalJs("window._onNativeDelayDone && window._onNativeDelayDone(${JSONObject.quote(delayId)});")
        }
        delayRunnables[delayId] = r
        mainHandler.postDelayed(r, delayMs.coerceAtLeast(0L))
    }

    fun cancelDelays() {
        delayRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        delayRunnables.clear()
    }

    fun getVoicesJson(): String {
        val arr = JSONArray()
        val voices = try { tts?.voices } catch (_: Exception) { null } ?: return "[]"
        for (v in voices) {
            if (v.isNetworkConnectionRequired && v.quality < 200) continue
            val lang = v.locale?.toLanguageTag() ?: ""
            if (lang.startsWith("vi", true) || lang.startsWith("zh", true) || lang.startsWith("en", true)) {
                val obj = JSONObject()
                obj.put("name", v.name)
                obj.put("lang", lang)
                val shortLabel = v.locale?.getDisplayName(Locale("vi", "VN")) ?: v.name
                obj.put("label", "$shortLabel [${v.name.takeLast(8)}]")
                arr.put(obj)
            }
        }
        return arr.toString()
    }

    fun setPlayingState(playing: Boolean, title: String, subtitle: String) {
        isPlayingState = playing
        if (title.isNotBlank()) currentTitle = title
        if (subtitle.isNotBlank()) currentSubtitle = subtitle

        updateMediaSessionState()

        if (playing) {
            acquireWakeLock()
            val notif = buildNotification()
            if (!isForegroundStarted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                isForegroundStarted = true
            } else {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, notif)
            }
        } else {
            abandonAudioFocus()
            releaseWakeLock()
            if (isForegroundStarted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                isForegroundStarted = false
            }
        }
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "HocThuocSongNguSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { sendMediaControl("play") }
                override fun onPause() { sendMediaControl("pause") }
                override fun onStop() { sendMediaControl("stop") }
                override fun onSkipToNext() { sendMediaControl("next") }
                override fun onSkipToPrevious() { sendMediaControl("prev") }
            })
            isActive = true
        }
    }

    private fun updateMediaSessionState() {
        val session = mediaSession ?: return
        val state = if (isPlayingState) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP

        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .build()
        )
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentSubtitle)
                .build()
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun actionPi(action: String, reqCode: Int): PendingIntent {
            val i = Intent(this, TtsForegroundService::class.java).apply { this.action = action }
            return PendingIntent.getService(
                this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val toggleIcon = if (isPlayingState) R.drawable.ic_pause else R.drawable.ic_play
        val toggleLabel = if (isPlayingState) "Tạm dừng" else "Đọc tiếp"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(currentTitle)
            .setContentText(currentSubtitle)
            .setContentIntent(contentPi)
            .setOngoing(isPlayingState)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_prev, "Trước", actionPi(ACTION_PREV, 1))
            .addAction(toggleIcon, toggleLabel, actionPi(ACTION_TOGGLE, 2))
            .addAction(R.drawable.ic_next, "Tiếp", actionPi(ACTION_NEXT, 3))
            .addAction(R.drawable.ic_stop, "Tắt", actionPi(ACTION_STOP, 4))
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Đọc ngầm Học Thuộc Song Ngữ",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Điều khiển đọc sách khi tắt màn hình"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    override fun onDestroy() {
        cancelDelays()
        releaseWakeLock()
        abandonAudioFocus()
        mediaSession?.release()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
