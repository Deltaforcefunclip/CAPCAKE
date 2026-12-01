package com.kanzz.editor

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import java.io.File
import java.io.FileOutputStream

/** Manual Picsart workflow. Blob video downloads are streamed to app cache and
 * then published to Movies/CAPCAKE/Picsart using MediaStore. */
class PicsartBackgroundActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_PRESELECTED_VIDEO_URI = "picsart_preselected_video_uri"
    }

    private var pendingFileChooser: ValueCallback<Array<Uri>>? = null
    private var preselectedUploadUri: Uri? = null
    private var tempFile: File? = null
    private var output: FileOutputStream? = null
    private var savedUri: Uri? = null
    private var failed = false
    private lateinit var dialog: Dialog
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var importButton: Button

    private val chooseUpload = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val callback = pendingFileChooser
        pendingFileChooser = null
        if (uri == null) callback?.onReceiveValue(null)
        else {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            callback?.onReceiveValue(arrayOf(uri))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preselectedUploadUri = intent.getStringExtra(EXTRA_PRESELECTED_VIDEO_URI)?.let {
            runCatching { Uri.parse(it) }.getOrNull()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(15, 15, 15))
                setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(12).toFloat()
            }
            clipToOutline = true
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }
        val title = TextView(this).apply {
            text = "PICSART • REMOVE BACKGROUND"
            textSize = 17f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(5))
        }
        root.addView(title, LinearLayout.LayoutParams(-1, -2))

        status = TextView(this).apply {
            text = if (preselectedUploadUri != null) {
                "Klip overlay terpilih siap dikirim. Tekan Upload di Picsart untuk memasukkannya."
            } else {
                "Pilih video, hapus background, pilih latar hijau, lalu unduh hasilnya."
            }
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(dp(8), dp(0), dp(8), dp(8))
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.mediaPlaybackRequiresUserGesture = true
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(BlobBridge(), "CAPCAKE_BLOB")
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                pendingFileChooser?.onReceiveValue(null)
                pendingFileChooser = filePathCallback
                val selectedClipUri = preselectedUploadUri
                if (selectedClipUri != null) {
                    preselectedUploadUri = null
                    filePathCallback?.onReceiveValue(arrayOf(selectedClipUri))
                    pendingFileChooser = null
                    status.text = "Klip overlay sudah dimasukkan. Lanjutkan pengeditan di Picsart."
                    return true
                }
                return runCatching { chooseUpload.launch(arrayOf("video/*")); true }.getOrElse {
                    pendingFileChooser = null
                    filePathCallback?.onReceiveValue(null)
                    false
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = false
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                installBlobHandler()
            }
        }
        web.setDownloadListener(DownloadListener { url, _, disposition, mime, _ ->
            status.text = "Mengunduh hasil dari Picsart…"
            val filename = URLUtil.guessFileName(url, disposition, mime).ifBlank { "picsart-result.mp4" }
            val script = "window.CAPCAKE_DOWNLOAD_BLOB && window.CAPCAKE_DOWNLOAD_BLOB(" +
                org.json.JSONObject.quote(url) + "," + org.json.JSONObject.quote(filename) + "," +
                org.json.JSONObject.quote(mime ?: "video/mp4") + ");"
            web.evaluateJavascript(script, null)
        })
        root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val cancelButton = Button(this).apply {
            text = "CANCEL"
            setTextColor(Color.LTGRAY)
            setOnClickListener {
                setResult(RESULT_CANCELED)
                dialog.dismiss()
                finish()
            }
        }
        importButton = Button(this).apply {
            text = "IMPOR KE OVERLAY"
            isEnabled = false
            setTextColor(Color.WHITE)
            setOnClickListener { finishWithVideo() }
        }
        actions.addView(cancelButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        actions.addView(importButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(actions, LinearLayout.LayoutParams(-1, -2))

        // Use a plain Dialog instead of AlertDialog.setView(): AlertDialog wraps
        // custom content in its own scroll panel, which can measure the weighted
        // WebView at zero height and displace the action row.
        dialog = Dialog(this)
        dialog.setContentView(root)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener {
            setResult(RESULT_CANCELED)
            finish()
        }
        dialog.setOnDismissListener {
            pendingFileChooser?.onReceiveValue(null)
            pendingFileChooser = null
            if (isFinishing) {
                runCatching { web.removeJavascriptInterface("CAPCAKE_BLOB"); web.destroy() }
            }
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setGravity(Gravity.CENTER)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            (resources.displayMetrics.heightPixels * 0.84f).toInt()
        )
        web.loadUrl("https://picsart.com/video-background-remover/")
    }

    private fun installBlobHandler() {
        val script = """
            (function() {
              if (window.__capcakeDownloadHook) return;
              window.__capcakeDownloadHook = true;
              window.CAPCAKE_DOWNLOAD_BLOB = async function(url, filename, mime) {
                try {
                  const response = await fetch(url, {credentials:'include'});
                  if (!response.ok) throw new Error('HTTP ' + response.status);
                  const blob = await response.blob();
                  CAPCAKE_BLOB.begin(filename || 'picsart-result.mp4');
                  const size = 256 * 1024;
                  for (let offset = 0; offset < blob.size; offset += size) {
                    const part = await blob.slice(offset, Math.min(offset + size, blob.size)).arrayBuffer();
                    const bytes = new Uint8Array(part);
                    let binary = '';
                    for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
                    CAPCAKE_BLOB.writeChunk(btoa(binary));
                  }
                  CAPCAKE_BLOB.complete();
                } catch (e) { CAPCAKE_BLOB.error(String(e)); }
              };
              document.addEventListener('click', function(e) {
                const a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
                if (a && a.href && a.href.indexOf('blob:') === 0) {
                  e.preventDefault();
                  e.stopImmediatePropagation();
                  window.CAPCAKE_DOWNLOAD_BLOB(a.href, a.download || 'picsart-result.mp4', 'video/mp4');
                }
              }, true);
            })();
        """.trimIndent()
        web.evaluateJavascript(script, null)
    }

    private inner class BlobBridge {
        @JavascriptInterface fun begin(filename: String) {
            synchronized(this@PicsartBackgroundActivity) {
                runCatching {
                    output?.close()
                    tempFile?.delete()
                    tempFile = File(cacheDir, "picsart-" + System.currentTimeMillis() + ".part")
                    output = FileOutputStream(tempFile!!)
                    savedUri = null
                    failed = false
                    runOnUiThread {
                        importButton.isEnabled = false
                        importButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.DKGRAY))
                        status.text = "Menyimpan hasil video Picsart…"
                    }
                }.onFailure { error(it.message ?: "Gagal menyiapkan file.") }
            }
        }

        @JavascriptInterface fun writeChunk(data: String) {
            synchronized(this@PicsartBackgroundActivity) {
                if (failed) return
                runCatching {
                    val stream = output ?: throw IllegalStateException("Aliran file belum dimulai.")
                    stream.write(Base64.decode(data, Base64.DEFAULT))
                }.onFailure { error(it.message ?: "Gagal menulis data video.") }
            }
        }

        @JavascriptInterface fun complete() {
            synchronized(this@PicsartBackgroundActivity) {
                if (failed) return
                runCatching {
                    output?.flush()
                    output?.close()
                    output = null
                    val file = tempFile ?: throw IllegalStateException("File sementara tidak ditemukan.")
                    val uri = publishFile(file)
                    file.delete()
                    tempFile = null
                    runOnUiThread {
                        savedUri = uri
                        importButton.isEnabled = true
                        importButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(24, 213, 138)))
                        importButton.setTextColor(Color.BLACK)
                        status.text = "Unduhan selesai. Tekan Impor ke Overlay."
                    }
                }.onFailure { error(it.message ?: "Gagal menyimpan video.") }
            }
        }

        @JavascriptInterface fun error(message: String) {
            this@PicsartBackgroundActivity.error(message)
        }
    }

    private fun error(message: String) {
        failed = true
        runCatching { output?.close() }
        output = null
        runOnUiThread {
            importButton.isEnabled = false
            importButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.DKGRAY))
            status.text = "Unduhan gagal: $message"
        }
    }

    private fun publishFile(file: File): Uri {
        val name = "picsart-result-" + System.currentTimeMillis() + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CAPCAKE/Picsart")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Android tidak dapat membuat file di folder Movies/CAPCAKE/Picsart.")
        try {
            contentResolver.openOutputStream(uri)?.use { stream ->
                file.inputStream().use { input -> input.copyTo(stream) }
            } ?: throw IllegalStateException("Tidak dapat menulis file hasil.")
            if (Build.VERSION.SDK_INT >= 29) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, done, null, null)
            }
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun finishWithVideo() {
        val uri = savedUri ?: return
        setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        finish()
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else {
            setResult(RESULT_CANCELED)
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        pendingFileChooser?.onReceiveValue(null)
        pendingFileChooser = null
        runCatching { output?.close() }
        web.removeJavascriptInterface("CAPCAKE_BLOB")
        if (::dialog.isInitialized && dialog.isShowing) dialog.dismiss()
        runCatching { web.destroy() }
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
