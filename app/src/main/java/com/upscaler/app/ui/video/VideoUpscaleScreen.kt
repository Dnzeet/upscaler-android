package com.upscaler.app.ui.video

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.upscaler.app.data.UpscaleModel
import com.upscaler.app.engine.NativeUpscaler
import com.upscaler.app.ui.components.BeforeAfterSlider
import com.upscaler.app.video.CodecCapabilitiesHelper
import com.upscaler.app.video.UpscaleForegroundService
import com.upscaler.app.video.VideoMetadata
import com.upscaler.app.video.VideoProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VideoUpscaleScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serviceState by UpscaleForegroundService.state.collectAsState()

    val vulkanAvailable = remember { NativeUpscaler.isVulkanAvailable() }
    val detectedGpuName = remember { NativeUpscaler.getGpuName() }
    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var metadata by remember { mutableStateOf<VideoMetadata?>(null) }
    var selectedModel by remember { mutableStateOf(UpscaleModel.REALESR_ANIMEVIDEOV3) }
    var selectedScale by remember { mutableIntStateOf(2) }
    var tileSize by remember { mutableIntStateOf(128) }
    var useVulkan by remember { mutableStateOf(vulkanAvailable) }

    var isTestingFrame by remember { mutableStateOf(false) }
    var testBeforeBmp by remember { mutableStateOf<Bitmap?>(null) }
    var testAfterBmp by remember { mutableStateOf<Bitmap?>(null) }
    var testError by remember { mutableStateOf<String?>(null) }

    var isRunningDiagnostic by remember { mutableStateOf(false) }
    var diagnosticResults by remember { mutableStateOf<List<String>>(emptyList()) }

    val isBusy = serviceState.isRunning || isTestingFrame || isRunningDiagnostic

    val pickVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            selectedUri = uri
            testBeforeBmp?.recycle(); testBeforeBmp = null
            testAfterBmp?.recycle(); testAfterBmp = null
            testError = null
            scope.launch {
                metadata = withContext(Dispatchers.IO) {
                    VideoProcessor.readMetadata(context, uri)
                }
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val uri = selectedUri ?: return@rememberLauncherForActivityResult
        UpscaleForegroundService.start(context, uri, selectedModel, selectedScale, tileSize, useVulkan)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (vulkanAvailable) "GPU Terdeteksi: $detectedGpuName" else "GPU Terdeteksi: Tidak ada (CPU Only)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                val activeMode = when (serviceState.usingVulkan) {
                    true -> "Mode aktif: Vulkan GPU"
                    false -> "Mode aktif: CPU (Fallback)"
                    null -> if (useVulkan && vulkanAvailable) "Mode dipilih: Vulkan GPU" else "Mode dipilih: CPU"
                }
                Text(text = activeMode, style = MaterialTheme.typography.bodySmall)
                if (serviceState.vulkanError.isNotBlank()) {
                    Text(
                        text = "Error Vulkan: ${serviceState.vulkanError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
        OutlinedButton(
            onClick = {
                pickVideoLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                )
            },
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.VideoFile, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (selectedUri == null) "Pilih Video" else "Ganti Video")
        }

        val meta = metadata
        if (meta != null) {
            val cap = remember(meta, selectedScale) {
                CodecCapabilitiesHelper.computeSafeOutputSize(meta.width, meta.height, selectedScale)
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val durSec = meta.durationUs / 1_000_000
                    Text(
                        text = "Input: ${meta.width}×${meta.height} • ${meta.frameRate} fps • ${durSec}d",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Output: ${cap.outputWidth}×${cap.outputHeight}" +
                            if (cap.wasClamped) " (dibatasi kemampuan encoder HP maks ${cap.maxSupportedWidth}×${cap.maxSupportedHeight})" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (cap.wasClamped) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = if (meta.hasAudio) "Audio asli: dipertahankan (passthrough)" else "Audio: tidak ada track audio",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // Test 1 frame preview
        val tBefore = testBeforeBmp
        val tAfter = testAfterBmp
        if (tBefore != null && tAfter != null) {
            Text("Hasil Tes 1 Frame", style = MaterialTheme.typography.titleSmall)
            BeforeAfterSlider(
                beforeBitmap = tBefore,
                afterBitmap = tAfter,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Model selection
        Text("Model AI Video", style = MaterialTheme.typography.titleSmall)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            UpscaleModel.entries.forEach { model ->
                FilterChip(
                    selected = selectedModel == model,
                    onClick = { if (!isBusy) selectedModel = model },
                    label = {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            Text(model.displayName, fontWeight = FontWeight.Medium)
                            Text(model.description, style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Text("Skala Perbesaran", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            selectedModel.supportedScales.forEach { scale ->
                FilterChip(
                    selected = selectedScale == scale,
                    onClick = { if (!isBusy) selectedScale = scale },
                    label = { Text("${scale}x") }
                )
            }
        }

        Text(
            text = "Ukuran Tile: ${tileSize}px",
            style = MaterialTheme.typography.titleSmall
        )
        Slider(
            value = tileSize.toFloat(),
            onValueChange = { if (!isBusy) tileSize = ((it / 64f).roundToInt() * 64).coerceIn(128, 512) },
            valueRange = 128f..512f,
            steps = 5,
            enabled = !isBusy
        )

        if (vulkanAvailable) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Gunakan akselerasi Vulkan GPU", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = useVulkan,
                    onCheckedChange = {
                        if (!isBusy) {
                            useVulkan = it
                            if (it) NativeUpscaler.resetVulkanFailure()
                        }
                    },
                    enabled = !isBusy
                )
            }
        }

        if (serviceState.isRunning || serviceState.progressFraction > 0f) {
            LinearProgressIndicator(
                progress = { serviceState.progressFraction },
                modifier = Modifier.fillMaxWidth()
            )
            if (serviceState.statusText.isNotBlank()) {
                Text(serviceState.statusText, style = MaterialTheme.typography.bodySmall)
            }
            if (serviceState.processedFrames > 0) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        val totalFrameMs = serviceState.decodeMs + serviceState.colorConvertMs +
                            serviceState.inferenceMs + serviceState.encodeMs
                        Text(
                            text = "Waktu frame terakhir (${totalFrameMs} ms) • ${if (serviceState.usingVulkan == true) "Vulkan" else "CPU"}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Decode: ${serviceState.decodeMs} ms | Konversi warna: ${serviceState.colorConvertMs} ms",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Inferensi: ${serviceState.inferenceMs} ms | Encode: ${serviceState.encodeMs} ms",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        val err = testError ?: serviceState.error
        if (err != null) {
            Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        // Buttons: Tes 1 Frame & Proses Video / Batal
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val uri = selectedUri ?: return@OutlinedButton
                    isTestingFrame = true
                    testError = null
                    scope.launch {
                        val res = withContext(Dispatchers.Default) {
                            runCatching {
                                val retriever = MediaMetadataRetriever()
                                val frame = try {
                                    retriever.setDataSource(context, uri)
                                    val raw = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                        ?: error("Gagal mengambil frame video")
                                    if (raw.config == Bitmap.Config.ARGB_8888) raw
                                    else raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
                                } finally {
                                    retriever.release()
                                }
                                val upRes = NativeUpscaler.upscaleBitmap(
                                    context = context,
                                    source = frame,
                                    model = selectedModel,
                                    targetScale = selectedScale,
                                    tileSize = tileSize,
                                    useVulkan = useVulkan,
                                    onProgress = { _, _ -> }
                                )
                                val after = upRes.getOrThrow()
                                frame to after
                            }
                        }
                        isTestingFrame = false
                        res.onSuccess { (before, after) ->
                            testBeforeBmp?.recycle(); testBeforeBmp = before
                            testAfterBmp?.recycle(); testAfterBmp = after
                        }.onFailure {
                            testError = it.message ?: "Tes 1 frame gagal"
                        }
                    }
                },
                enabled = selectedUri != null && !isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Image, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (isTestingFrame) "Mengetes..." else "Tes 1 Frame")
            }

            if (!serviceState.isRunning) {
                Button(
                    onClick = {
                        val uri = selectedUri ?: return@Button
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            UpscaleForegroundService.start(
                                context, uri, selectedModel, selectedScale, tileSize, useVulkan
                            )
                        }
                    },
                    enabled = selectedUri != null && !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Proses Video")
                }
            } else {
                OutlinedButton(
                    onClick = { UpscaleForegroundService.cancel(context) },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Close, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Batal")
                }
            }
        }

        // Diagnostik Vulkan button & results
        OutlinedButton(
            onClick = {
                isRunningDiagnostic = true
                diagnosticResults = listOf("Menjalankan diagnostik 1 tile (${selectedModel.displayName} ${selectedScale}x)...")
                scope.launch {
                    val tiles = listOf(64, 128, 256)
                    val fp16Modes = listOf(false, true)
                    val results = mutableListOf<String>()
                    var anySuccess = false
                    for (t in tiles) {
                        for (fp16 in fp16Modes) {
                            val label = "Tile ${t}px | fp16=${if (fp16) "ON" else "OFF"}"
                            val res = withContext(Dispatchers.Default) {
                                NativeUpscaler.runSingleTileDiagnostic(
                                    context = context,
                                    model = selectedModel,
                                    targetScale = selectedScale,
                                    tileSize = t,
                                    useFp16 = fp16
                                )
                            }
                            if (res.startsWith("OK")) anySuccess = true
                            results.add("$label → $res")
                            diagnosticResults = results.toList()
                        }
                    }
                    if (!anySuccess) {
                        results.add("Kesimpulan: Semua kombinasi Vulkan gagal di GPU ini.")
                        diagnosticResults = results.toList()
                    }
                    isRunningDiagnostic = false
                }
            },
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isRunningDiagnostic) "Menjalankan Diagnostik Vulkan..." else "Diagnostik Vulkan (Tile 64/128/256 × FP16)")
        }

        if (diagnosticResults.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Hasil Diagnostik Vulkan ($detectedGpuName)",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    diagnosticResults.forEach { line ->
                        Text(text = line, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
