package ru.chuvsu.crosssync.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.delay
import ru.chuvsu.crosssync.desktop.net.LocalIpv4Address
import ru.chuvsu.crosssync.desktop.net.NetworkInterfaces
import ru.chuvsu.crosssync.desktop.server.PairingOffer
import ru.chuvsu.crosssync.desktop.server.SyncHubServer
import kotlin.math.ceil

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QrCodeDialog(
    server: SyncHubServer,
    onDismiss: () -> Unit,
) {
    var addresses by remember { mutableStateOf(NetworkInterfaces.getLocalIpv4Addresses()) }
    var selectedIp by remember { mutableStateOf(addresses.firstOrNull()?.ip) }
    var offer by remember { mutableStateOf<PairingOffer?>(null) }
    var qrMatrix by remember { mutableStateOf<BitMatrix?>(null) }
    var remainingMs by remember { mutableLongStateOf(0L) }
    var generationError by remember { mutableStateOf<String?>(null) }

    fun regenerateOffer(hostIp: String?) {
        if (hostIp.isNullOrBlank()) {
            offer = null
            qrMatrix = null
            remainingMs = 0L
            generationError = "Локальный IPv4-адрес не найден. Подключите ПК к Wi-Fi или LAN."
            return
        }
        runCatching {
            val newOffer = server.createPairingOffer(hostIp)
            val matrix = encodeQrMatrix(newOffer.qrPayload.toQrString())
            newOffer to matrix
        }.onSuccess { (newOffer, matrix) ->
            offer = newOffer
            qrMatrix = matrix
            remainingMs = (newOffer.token.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            generationError = null
        }.onFailure { err ->
            offer = null
            qrMatrix = null
            remainingMs = 0L
            generationError = err.message ?: "Не удалось сгенерировать QR-код"
        }
    }

    LaunchedEffect(selectedIp) {
        regenerateOffer(selectedIp)
    }

    LaunchedEffect(offer) {
        val current = offer ?: return@LaunchedEffect
        while (true) {
            val left = (current.token.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            remainingMs = left
            if (left == 0L) break
            delay(250L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            server.cancelActivePairingTokens()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Подключение Android-устройства",
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Отсканируйте QR-код в приложении CrossSync на телефоне (оба устройства должны быть в одной локальной сети).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )

                if (addresses.size > 1) {
                    IpSelectorRow(
                        addresses = addresses,
                        selectedIp = selectedIp,
                        onSelect = { selectedIp = it },
                    )
                }

                val currentError = generationError
                val currentOffer = offer
                val currentMatrix = qrMatrix

                if (currentError != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = currentError,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                } else if (currentOffer != null && currentMatrix != null) {
                    val isExpired = remainingMs <= 0L
                    val remainingSeconds = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(0)
                    val totalTtlMs = (currentOffer.token.expiresAtMs - currentOffer.token.issuedAtMs)
                        .coerceAtLeast(1L)
                    val progress = (remainingMs.toFloat() / totalTtlMs.toFloat()).coerceIn(0f, 1f)

                    Box(
                        modifier = Modifier
                            .size(232.dp)
                            .background(Color.White, RoundedCornerShape(12.dp))
                            .padding(10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QrBitMatrixCanvas(
                            matrix = currentMatrix,
                            modifier = Modifier.size(212.dp),
                        )

                        if (isExpired) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .background(Color.White.copy(alpha = 0.88f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "Токен истёк.\nНажмите «Обновить QR».",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }

                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp),
                        color = if (remainingSeconds <= 10) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )

                    Text(
                        text = if (isExpired) {
                            "Срок действия одноразового токена истёк"
                        } else {
                            "Токен действителен: $remainingSeconds с"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isExpired || remainingSeconds <= 10) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "Адрес хаба: ${currentOffer.qrPayload.host}:${currentOffer.qrPayload.port}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                            Text(
                                text = "ID хаба: ${currentOffer.qrPayload.serverDeviceId.take(16)}…",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val refreshed = NetworkInterfaces.getLocalIpv4Addresses()
                    addresses = refreshed
                    val ipToUse = selectedIp?.takeIf { ip -> refreshed.any { it.ip == ip } }
                        ?: refreshed.firstOrNull()?.ip
                    selectedIp = ipToUse
                    regenerateOffer(ipToUse)
                },
            ) {
                Text("Обновить QR")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IpSelectorRow(
    addresses: List<LocalIpv4Address>,
    selectedIp: String?,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "Сетевой интерфейс:",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            addresses.forEach { entry ->
                val isSelected = entry.ip == selectedIp
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                    modifier = Modifier.clickable { onSelect(entry.ip) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (entry.isVirtual) "${entry.ip} (вирт.)" else entry.ip,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QrBitMatrixCanvas(
    matrix: BitMatrix,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        drawRect(Color.White)
        val matrixWidth = matrix.width
        val matrixHeight = matrix.height
        if (matrixWidth <= 0 || matrixHeight <= 0) return@Canvas

        val cellWidth = size.width / matrixWidth
        val cellHeight = size.height / matrixHeight

        for (y in 0 until matrixHeight) {
            for (x in 0 until matrixWidth) {
                if (matrix[x, y]) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(x * cellWidth, y * cellHeight),
                        // +0.5f убирает микрощели при дробном DPI-масштабировании Windows (125% / 150%)
                        size = Size(cellWidth + 0.5f, cellHeight + 0.5f),
                    )
                }
            }
        }
    }
}

private fun encodeQrMatrix(content: String): BitMatrix {
    val hints = mapOf(
        EncodeHintType.CHARACTER_SET to "UTF-8",
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 2,
    )
    return QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 1, 1, hints)
}