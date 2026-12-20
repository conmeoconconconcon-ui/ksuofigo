package com.hocthuoc.songngu

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var ttsService: TtsForegroundService? = null
    private var isServiceBound = false
    private var lastBackPressMs = 0L

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled silently */ }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? TtsForegroundService.LocalBinder
            ttsService = binder?.getService()
            isServiceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            ttsService = null
            isServiceBound = false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()

        val serviceIntent = Intent(this, TtsForegroundService::class.java)
        startService(serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        webView = WebView(this)
        setContentView(webView)

        TtsForegroundService.jsBridgeEvaluator = { script ->
            if (!isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(AndroidTtsBridge(), "AndroidTTS")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("plecoapi://")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Không mở được liên kết ngoài", Toast.LENGTH_SHORT).show()
                    }
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Chọn tệp (.epub, .docx, .ttf, .txt)"))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 1800L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this@MainActivity, "Bấm quay lại lần nữa để thoát (app vẫn đọc ngầm nếu đang bật)", Toast.LENGTH_SHORT).show()
                }
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // Không gọi webView.onPause() để JS & WebView vẫn nhận lệnh đọc câu kế tiếp khi tắt màn hình
    override fun onPause() {
        super.onPause()
    }

    override fun onDestroy() {
        TtsForegroundService.jsBridgeEvaluator = null
        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
        webView.destroy()
        super.onDestroy()
    }

    inner class AndroidTtsBridge {
        @JavascriptInterface
        fun speakWithVoice(text: String, langTag: String, voiceName: String, rate: Float, utteranceId: String) {
            ttsService?.speakWithVoice(text, langTag, voiceName, rate, utteranceId)
        }

        @JavascriptInterface
        fun speakPair(
            text1: String, lang1: String, voice1: String,
            text2: String, lang2: String, voice2: String,
            gapMs: Int, rate: Float, utteranceId: String
        ) {
            ttsService?.speakPair(
                text1, lang1, voice1,
                text2, lang2, voice2,
                gapMs.toLong(), rate, utteranceId
            )
        }

        @JavascriptInterface
        fun prefetchText(text: String, langTag: String, voiceName: String, rate: Float) {
            ttsService?.prefetchText(text, langTag, voiceName, rate)
        }

        @JavascriptInterface
        fun stopSpeaking() {
            ttsService?.stopSpeaking()
        }

        @JavascriptInterface
        fun scheduleDelay(delayMs: Int, delayId: String) {
            ttsService?.scheduleDelay(delayMs.toLong(), delayId)
        }

        @JavascriptInterface
        fun cancelDelays() {
            ttsService?.cancelDelays()
        }

        @JavascriptInterface
        fun setPlayingState(isPlaying: Boolean, title: String, subtitle: String) {
            ttsService?.setPlayingState(isPlaying, title, subtitle)
        }

        @JavascriptInterface
        fun getVoicesJson(): String {
            return ttsService?.getVoicesJson() ?: "[]"
        }

        @JavascriptInterface
        fun exportTextFile(filename: String, content: String) {
            runOnUiThread {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, filename)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        if (uri != null) {
                            contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                            Toast.makeText(this@MainActivity, "✅ Đã lưu vào thư mục Downloads/$filename", Toast.LENGTH_LONG).show()
                            return@runOnUiThread
                        }
                    }
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    val f = File(dir, filename)
                    f.writeText(content, Charsets.UTF_8)
                    Toast.makeText(this@MainActivity, "✅ Đã lưu: ${f.absolutePath}", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Lỗi lưu file: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
