package com.upscaler.app.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.upscaler.app.MainActivity
import com.upscaler.app.data.MediaSaver
import com.upscaler.app.data.UpscaleModel
import com.upscaler.app.engine.NativeUpscaler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class VideoUpscaleUiState(
    val isRunning: Boolean = false,
    val progressFraction: Float = 0f,
    val processedFrames: Int = 0,
    val estimatedTotalFrames: Int = 0,
    val etaSeconds: Long = -1L,
    val statusText: String = "",
    val decodeMs: Long = 0L,
    val colorConvertMs: Long = 0L,
    val inferenceMs: Long = 0L,
    val encodeMs: Long = 0L,
    val usingVulkan: Boolean? = null,
    val gpuName: String = "",
    val vulkanError: String = "",
    val savedUri: Uri? = null,
    val error: String? = null
)

class UpscaleForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelFlag = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelFlag.set(true)
                NativeUpscaler.cancel()
                _state.value = _state.value.copy(statusText = "Membatalkan...")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val uriStr = intent.getStringExtra(EXTRA_URI) ?: return START_NOT_STICKY
                val modelId = intent.getStringExtra(EXTRA_MODEL_ID) ?: UpscaleModel.REALESR_ANIMEVIDEOV3.id
                val scale = intent.getIntExtra(EXTRA_SCALE, 2)
                val tileSize = intent.getIntExtra(EXTRA_TILE_SIZE, 256)
                val useVulkan = intent.getBooleanExtra(EXTRA_USE_VULKAN, true)

                val model = UpscaleModel.entries.firstOrNull { it.id == modelId }
                    ?: UpscaleModel.REALESR_ANIMEVIDEOV3

                cancelFlag.set(false)
                _state.value = VideoUpscaleUiState(
                    isRunning = true,
                    statusText = "Menyiapkan pipeline video..."
                )

                startForeground(NOTIFICATION_ID, buildNotification(0, "Memulai upscale video..."))
                acquireWakeLock()

                serviceScope.launch {
                    cacheDir.listFiles()
                        ?.filter { it.name.startsWith("upscaled_video_") }
                        ?.forEach { it.delete() }
                    val tempOut = File(cacheDir, "upscaled_video_${System.currentTimeMillis()}.mp4")
                    val res = VideoProcessor.processVideoStreaming(
                        context = applicationContext,
                        inputUri = Uri.parse(uriStr),
                        outputFile = tempOut,
                        model = model,
                        targetScale = scale,
                        tileSize = tileSize,
                        useVulkan = useVulkan,
                        cancelFlag = cancelFlag
                    ) { progress ->
                        val pct = (progress.progressFraction * 100).toInt().coerceIn(0, 100)
                        val etaText = formatEta(progress.etaSeconds)
                        val text = "Frame ${progress.processedFrames}/${progress.estimatedTotalFrames} • Sisa: $etaText"
                        _state.value = _state.value.copy(
                            isRunning = true,
                            progressFraction = progress.progressFraction,
                            processedFrames = progress.processedFrames,
                            estimatedTotalFrames = progress.estimatedTotalFrames,
                            etaSeconds = progress.etaSeconds,
                            statusText = text,
                            decodeMs = progress.decodeMs,
                            colorConvertMs = progress.colorConvertMs,
                            inferenceMs = progress.inferenceMs,
                            encodeMs = progress.encodeMs,
                            usingVulkan = progress.usingVulkan,
                            gpuName = progress.gpuName,
                            vulkanError = progress.vulkanError
                        )
                        updateNotification(pct, text)
                    }

                    res.onSuccess { file ->
                        val saveRes = MediaSaver.saveVideoToGallery(applicationContext, file)
                        file.delete()
                        saveRes.onSuccess { savedUri ->
                            _state.value = _state.value.copy(
                                isRunning = false,
                                progressFraction = 1f,
                                statusText = "Selesai! Disimpan ke Galeri (Movies/Upscaler)",
                                savedUri = savedUri
                            )
                        }.onFailure { err ->
                            _state.value = _state.value.copy(
                                isRunning = false,
                                error = err.message ?: "Gagal menyimpan video ke Galeri"
                            )
                        }
                    }.onFailure { err ->
                        tempOut.delete()
                        _state.value = VideoUpscaleUiState(
                            isRunning = false,
                            error = err.message ?: "Proses video gagal"
                        )
                    }

                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Upscaler::VideoWakeLock").apply {
            acquire(60 * 60 * 1000L) // max 1 hour safety
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Upscale Video",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(progressPct: Int, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(progressPct, text))
    }

    private fun buildNotification(progressPct: Int, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, UpscaleForegroundService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Upscaler Video Berjalan")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct, progressPct == 0)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Batal", cancelIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "upscale_video_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.upscaler.app.ACTION_START_VIDEO"
        private const val ACTION_CANCEL = "com.upscaler.app.ACTION_CANCEL_VIDEO"
        private const val EXTRA_URI = "extra_uri"
        private const val EXTRA_MODEL_ID = "extra_model_id"
        private const val EXTRA_SCALE = "extra_scale"
        private const val EXTRA_TILE_SIZE = "extra_tile_size"
        private const val EXTRA_USE_VULKAN = "extra_use_vulkan"

        private val _state = MutableStateFlow(VideoUpscaleUiState())
        val state: StateFlow<VideoUpscaleUiState> = _state.asStateFlow()

        fun start(
            context: Context,
            uri: Uri,
            model: UpscaleModel,
            scale: Int,
            tileSize: Int,
            useVulkan: Boolean
        ) {
            val intent = Intent(context, UpscaleForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URI, uri.toString())
                putExtra(EXTRA_MODEL_ID, model.id)
                putExtra(EXTRA_SCALE, scale)
                putExtra(EXTRA_TILE_SIZE, tileSize)
                putExtra(EXTRA_USE_VULKAN, useVulkan)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancel(context: Context) {
            val intent = Intent(context, UpscaleForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }

        fun formatEta(seconds: Long): String {
            if (seconds < 0L) return "menghitung..."
            val m = seconds / 60
            val s = seconds % 60
            return "%02d:%02d".format(m, s)
        }
    }
}
