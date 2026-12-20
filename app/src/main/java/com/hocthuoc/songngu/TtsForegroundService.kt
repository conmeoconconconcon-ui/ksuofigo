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
import android.media.MediaPlayer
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
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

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

    private data class PairSession(
        val seq: Long,
        val utteranceId: String,
        val text1: String,
        val lang1: String,
        val voice1: String,
        val text2: String,
        val lang2: String,
        val voice2: String,
        val gapMs: Long,
        val rate: Float,
        var file1: File? = null,
        var file2: File? = null,
        var mp1: MediaPlayer? = null,
        var mp2: MediaPlayer? = null,
        var part1DonePlaying: Boolean = false,
        var part2SynthDone: Boolean = false,
        var part2FailedFallback: Boolean = false,
        var part2Started: Boolean = false,
        var gapRunnable: Runnable? = null
    )

    private data class PrefetchReq(
        val key: String,
        val text: String,
        val langTag: String,
        val voiceName: String,
        val rate: Float
    )

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val speakSeq = AtomicLong(0L)
    private val prefetchSeq = AtomicLong(0L)

    private var tts: TextToSpeech? = null
    @Volatile private var isTtsReady = false
    private var pendingStartTask: Runnable? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSessionCompat? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false

    private var isPlayingState = false
    private var currentTitle = "Học Thuộc Song Ngữ"
    private var currentSubtitle = "Sẵn sàng đọc ngầm"
    private var isForegroundStarted = false

    // Toàn bộ map/state bên dưới chỉ truy cập trên mainHandler để không xung đột đa luồng
    private val delayRunnables = mutableMapOf<String, Runnable>()
    private val synthHandlers = mutableMapOf<String, (Boolean) -> Unit>()
    private val directHandlers = mutableMapOf<String, () -> Unit>()

    private var activePair: PairSession? = null
    private var isSynthesizing = false
    private var lastVoiceKey: String = ""
    private var lastRate: Float = -1f

    // Cache pre-synthesize phần 1 câu kế tiếp (chạy nền lúc phần 2 của câu hiện tại đang phát)
    private var pendingPrefetch: PrefetchReq? = null
    private var prefetchKey: String? = null
    private var prefetchFile: File? = null
    private var prefetchReady: Boolean = false

    private val mediaAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    // Dùng duy nhất 1 listener để Android không tự bắn AUDIOFOCUS_LOSS ngược lại chính app
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                sendMediaControl("stop")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        cleanOldTempFiles()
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
            try {
                tts?.setAudioAttributes(mediaAudioAttributes)
            } catch (_: Exception) {}
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    val uid = utteranceId ?: return
                    if (uid.startsWith("dk_") || uid.startsWith("su_")) {
                        evalJs("window._onNativeTtsStart && window._onNativeTtsStart(${JSONObject.quote(uid)});")
                    }
                }

                override fun onDone(utteranceId: String?) {
                    val uid = utteranceId ?: return
                    mainHandler.post {
                        val sCb = synthHandlers.remove(uid)
                        if (sCb != null) {
                            sCb(true)
                            return@post
                        }
                        val dCb = directHandlers.remove(uid)
                        dCb?.invoke()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val uid = utteranceId ?: return
                    mainHandler.post {
                        val sCb = synthHandlers.remove(uid)
                        if (sCb != null) {
                            sCb(false)
                            return@post
                        }
                        val dCb = directHandlers.remove(uid)
                        dCb?.invoke()
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    val uid = utteranceId ?: return
                    mainHandler.post {
                        val sCb = synthHandlers.remove(uid)
                        if (sCb != null) {
                            sCb(false)
                            return@post
                        }
                        val dCb = directHandlers.remove(uid)
                        dCb?.invoke()
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    val uid = utteranceId ?: return
                    mainHandler.post {
                        synthHandlers.remove(uid)
                        directHandlers.remove(uid)
                    }
                }
            })
            evalJs("typeof populateVoices === 'function' && populateVoices();")
            pendingStartTask?.let {
                mainHandler.post(it)
                pendingStartTask = null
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
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun ensureAudioFocus() {
        if (hasAudioFocus) return
        val am = audioManager ?: return
        val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(mediaAudioAttributes)
                .setOnAudioFocusChangeListener(audioFocusChangeListener, mainHandler)
                .build()
                .also { audioFocusRequest = it }
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus && audioFocusRequest == null) return
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(audioFocusChangeListener)
            }
        } catch (_: Exception) {}
        hasAudioFocus = false
    }

    private fun makeCacheKey(text: String, langTag: String, voiceName: String, rate: Float): String {
        val r = String.format(Locale.US, "%.2f", rate.coerceIn(0.3f, 6.0f))
        return "$langTag|$voiceName|$r|${text.trim()}"
    }

    private fun sanitizeText(text: String): String {
        val cleaned = text.trim()
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500)
        } catch (_: Exception) { 3500 }
        return if (cleaned.length > maxLen) cleaned.substring(0, maxLen) else cleaned
    }

    private fun applyVoiceAndRate(engine: TextToSpeech, langTag: String, voiceName: String, rate: Float) {
        val desiredKey = "$voiceName|$langTag"
        if (desiredKey != lastVoiceKey) {
            var voiceApplied = false
            if (voiceName.isNotBlank()) {
                try {
                    val match = engine.voices?.firstOrNull { it.name == voiceName }
                    if (match != null) {
                        val rc = engine.setVoice(match)
                        voiceApplied = (rc == TextToSpeech.SUCCESS)
                    }
                } catch (_: Exception) {}
            }
            if (!voiceApplied) {
                try {
                    val locale = when {
                        langTag.equals("zh-TW", ignoreCase = true) -> Locale.TRADITIONAL_CHINESE
                        langTag.equals("zh-HK", ignoreCase = true) -> Locale("zh", "HK")
                        langTag.startsWith("zh", ignoreCase = true) -> Locale.SIMPLIFIED_CHINESE
                        langTag.startsWith("vi", ignoreCase = true) -> Locale("vi", "VN")
                        else -> Locale.forLanguageTag(langTag)
                    }
                    engine.language = locale
                } catch (_: Exception) {}
            }
            lastVoiceKey = desiredKey
        }

        val clampedRate = rate.coerceIn(0.3f, 6.0f)
        if (abs(clampedRate - lastRate) > 0.001f) {
            try {
                engine.setSpeechRate(clampedRate)
                lastRate = clampedRate
            } catch (_: Exception) {}
        }
    }

    // ==================== ĐỌC ĐƠN 1 CÂU / 1 CHỮ ====================
    fun speakWithVoice(text: String, langTag: String, voiceName: String, rate: Float, utteranceId: String) {
        val mySeq = speakSeq.incrementAndGet()
        val task = Runnable {
            if (mySeq != speakSeq.get()) return@Runnable
            val safeText = sanitizeText(text)
            if (safeText.isEmpty()) {
                cleanupActivePlayback(keepPrefetch = false)
                evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(utteranceId)});")
                return@Runnable
            }
            speakWithVoiceInternal(mySeq, safeText, langTag, voiceName, rate, utteranceId)
        }

        mainHandler.post {
            if (isTtsReady) task.run() else pendingStartTask = task
        }
    }

    private fun speakWithVoiceInternal(mySeq: Long, safeText: String, langTag: String, voiceName: String, rate: Float, utteranceId: String) {
        cleanupActivePlayback(keepPrefetch = false)
        val engine = tts
        if (engine == null) {
            evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(utteranceId)});")
            return
        }
        ensureAudioFocus()
        acquireWakeLock()
        applyVoiceAndRate(engine, langTag, voiceName, rate)
        val sid = "su_${mySeq}_${utteranceId}"
        directHandlers[sid] = {
            if (mySeq == speakSeq.get()) {
                evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(utteranceId)});")
            }
        }
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, sid)
        }
        val rc = try {
            engine.speak(safeText, TextToSpeech.QUEUE_FLUSH, params, sid)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (rc == TextToSpeech.ERROR) {
            directHandlers.remove(sid)
            evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(utteranceId)});")
        }
    }

    // ==================== ĐỌC SONG NGỮ LIỀN MẠCH (PRE-SYNTH + CẮT KHOẢNG LẶNG WAV + PIPELINE) ====================
    fun speakPair(
        text1: String, lang1: String, voice1: String,
        text2: String, lang2: String, voice2: String,
        gapMs: Long, rate: Float, utteranceId: String
    ) {
        val mySeq = speakSeq.incrementAndGet()
        val task = Runnable {
            if (mySeq != speakSeq.get()) return@Runnable

            val safe1 = sanitizeText(text1)
            val safe2 = sanitizeText(text2)
            if (safe1.isEmpty() && safe2.isEmpty()) {
                cleanupActivePlayback(keepPrefetch = false)
                evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(utteranceId)});")
                return@Runnable
            }
            if (safe1.isEmpty()) {
                speakWithVoiceInternal(mySeq, safe2, lang2, voice2, rate, utteranceId)
                return@Runnable
            }
            if (safe2.isEmpty()) {
                speakWithVoiceInternal(mySeq, safe1, lang1, voice1, rate, utteranceId)
                return@Runnable
            }

            val engine = tts
            if (engine == null) {
                evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(utteranceId)});")
                return@Runnable
            }

            // Kiểm tra xem phần 1 đã được pre-synthesize sẵn từ lúc câu trước phát chưa
            val desiredP1Key = makeCacheKey(safe1, lang1, voice1, rate)
            var reusedFile1: File? = null
            if (prefetchReady && prefetchKey == desiredP1Key) {
                val pf = prefetchFile
                if (pf != null && pf.exists() && pf.length() > 100L) {
                    reusedFile1 = pf
                    prefetchFile = null
                    prefetchKey = null
                    prefetchReady = false
                }
            }

            cleanupActivePlayback(keepPrefetch = false)
            ensureAudioFocus()
            acquireWakeLock()

            val session = PairSession(
                seq = mySeq,
                utteranceId = utteranceId,
                text1 = safe1, lang1 = lang1, voice1 = voice1,
                text2 = safe2, lang2 = lang2, voice2 = voice2,
                gapMs = gapMs.coerceAtLeast(0L),
                rate = rate.coerceIn(0.3f, 6.0f)
            )
            activePair = session

            if (reusedFile1 != null) {
                session.file1 = reusedFile1
                playPart1AndSynthPart2(session)
                return@Runnable
            }

            val f1 = File(cacheDir, "tts_p1_${mySeq}.wav")
            session.file1 = f1
            val synthId1 = "sp_${mySeq}_p1"
            applyVoiceAndRate(engine, session.lang1, session.voice1, session.rate)
            isSynthesizing = true
            val handler1: (Boolean) -> Unit = h1@{ ok ->
                isSynthesizing = false
                if (mySeq != speakSeq.get()) {
                    deleteQuietly(f1)
                    return@h1
                }
                if (!ok || !f1.exists() || f1.length() <= 100L) {
                    deleteQuietly(f1)
                    session.file1 = null
                    fallbackPairDirectFromPart1(session)
                    return@h1
                }
                trimWavSilence(f1)
                playPart1AndSynthPart2(session)
            }
            synthHandlers[synthId1] = handler1
            val rc1 = try {
                engine.synthesizeToFile(session.text1, Bundle(), f1, synthId1)
            } catch (_: Exception) {
                TextToSpeech.ERROR
            }
            if (rc1 == TextToSpeech.ERROR) {
                synthHandlers.remove(synthId1)
                isSynthesizing = false
                deleteQuietly(f1)
                session.file1 = null
                fallbackPairDirectFromPart1(session)
            }
        }

        mainHandler.post {
            if (isTtsReady) task.run() else pendingStartTask = task
        }
    }

    private fun playPart1AndSynthPart2(session: PairSession) {
        if (session.seq != speakSeq.get()) return
        val f1 = session.file1 ?: run {
            fallbackPairDirectFromPart1(session)
            return
        }

        val mp1 = MediaPlayer()
        try {
            mp1.setAudioAttributes(mediaAudioAttributes)
            mp1.setDataSource(f1.absolutePath)
            mp1.prepare()
            mp1.setOnCompletionListener {
                if (session.seq != speakSeq.get()) return@setOnCompletionListener
                session.part1DonePlaying = true
                safeReleasePlayer(session.mp1)
                session.mp1 = null
                deleteQuietly(session.file1)
                session.file1 = null
                maybeAdvanceToPart2(session)
            }
            mp1.setOnErrorListener { _, _, _ ->
                if (session.seq != speakSeq.get()) return@setOnErrorListener true
                safeReleasePlayer(session.mp1)
                session.mp1 = null
                deleteQuietly(session.file1)
                session.file1 = null
                session.part1DonePlaying = true
                maybeAdvanceToPart2(session)
                true
            }
            session.mp1 = mp1
            mp1.start()
            evalJs("window._onNativeTtsStart && window._onNativeTtsStart(${JSONObject.quote(session.utteranceId)});")
        } catch (_: Exception) {
            safeReleasePlayer(mp1)
            session.mp1 = null
            deleteQuietly(f1)
            session.file1 = null
            fallbackPairDirectFromPart1(session)
            return
        }

        // Ngay khi phần 1 BẮT ĐẦU phát qua MediaPlayer, engine TTS hoàn toàn rảnh -> synthesize sẵn phần 2 luôn!
        startSynthPart2(session)
    }

    private fun startSynthPart2(session: PairSession) {
        if (session.seq != speakSeq.get()) return
        val engine = tts
        if (engine == null) {
            session.part2FailedFallback = true
            return
        }

        val f2 = File(cacheDir, "tts_p2_${session.seq}.wav")
        session.file2 = f2
        val synthId2 = "sp_${session.seq}_p2"
        applyVoiceAndRate(engine, session.lang2, session.voice2, session.rate)
        isSynthesizing = true
        val handler2: (Boolean) -> Unit = h2@{ ok ->
            isSynthesizing = false
            if (session.seq != speakSeq.get()) {
                deleteQuietly(f2)
                return@h2
            }
            if (!ok || !f2.exists() || f2.length() <= 100L) {
                deleteQuietly(f2)
                session.file2 = null
                session.part2FailedFallback = true
                maybeAdvanceToPart2(session)
                return@h2
            }
            trimWavSilence(f2)

            // Chuẩn bị sẵn mp2 trong bộ nhớ để vừa dứt mp1 là mp2 phát tức thì!
            val mp2 = MediaPlayer()
            try {
                mp2.setAudioAttributes(mediaAudioAttributes)
                mp2.setDataSource(f2.absolutePath)
                mp2.prepare()
                session.mp2 = mp2
                session.part2SynthDone = true
            } catch (_: Exception) {
                safeReleasePlayer(mp2)
                deleteQuietly(f2)
                session.file2 = null
                session.part2FailedFallback = true
            }
            maybeAdvanceToPart2(session)
        }
        synthHandlers[synthId2] = handler2

        val rc2 = try {
            engine.synthesizeToFile(session.text2, Bundle(), f2, synthId2)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (rc2 == TextToSpeech.ERROR) {
            synthHandlers.remove(synthId2)
            isSynthesizing = false
            deleteQuietly(f2)
            session.file2 = null
            session.part2FailedFallback = true
            maybeAdvanceToPart2(session)
        }
    }

    private fun maybeAdvanceToPart2(session: PairSession) {
        if (session.seq != speakSeq.get()) return
        if (!session.part1DonePlaying || session.part2Started) return
        if (!session.part2SynthDone && !session.part2FailedFallback) return

        session.part2Started = true
        val launchPart2 = Runnable {
            if (session.seq != speakSeq.get()) return@Runnable
            session.gapRunnable = null
            val mp2 = session.mp2
            if (mp2 != null) {
                try {
                    mp2.setOnCompletionListener {
                        if (session.seq != speakSeq.get()) return@setOnCompletionListener
                        finishSession(session)
                    }
                    mp2.setOnErrorListener { _, _, _ ->
                        if (session.seq != speakSeq.get()) return@setOnErrorListener true
                        safeReleasePlayer(session.mp2)
                        session.mp2 = null
                        deleteQuietly(session.file2)
                        session.file2 = null
                        fallbackSpeakPart2Direct(session)
                        true
                    }
                    mp2.start()
                    // Trong lúc phần 2 đang đọc ra loa -> pre-synthesize sẵn phần 1 câu kế tiếp!
                    maybeStartPrefetch()
                } catch (_: Exception) {
                    safeReleasePlayer(session.mp2)
                    session.mp2 = null
                    deleteQuietly(session.file2)
                    session.file2 = null
                    fallbackSpeakPart2Direct(session)
                }
            } else {
                fallbackSpeakPart2Direct(session)
            }
        }

        if (session.gapMs <= 0L) {
            launchPart2.run()
        } else {
            session.gapRunnable = launchPart2
            mainHandler.postDelayed(launchPart2, session.gapMs)
        }
    }

    private fun fallbackPairDirectFromPart1(session: PairSession) {
        if (session.seq != speakSeq.get()) return
        val engine = tts
        if (engine == null) {
            finishSession(session)
            return
        }
        applyVoiceAndRate(engine, session.lang1, session.voice1, session.rate)
        val did1 = "dk_${session.seq}_p1"
        val direct1: () -> Unit = d1@{
            if (session.seq != speakSeq.get()) return@d1
            val goP2 = Runnable {
                if (session.seq != speakSeq.get()) return@Runnable
                session.gapRunnable = null
                fallbackSpeakPart2Direct(session)
            }
            if (session.gapMs <= 0L) {
                goP2.run()
            } else {
                session.gapRunnable = goP2
                mainHandler.postDelayed(goP2, session.gapMs)
            }
        }
        directHandlers[did1] = direct1
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, did1)
        }
        val rc = try {
            engine.speak(session.text1, TextToSpeech.QUEUE_FLUSH, params, did1)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (rc == TextToSpeech.ERROR) {
            directHandlers.remove(did1)
            fallbackSpeakPart2Direct(session)
        }
    }

    private fun fallbackSpeakPart2Direct(session: PairSession) {
        if (session.seq != speakSeq.get()) return
        val engine = tts
        if (engine == null) {
            finishSession(session)
            return
        }
        applyVoiceAndRate(engine, session.lang2, session.voice2, session.rate)
        val did2 = "dk_${session.seq}_p2"
        directHandlers[did2] = {
            if (session.seq == speakSeq.get()) {
                finishSession(session)
            }
        }
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, did2)
        }
        val rc = try {
            engine.speak(session.text2, TextToSpeech.QUEUE_FLUSH, params, did2)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (rc == TextToSpeech.ERROR) {
            directHandlers.remove(did2)
            finishSession(session)
        }
    }

    private fun finishSession(session: PairSession) {
        if (session.seq != speakSeq.get()) return
        session.gapRunnable?.let { mainHandler.removeCallbacks(it) }
        session.gapRunnable = null
        safeReleasePlayer(session.mp1)
        safeReleasePlayer(session.mp2)
        session.mp1 = null
        session.mp2 = null
        deleteQuietly(session.file1)
        deleteQuietly(session.file2)
        session.file1 = null
        session.file2 = null
        if (activePair?.seq == session.seq) activePair = null
        evalJs("window._onNativeTtsDone && window._onNativeTtsDone(${JSONObject.quote(session.utteranceId)});")
    }

    // ==================== PRE-SYNTH PHẦN 1 CỦA CÂU KẾ TIẾP ====================
    fun prefetchText(text: String, langTag: String, voiceName: String, rate: Float) {
        val safeText = sanitizeText(text)
        if (safeText.isEmpty()) return
        val key = makeCacheKey(safeText, langTag, voiceName, rate)
        mainHandler.post {
            if (prefetchReady && prefetchKey == key) return@post
            pendingPrefetch = PrefetchReq(key, safeText, langTag, voiceName, rate)
            val ap = activePair
            if (!isSynthesizing && (ap == null || ap.part2Started)) {
                maybeStartPrefetch()
            }
        }
    }

    private fun maybeStartPrefetch() {
        val req = pendingPrefetch ?: return
        if (isSynthesizing || !isTtsReady) return
        val engine = tts ?: return
        pendingPrefetch = null

        clearPrefetchCache()
        val pfIdNum = prefetchSeq.incrementAndGet()
        val pfFile = File(cacheDir, "tts_pf_${pfIdNum}.wav")
        val synthId = "pf_${pfIdNum}"
        prefetchKey = req.key
        prefetchFile = pfFile
        prefetchReady = false

        applyVoiceAndRate(engine, req.langTag, req.voiceName, req.rate)
        isSynthesizing = true
        val pfHandler: (Boolean) -> Unit = pf@{ ok ->
            isSynthesizing = false
            if (prefetchKey != req.key || prefetchFile != pfFile) {
                deleteQuietly(pfFile)
                return@pf
            }
            if (ok && pfFile.exists() && pfFile.length() > 100L) {
                trimWavSilence(pfFile)
                prefetchReady = true
            } else {
                clearPrefetchCache()
            }
        }
        synthHandlers[synthId] = pfHandler
        val rc = try {
            engine.synthesizeToFile(req.text, Bundle(), pfFile, synthId)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (rc == TextToSpeech.ERROR) {
            synthHandlers.remove(synthId)
            isSynthesizing = false
            clearPrefetchCache()
        }
    }

    private fun clearPrefetchCache() {
        deleteQuietly(prefetchFile)
        prefetchFile = null
        prefetchKey = null
        prefetchReady = false
    }

    private fun cleanupActivePlayback(keepPrefetch: Boolean) {
        synthHandlers.clear()
        directHandlers.clear()
        isSynthesizing = false
        pendingStartTask = null
        if (!keepPrefetch) {
            pendingPrefetch = null
            clearPrefetchCache()
        }
        activePair?.let { s ->
            s.gapRunnable?.let { mainHandler.removeCallbacks(it) }
            s.gapRunnable = null
            safeReleasePlayer(s.mp1)
            safeReleasePlayer(s.mp2)
            s.mp1 = null
            s.mp2 = null
            deleteQuietly(s.file1)
            deleteQuietly(s.file2)
            s.file1 = null
            s.file2 = null
        }
        activePair = null
        try { tts?.stop() } catch (_: Exception) {}
    }

    fun stopSpeaking() {
        speakSeq.incrementAndGet()
        mainHandler.post {
            cancelDelaysOnMain()
            cleanupActivePlayback(keepPrefetch = false)
        }
    }

    // ==================== CẮT KHOẢNG LẶNG ĐẦU/CUỐI WAV PCM 16-BIT AN TOÀN ====================
    private fun readLeUInt16(b: ByteArray, offset: Int): Int {
        return (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readLeInt32(b: ByteArray, offset: Int): Int {
        return (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun writeLeInt32(b: ByteArray, offset: Int, v: Int) {
        b[offset] = (v and 0xFF).toByte()
        b[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        b[offset + 2] = ((v ushr 16) and 0xFF).toByte()
        b[offset + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun writeLeInt16(b: ByteArray, offset: Int, v: Int) {
        b[offset] = (v and 0xFF).toByte()
        b[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun trimWavSilence(file: File) {
        try {
            val fileLen = file.length()
            if (fileLen < 44L || fileLen > 10L * 1024L * 1024L) return
            val bytes = file.readBytes()
            if (bytes.size < 44) return
            if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
                bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
                bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
                bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
            ) return

            var audioFormat = -1
            var numChannels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataOffset = -1
            var dataSize = 0

            var pos = 12
            while (pos + 8 <= bytes.size) {
                val id0 = bytes[pos].toInt().toChar()
                val id1 = bytes[pos + 1].toInt().toChar()
                val id2 = bytes[pos + 2].toInt().toChar()
                val id3 = bytes[pos + 3].toInt().toChar()
                val chunkSize = readLeInt32(bytes, pos + 4)
                if (chunkSize < 0) return
                val chunkId = "$id0$id1$id2$id3"
                val chunkDataPos = pos + 8
                if (chunkId == "fmt " && chunkSize >= 16 && chunkDataPos + 16 <= bytes.size) {
                    audioFormat = readLeUInt16(bytes, chunkDataPos)
                    numChannels = readLeUInt16(bytes, chunkDataPos + 2)
                    sampleRate = readLeInt32(bytes, chunkDataPos + 4)
                    bitsPerSample = readLeUInt16(bytes, chunkDataPos + 14)
                } else if (chunkId == "data") {
                    dataOffset = chunkDataPos
                    dataSize = minOf(chunkSize, bytes.size - chunkDataPos)
                    break
                }
                val pad = if (chunkSize % 2 == 1) 1 else 0
                val next = chunkDataPos + chunkSize + pad
                if (next <= pos) return
                pos = next
            }

            if (audioFormat != 1 || bitsPerSample != 16 || numChannels < 1 || sampleRate !in 8000..96000 || dataOffset < 0) return
            val frameSize = numChannels * 2
            val totalFrames = dataSize / frameSize
            if (totalFrames < 10) return

            val threshold = 220 // ~ -43.5 dBFS: bỏ khoảng lặng số nhưng giữ nguyên phụ âm nhẹ
            var firstLoud = -1
            for (f in 0 until totalFrames) {
                val fPos = dataOffset + f * frameSize
                var loud = false
                for (c in 0 until numChannels) {
                    val sPos = fPos + c * 2
                    val sample = ((bytes[sPos].toInt() and 0xFF) or (bytes[sPos + 1].toInt() shl 8)).toShort().toInt()
                    if (abs(sample) > threshold) { loud = true; break }
                }
                if (loud) { firstLoud = f; break }
            }
            if (firstLoud < 0) return

            var lastLoud = -1
            for (f in totalFrames - 1 downTo firstLoud) {
                val fPos = dataOffset + f * frameSize
                var loud = false
                for (c in 0 until numChannels) {
                    val sPos = fPos + c * 2
                    val sample = ((bytes[sPos].toInt() and 0xFF) or (bytes[sPos + 1].toInt() shl 8)).toShort().toInt()
                    if (abs(sample) > threshold) { loud = true; break }
                }
                if (loud) { lastLoud = f; break }
            }
            if (lastLoud <= firstLoud) return

            val leadPad = (sampleRate * 15) / 1000
            val trailPad = (sampleRate * 25) / 1000
            val startFrame = maxOf(0, firstLoud - leadPad)
            val endFrame = minOf(totalFrames - 1, lastLoud + trailPad)

            val savedFrames = startFrame + (totalFrames - 1 - endFrame)
            if (savedFrames < (sampleRate * 60) / 1000) return

            val newFrameCount = endFrame - startFrame + 1
            val newDataSize = newFrameCount * frameSize
            val out = ByteArray(44 + newDataSize)
            out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
            writeLeInt32(out, 4, 36 + newDataSize)
            out[8] = 'W'.code.toByte(); out[9] = 'A'.code.toByte(); out[10] = 'V'.code.toByte(); out[11] = 'E'.code.toByte()
            out[12] = 'f'.code.toByte(); out[13] = 'm'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = ' '.code.toByte()
            writeLeInt32(out, 16, 16)
            writeLeInt16(out, 20, 1)
            writeLeInt16(out, 22, numChannels)
            writeLeInt32(out, 24, sampleRate)
            writeLeInt32(out, 28, sampleRate * frameSize)
            writeLeInt16(out, 32, frameSize)
            writeLeInt16(out, 34, 16)
            out[36] = 'd'.code.toByte(); out[37] = 'a'.code.toByte(); out[38] = 't'.code.toByte(); out[39] = 'a'.code.toByte()
            writeLeInt32(out, 40, newDataSize)

            System.arraycopy(bytes, dataOffset + startFrame * frameSize, out, 44, newDataSize)
            file.writeBytes(out)
        } catch (_: Exception) {}
    }

    private fun safeReleasePlayer(mp: MediaPlayer?) {
        if (mp == null) return
        try { if (mp.isPlaying) mp.stop() } catch (_: Exception) {}
        try { mp.release() } catch (_: Exception) {}
    }

    private fun deleteQuietly(f: File?) {
        if (f == null) return
        try { if (f.exists()) f.delete() } catch (_: Exception) {}
    }

    private fun cleanOldTempFiles() {
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("tts_p") && f.name.endsWith(".wav")) {
                    f.delete()
                }
            }
        } catch (_: Exception) {}
    }

    // ==================== DELAY AN TOÀN CHO JS ====================
    fun scheduleDelay(delayMs: Long, delayId: String) {
        mainHandler.post {
            val r = Runnable {
                delayRunnables.remove(delayId)
                evalJs("window._onNativeDelayDone && window._onNativeDelayDone(${JSONObject.quote(delayId)});")
            }
            delayRunnables.remove(delayId)?.let { mainHandler.removeCallbacks(it) }
            delayRunnables[delayId] = r
            mainHandler.postDelayed(r, delayMs.coerceAtLeast(0L))
        }
    }

    fun cancelDelays() {
        mainHandler.post { cancelDelaysOnMain() }
    }

    private fun cancelDelaysOnMain() {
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
        mainHandler.post {
            isPlayingState = playing
            if (title.isNotBlank()) currentTitle = title
            if (subtitle.isNotBlank()) currentSubtitle = subtitle

            updateMediaSessionState()

            if (playing) {
                ensureAudioFocus()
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
        speakSeq.incrementAndGet()
        cancelDelaysOnMain()
        cleanupActivePlayback(keepPrefetch = false)
        cleanOldTempFiles()
        releaseWakeLock()
        abandonAudioFocus()
        mediaSession?.release()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
