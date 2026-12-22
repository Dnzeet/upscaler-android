package com.upscaler.app.ui.photo

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.exifinterface.media.ExifInterface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.upscaler.app.data.MediaSaver
import com.upscaler.app.data.UpscaleModel
import com.upscaler.app.engine.NativeUpscaler
import com.upscaler.app.ui.components.BeforeAfterSlider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhotoUpscaleScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val vulkanAvailable = remember { NativeUpscaler.isVulkanAvailable() }
    val gpuName = remember { NativeUpscaler.getGpuName() }

    var sourceBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var resultBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var selectedModel by remember { mutableStateOf(UpscaleModel.REALESRGAN_X4PLUS) }
    var selectedScale by remember { mutableIntStateOf(4) }
    var tileSize by remember { mutableIntStateOf(128) }
    var useVulkan by remember { mutableStateOf(vulkanAvailable) }

    var isProcessing by remember { mutableStateOf(false) }
    var progressFraction by remember { mutableFloatStateOf(0f) }
    var progressText by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var activeModeText by remember { mutableStateOf<String?>(null) }
    var vulkanErrorText by remember { mutableStateOf<String?>(null) }

    val pickPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val bmp = loadBitmapFromUri(context, uri)
                if (bmp != null) {
                    resultBitmap?.recycle()
                    resultBitmap = null
                    sourceBitmap?.recycle()
                    sourceBitmap = bmp
                    errorMessage = null
                } else {
                    errorMessage = "Gagal membaca gambar yang dipilih"
                }
            }
        }
    }

    val storagePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && resultBitmap != null) {
            scope.launch {
                val saveRes = withContext(Dispatchers.IO) {
                    MediaSaver.saveBitmapToGallery(context, resultBitmap!!)
                }
                Toast.makeText(
                    context,
                    if (saveRes.isSuccess) "Disimpan ke Galeri (Pictures/Upscaler)"
                    else "Gagal menyimpan: ${saveRes.exceptionOrNull()?.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Hardware info card
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (vulkanAvailable) "Vulkan GPU: $gpuName" else "Vulkan tidak tersedia (Mode CPU)",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = activeModeText ?: "Engine: NCNN Real-ESRGAN (100% Offline)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (!vulkanErrorText.isNullOrBlank()) {
                        Text(
                            text = "Error Vulkan: $vulkanErrorText",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                if (vulkanAvailable) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Vulkan", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(6.dp))
                        Switch(
                            checked = useVulkan,
                            onCheckedChange = {
                                if (!isProcessing) {
                                    useVulkan = it
                                    if (it) NativeUpscaler.resetVulkanFailure()
                                }
                            },
                            enabled = !isProcessing
                        )
                    }
                }
            }
        }

        // Preview / Slider
        val src = sourceBitmap
        val res = resultBitmap
        if (src != null && res != null) {
            BeforeAfterSlider(
                beforeBitmap = src,
                afterBitmap = res,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Resolusi: ${src.width}×${src.height} → ${res.width}×${res.height}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        } else if (src != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = src.asImageBitmap(),
                    contentDescription = "Gambar asli",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Text(
                text = "Asli: ${src.width}×${src.height} → Estimasi output: ${src.width * selectedScale}×${src.height * selectedScale}",
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Pilih foto untuk diperbesar resolusinya",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        // Pick photo button
        OutlinedButton(
            onClick = {
                pickPhotoLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            enabled = !isProcessing,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Image, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (src == null) "Pilih Foto" else "Ganti Foto")
        }

        // Model selection
        Text("Model AI", style = MaterialTheme.typography.titleSmall)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            UpscaleModel.entries.forEach { model ->
                FilterChip(
                    selected = selectedModel == model,
                    onClick = {
                        if (!isProcessing) {
                            selectedModel = model
                            if (selectedScale !in model.supportedScales) {
                                selectedScale = model.supportedScales.last()
                            }
                        }
                    },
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

        // Scale selection
        Text("Skala Perbesaran", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            selectedModel.supportedScales.forEach { scale ->
                FilterChip(
                    selected = selectedScale == scale,
                    onClick = { if (!isProcessing) selectedScale = scale },
                    label = { Text("${scale}x") }
                )
            }
        }

        // Tile size slider
        Text(
            text = "Ukuran Tile: ${tileSize}px (lebih kecil = hemat RAM)",
            style = MaterialTheme.typography.titleSmall
        )
        Slider(
            value = tileSize.toFloat(),
            onValueChange = { if (!isProcessing) tileSize = ((it / 64f).roundToInt() * 64).coerceIn(128, 512) },
            valueRange = 128f..512f,
            steps = 5,
            enabled = !isProcessing
        )

        if (isProcessing) {
            LinearProgressIndicator(
                progress = { progressFraction },
                modifier = Modifier.fillMaxWidth()
            )
            Text(progressText, style = MaterialTheme.typography.bodySmall)
        }

        if (errorMessage != null) {
            Text(
                text = errorMessage!!,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }

        // Action buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!isProcessing) {
                Button(
                    onClick = {
                        val input = sourceBitmap ?: return@Button
                        isProcessing = true
                        progressFraction = 0f
                        progressText = "Memuat model..."
                        errorMessage = null

                        scope.launch {
                            val outcome = withContext(Dispatchers.Default) {
                                NativeUpscaler.upscaleBitmap(
                                    context = context,
                                    source = input,
                                    model = selectedModel,
                                    targetScale = selectedScale,
                                    tileSize = tileSize,
                                    useVulkan = useVulkan
                                ) { done, total ->
                                    scope.launch(Dispatchers.Main) {
                                        progressFraction = if (total > 0) done.toFloat() / total else 0f
                                        progressText = "Memproses tile $done / $total"
                                    }
                                }
                            }
                            isProcessing = false
                            activeModeText = if (NativeUpscaler.isUsingVulkan()) "Mode aktif: Vulkan GPU" else "Mode aktif: CPU (Fallback)"
                            vulkanErrorText = NativeUpscaler.getVulkanErrorReason().ifBlank { null }
                            outcome.onSuccess { outBmp ->
                                resultBitmap?.recycle()
                                resultBitmap = outBmp
                            }.onFailure { err ->
                                errorMessage = err.message ?: "Gagal memproses gambar"
                            }
                        }
                    },
                    enabled = src != null,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Proses Foto")
                }
            } else {
                OutlinedButton(
                    onClick = { NativeUpscaler.cancel() },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Close, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Batal")
                }
            }

            if (res != null && !isProcessing) {
                Button(
                    onClick = {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            scope.launch {
                                val saveRes = withContext(Dispatchers.IO) {
                                    MediaSaver.saveBitmapToGallery(context, res)
                                }
                                Toast.makeText(
                                    context,
                                    if (saveRes.isSuccess) "Disimpan ke Galeri (Pictures/Upscaler)"
                                    else "Gagal menyimpan: ${saveRes.exceptionOrNull()?.message}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Save, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Simpan")
                }
            }
        }
    }
}

private suspend fun loadBitmapFromUri(context: Context, uri: Uri): Bitmap? =
    withContext(Dispatchers.IO) {
        runCatching {
            val orientation = context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL

            val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeStream(stream, null, opts)
            } ?: return@withContext null

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> return@withContext raw
            }

            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            rotated
        }.getOrNull()
    }
