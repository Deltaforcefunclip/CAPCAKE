package com.kanzz.editor

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.view.Gravity
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * Opens the public Picsart video background remover inside CAPCAKE.
 * Upload is user-initiated; completed downloads are returned to MainActivity
 * and imported as an overlay. No Picsart API key or automated site control.
 */
class PicsartBackgroundActivity : AppCompatActivity() {
    private var pendingFileChooser: ValueCallback<Array<Uri>>? = null
    private var downloadId: Long = -1L
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var returnButton: Button
    private lateinit var status: TextView

    private val chooseUpload = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val callback = pendingFileChooser
        pendingFileChooser = null
        if (uri == null) callback?.onReceiveValue(null)
        else {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            callback?.onReceiveValue(arrayOf(uri))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.rgb(16, 16, 16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(android.graphics.Color.rgb(30, 30, 30))
        }
        header.addView(TextView(this).apply {
            text = "PICSART • REMOVE BACKGROUND"
            textSize = 15f
            setTextColor(android.graphics.Color.WHITE)
        })
        status = TextView(this).apply {
            text = "Pilih video di Picsart, hapus background, lalu pilih latar hijau dan unduh hasilnya."
            textSize = 11f
            setTextColor(android.graphics.Color.LTGRAY)
            setPadding(0, dp(4), 0, dp(6))
        }
        header.addView(status)
        returnButton = Button(this).apply {
            text = "KEMBALI & IMPOR KE OVERLAY"
            isEnabled = false
            setOnClickListener { returnDownloadedVideo() }
        }
        header.addView(returnButton, LinearLayout.LayoutParams(-1, dp(44)))
        root.addView(header, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        val webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.mediaPlaybackRequiresUserGesture = true
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                pendingFileChooser?.onReceiveValue(null)
                pendingFileChooser = filePathCallback
                return runCatching {
                    chooseUpload.launch(arrayOf("video/*"))
                    true
                }.getOrElse {
                    pendingFileChooser = null
                    filePathCallback?.onReceiveValue(null)
                    false
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
        }
        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            runCatching {
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType)
                    addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url).orEmpty())
                    addRequestHeader("User-Agent", userAgent.orEmpty())
                    setTitle(URLUtil.guessFileName(url, contentDisposition, mimeType))
                    setDescription("Mengunduh hasil Green Screen Picsart")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_MOVIES,
                        "CAPCAKE/Picsart/${URLUtil.guessFileName(url, contentDisposition, mimeType)}"
                    )
                }
                val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                downloadId = manager.enqueue(request)
                status.text = "Mengunduh hasil Picsart… Setelah selesai, tekan tombol kembali & impor."
                returnButton.isEnabled = false
                mainHandler.removeCallbacks(downloadStatusCheck)
                mainHandler.postDelayed(downloadStatusCheck, 700L)
            }.onFailure {
                status.text = "Unduhan gagal dimulai: ${it.message}"
            }
        })
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        webView.loadUrl("https://picsart.com/video-background-remover/")
    }

    private val downloadStatusCheck = object : Runnable {
        override fun run() {
            if (downloadId < 0L || isFinishing) return
            val query = DownloadManager.Query().setFilterById(downloadId)
            val cursor = (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).query(query)
            cursor.use {
                if (it != null && it.moveToFirst()) {
                    when (it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            returnButton.isEnabled = true
                            status.text = "Unduhan selesai. Tekan tombol di atas untuk memasukkan video ke overlay."
                            return
                        }
                        DownloadManager.STATUS_FAILED -> {
                            status.text = "Unduhan Picsart gagal. Coba unduh ulang dari halaman Picsart."
                            return
                        }
                    }
                }
            }
            mainHandler.postDelayed(this, 900L)
        }
    }

    private fun returnDownloadedVideo() {
        if (downloadId < 0L) return
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val uri = runCatching { manager.getUriForDownloadedFile(downloadId) }.getOrNull()
        if (uri == null) {
            status.text = "File belum selesai diunduh atau unduhan gagal. Periksa notifikasi unduhan."
            return
        }
        setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        finish()
    }

    override fun onBackPressed() {
        val web = findWebView()
        if (web?.canGoBack() == true) web.goBack() else {
            setResult(RESULT_CANCELED)
            super.onBackPressed()
        }
    }

    private fun findWebView(): WebView? {
        val root = findViewById<android.view.ViewGroup>(android.R.id.content)
        fun search(group: ViewGroup): WebView? {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is WebView) return child
                if (child is ViewGroup) search(child)?.let { return it }
            }
            return null
        }
        return search(root)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(downloadStatusCheck)
        pendingFileChooser?.onReceiveValue(null)
        pendingFileChooser = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
