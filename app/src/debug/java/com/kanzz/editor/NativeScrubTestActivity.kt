package com.kanzz.editor

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.res.AssetFileDescriptor
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Debug-only isolated test bench for the experimental native decoder.
 * This activity never attaches to MainActivity or the production preview.
 */
class NativeScrubTestActivity : Activity(), SurfaceHolder.Callback {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val monitorExecutor = Executors.newSingleThreadExecutor()
    private val testExecutor = Executors.newSingleThreadExecutor()
    private val monitorRunning = AtomicBoolean(false)
    private val latestGeneration = AtomicLong(0L)
    private val mainLayout by lazy { LinearLayout(this) }
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusView: TextView
    private lateinit var testStatusView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var seekLabel: TextView
    private var selectedAsset: AssetFileDescriptor? = null
    private var decoderHandle = 0L
    private var durationUs = 0L
    private var isUserSeeking = false
    private var stressRunId = 0
    private val stressHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "CUPCAKE Native Scrub Lab"
        buildUi()
        surfaceView.holder.addCallback(this)
    }

    private fun buildUi() {
        mainLayout.orientation = LinearLayout.VERTICAL
        mainLayout.setPadding(dp(12), dp(12), dp(12), dp(12))
        mainLayout.setBackgroundColor(0xFF101010.toInt())

        val titleView = TextView(this).apply {
            text = "NATIVE SCRUB ENGINE • DEBUG ONLY"
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        mainLayout.addView(titleView, matchWrap())

        surfaceView = SurfaceView(this)
        // Keep the preview bounded so the controls and native diagnostics
        // remain visible on phones with short screens.
        mainLayout.addView(surfaceView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(220)
        ))

        val pickButton = Button(this).apply {
            text = "Pilih video"
            setOnClickListener { pickVideo() }
        }
        mainLayout.addView(pickButton, matchWrap())

        seekLabel = TextView(this).apply {
            text = "Posisi: 0 ms"
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
        }
        mainLayout.addView(seekLabel, matchWrap())

        seekBar = SeekBar(this).apply {
            max = 10000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) { isUserSeeking = true }
                override fun onStopTrackingTouch(bar: SeekBar?) { isUserSeeking = false }
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    requestSeek(progressToMs(progress))
                }
            })
        }
        mainLayout.addView(seekBar, matchWrap())

        val stressButton = Button(this).apply {
            text = "Uji 1 seek (diagnostik)"
            setOnClickListener { startStressTest() }
        }
        mainLayout.addView(stressButton, matchWrap())

        statusView = TextView(this).apply {
            text = "Pilih video untuk memulai pengujian."
            textSize = 12f
            setTextColor(0xFFBDBDBD.toInt())
        }
        mainLayout.addView(statusView, matchWrap())

        testStatusView = TextView(this).apply {
            text = "Stress test belum dijalankan."
            textSize = 12f
            setTextColor(0xFFFFD180.toInt())
        }
        mainLayout.addView(testStatusView, matchWrap())

        setContentView(mainLayout)
    }

    private fun pickVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_VIDEO)
    }

    @Deprecated("Legacy result callback is retained for broad Android compatibility.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VIDEO || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val asset = contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Asset descriptor tidak tersedia")
            closeDecoder()
            selectedAsset = asset
            val lengthInfo = if (asset.length > 0L) asset.length.toString() else "UNKNOWN"
            statusView.text = "Video dipilih • offset=${asset.startOffset} • length=$lengthInfo • menunggu Surface…"
            if (surfaceView.holder.surface.isValid) startDecoderIfReady()
        } catch (error: Exception) {
            statusView.text = "Gagal membuka video: ${error.message}"
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        startDecoderIfReady()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        closeDecoder()
    }

    private fun startDecoderIfReady() {
        val asset = selectedAsset ?: return
        if (decoderHandle != 0L || !surfaceView.holder.surface.isValid) return
        try {
            val created = NativeScrubDecoder.create(
                asset.parcelFileDescriptor, surfaceView.holder.surface,
                asset.startOffset, asset.length
            )
            if (created == 0L) throw IllegalStateException("Native decoder gagal dibuat")
            decoderHandle = created
            durationUs = parseStat(NativeScrubDecoder.nativeStats(created), "durationUs")
            latestGeneration.set(NativeScrubDecoder.nativeSeek(created, 0L))
            startFrameMonitor(created)
            statusView.text = "Decoder aktif • durasi ${durationUs / 1000} ms"
        } catch (error: Exception) {
            closeDecoder()
            statusView.text = "Inisialisasi gagal: ${error.message}"
        }
    }

    private fun requestSeek(positionMs: Long) {
        val handle = decoderHandle
        if (handle == 0L) return
        val generation = NativeScrubDecoder.nativeSeek(handle, positionMs)
        if (generation > 0L) {
            latestGeneration.set(generation)
            seekLabel.text = "Posisi diminta: $positionMs ms • gen $generation"
        }
    }

    private fun startFrameMonitor(handle: Long) {
        if (!monitorRunning.compareAndSet(false, true)) return
        monitorExecutor.execute {
            while (monitorRunning.get() && decoderHandle == handle) {
                val generation = latestGeneration.get()
                val completed = if (generation > 0L) {
                    try {
                        NativeScrubDecoder.nativeWaitForFrame(handle, generation, 250L)
                    } catch (_: Exception) { false }
                } else false
                val stats = try {
                    NativeScrubDecoder.nativeStats(handle)
                } catch (error: Exception) {
                    "stats unavailable: ${error.message}"
                }
                if (monitorRunning.get()) {
                    mainHandler.post {
                        if (decoderHandle == handle) {
                            val pts = parseStat(stats, "lastRenderedPtsUs") / 1000
                            val error = parseStat(stats, "workerError")
                            val state = when {
                                error != 0L -> "NATIVE ERROR • code $error"
                                completed -> "FRAME TAMPIL • gen $generation • PTS $pts ms"
                                else -> "MENUNGGU FRAME • gen $generation"
                            }
                            statusView.text = "$state\n$stats"
                        }
                    }
                }
                if (generation <= 0L) Thread.sleep(50L)
            }
        }
    }

    private fun startStressTest() {
        val handle = decoderHandle
        if (handle == 0L || durationUs <= 0L) {
            testStatusView.text = "GAGAL: decoder belum aktif. Pilih video terlebih dahulu."
            return
        }
        stressRunId++
        val run = stressRunId
        val position = durationUs / 2000L // one midpoint seek; no overlapping requests
        testStatusView.text = "UJI TUNGGAL: mengirim satu seek ke " + position + " ms…"
        testExecutor.execute {
            val generation = try { NativeScrubDecoder.nativeSeek(handle, position) } catch (_: Exception) { 0L }
            if (generation > 0L) latestGeneration.set(generation)
            val completed = if (generation > 0L) {
                try { NativeScrubDecoder.nativeWaitForFrame(handle, generation, 8000L) } catch (_: Exception) { false }
            } else false
            val stats = try { NativeScrubDecoder.nativeStats(handle) } catch (error: Exception) {
                "stats unavailable: ${error.message}"
            }
            mainHandler.post {
                if (run != stressRunId || decoderHandle != handle) return@post
                seekLabel.text = "Posisi diminta: " + position + " ms • gen " + generation
                testStatusView.text = if (completed) {
                    "SEEK TUNGGAL BERHASIL • frame diterima\n" + stats
                } else {
                    "SEEK TUNGGAL GAGAL / TIMEOUT\n" + stats
                }
            }
        }
    }

    private fun progressToMs(progress: Int): Long {
        if (durationUs <= 0L) return 0L
        return (durationUs / 1000L) * progress / seekBar.max
    }

    private fun closeDecoder() {
        stressRunId++
        val handle = decoderHandle
        decoderHandle = 0L
        monitorRunning.set(false)
        if (handle != 0L) {
            try { NativeScrubDecoder.nativeRelease(handle) } catch (_: Exception) { }
        }
        try { selectedAsset?.close() } catch (_: Exception) { }
        selectedAsset = null
        durationUs = 0L
        latestGeneration.set(0L)
    }

    override fun onDestroy() {
        closeDecoder()
        monitorExecutor.shutdownNow()
        testExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun parseStat(stats: String, key: String): Long {
        val value = stats.split(';').firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=') ?: return 0L
        return value.toLongOrNull() ?: 0L
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_VIDEO = 7401
    }
}
