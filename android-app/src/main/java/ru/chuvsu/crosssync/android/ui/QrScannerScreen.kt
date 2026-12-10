package ru.chuvsu.crosssync.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.launch
import ru.chuvsu.crosssync.android.data.TrustedServerConfig
import ru.chuvsu.crosssync.android.pairing.PairingClient
import ru.chuvsu.crosssync.android.pairing.PairingResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private sealed interface ScannerUiState {
    data object Scanning : ScannerUiState
    data class Pairing(val statusText: String) : ScannerUiState
    data class Error(val message: String) : ScannerUiState
}

@Composable
fun QrScannerScreen(
    onPaired: (TrustedServerConfig) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pairingClient = remember(context) { PairingClient(context) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED,
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var uiState by remember { mutableStateOf<ScannerUiState>(ScannerUiState.Scanning) }
    val processingLock = remember { AtomicBoolean(false) }

    Box(modifier = modifier.fillMaxSize()) {
        if (!hasCameraPermission) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Для сканирования QR-кода ПК нужен доступ к камере.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onCancel) {
                        Text("Назад")
                    }
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Разрешить камеру")
                    }
                }
            }
            return@Box
        }

        CameraQrPreview(
            isScanningEnabled = uiState is ScannerUiState.Scanning,
            onQrDetected = { rawText ->
                if (!processingLock.compareAndSet(false, true)) return@CameraQrPreview
                scope.launch {
                    uiState = ScannerUiState.Pairing("Проверка QR-кода...")
                    when (
                        val result = pairingClient.pairFromQr(rawText) { step ->
                            scope.launch {
                                uiState = ScannerUiState.Pairing(step)
                            }
                        }
                    ) {
                        is PairingResult.Success -> {
                            onPaired(result.server)
                        }
                        is PairingResult.Failure -> {
                            uiState = ScannerUiState.Error(result.message)
                        }
                    }
                }
            },
            onCameraError = { message ->
                uiState = ScannerUiState.Error(message)
            },
        )

        // Рамка прицеливания по центру экрана
        if (uiState is ScannerUiState.Scanning) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(250.dp)
                    .border(
                        width = 3.dp,
                        color = Color.White.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(16.dp),
                    ),
            )
        }

        // Верхняя панель статуса
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = 48.dp, start = 16.dp, end = 16.dp),
            shape = RoundedCornerShape(12.dp),
            color = Color.Black.copy(alpha = 0.65f),
        ) {
            Text(
                text = "Наведите камеру на QR-код в CrossSync на ПК",
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }

        // Оверлей подключения или ошибки
        when (val state = uiState) {
            is ScannerUiState.Scanning -> {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 36.dp)
                        .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(24.dp)),
                ) {
                    Text("Отмена", color = Color.White)
                }
            }

            is ScannerUiState.Pairing -> {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(24.dp),
                    shape = RoundedCornerShape(16.dp),
                    tonalElevation = 6.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = state.statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            is ScannerUiState.Error -> {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(24.dp),
                    shape = RoundedCornerShape(16.dp),
                    tonalElevation = 6.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Ошибка сопряжения",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                        ) {
                            OutlinedButton(onClick = onCancel) {
                                Text("Закрыть")
                            }
                            Button(
                                onClick = {
                                    processingLock.set(false)
                                    uiState = ScannerUiState.Scanning
                                },
                            ) {
                                Text("Повторить")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraQrPreview(
    isScanningEnabled: Boolean,
    onQrDetected: (String) -> Unit,
    onCameraError: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val enabledFlag = remember { AtomicBoolean(isScanningEnabled) }
    enabledFlag.set(isScanningEnabled)

    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val disposed = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            runCatching { cameraProvider?.unbindAll() }
            analyzerExecutor.shutdown()
        }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }

            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener(
                {
                    if (disposed.get()) return@addListener
                    try {
                        val provider = providerFuture.get()
                        cameraProvider = provider

                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }

                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                            .also {
                                it.setAnalyzer(
                                    analyzerExecutor,
                                    QrImageAnalyzer(
                                        isEnabled = { enabledFlag.get() },
                                        onQrFound = onQrDetected,
                                    ),
                                )
                            }

                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis,
                        )
                    } catch (e: Exception) {
                        Log.e("QrScannerScreen", "Failed to bind CameraX", e)
                        onCameraError("Не удалось запустить камеру: ${e.message ?: e::class.simpleName}")
                    }
                },
                ContextCompat.getMainExecutor(ctx),
            )
            previewView
        },
    )
}

private class QrImageAnalyzer(
    private val isEnabled: () -> Boolean,
    private val onQrFound: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    override fun analyze(image: ImageProxy) {
        try {
            if (!isEnabled()) return

            val width = image.width
            val height = image.height
            val lumaBytes = extractLumaBytes(image)
            val source = PlanarYUVLuminanceSource(
                lumaBytes,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )

            val text = decode(BinaryBitmap(HybridBinarizer(source)))
                ?: decode(BinaryBitmap(GlobalHistogramBinarizer(source)))

            if (!text.isNullOrBlank()) {
                onQrFound(text)
            }
        } finally {
            reader.reset()
            image.close()
        }
    }

    private fun decode(bitmap: BinaryBitmap): String? =
        try {
            reader.decodeWithState(bitmap).text
        } catch (_: NotFoundException) {
            null
        } catch (_: Exception) {
            null
        }

    private fun extractLumaBytes(image: ImageProxy): ByteArray {
        val yPlane = image.planes[0]
        val buffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val width = image.width
        val height = image.height
        val data = ByteArray(width * height)

        if (rowStride == width && buffer.remaining() >= data.size) {
            buffer.get(data)
            return data
        }

        val rowBuffer = ByteArray(rowStride)
        for (row in 0 until height) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val toRead = minOf(rowStride, remaining)
            buffer.get(rowBuffer, 0, toRead)
            val toCopy = minOf(width, toRead)
            System.arraycopy(rowBuffer, 0, data, row * width, toCopy)
        }
        return data
    }
}