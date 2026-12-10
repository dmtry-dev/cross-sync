package ru.chuvsu.crosssync.android.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.chuvsu.crosssync.android.data.DeviceIdentityStore
import ru.chuvsu.crosssync.android.data.TrustedServerConfig
import ru.chuvsu.crosssync.android.service.SyncConnectionState

data class PermissionStatus(
    val cameraGranted: Boolean,
    val postNotificationsGranted: Boolean,
    val notificationListenerGranted: Boolean,
    val notificationListenerConnected: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatusScreen(
    deviceName: String,
    deviceId: String?,
    server: TrustedServerConfig?,
    connectionState: SyncConnectionState,
    lastRttMs: Long?,
    permissions: PermissionStatus,
    snackbarHostState: SnackbarHostState,
    onScanQrClick: () -> Unit,
    onReconnectClick: () -> Unit,
    onUnpairClick: () -> Unit,
    onSendTestNotificationClick: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    onRequestPostNotificationsPermission: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isConnected = connectionState is SyncConnectionState.Connected

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("CrossSync") },
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ConnectionCard(
                deviceName = deviceName,
                deviceId = deviceId,
                server = server,
                connectionState = connectionState,
                lastRttMs = lastRttMs,
                onScanQrClick = onScanQrClick,
                onReconnectClick = onReconnectClick,
                onUnpairClick = onUnpairClick,
            )

            TestNotificationCard(
                isConnected = isConnected,
                onSendTestNotificationClick = onSendTestNotificationClick,
            )

            PermissionsCard(
                permissions = permissions,
                onRequestCameraPermission = onRequestCameraPermission,
                onRequestPostNotificationsPermission = onRequestPostNotificationsPermission,
                onOpenNotificationListenerSettings = onOpenNotificationListenerSettings,
            )
        }
    }
}

@Composable
private fun ConnectionCard(
    deviceName: String,
    deviceId: String?,
    server: TrustedServerConfig?,
    connectionState: SyncConnectionState,
    lastRttMs: Long?,
    onScanQrClick: () -> Unit,
    onReconnectClick: () -> Unit,
    onUnpairClick: () -> Unit,
) {
    val (dotColor, statusTitle, statusDetail) = describeConnection(connectionState, lastRttMs)

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = statusTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (statusDetail.isNotEmpty()) {
                Text(
                    text = statusDetail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider()

            if (server != null) {
                Text(
                    text = "ПК: ${server.serverName.ifBlank { server.host }}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "Адрес: ${server.host}:${server.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "ID ПК: ${DeviceIdentityStore.shortDeviceId(server.serverDeviceId)}...",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "ПК ещё не привязан. Откройте CrossSync на ПК, нажмите «+ Подключить устройство» и отсканируйте QR-код.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text = buildString {
                    append("Это устройство: ")
                    append(deviceName)
                    if (deviceId != null) {
                        append(" (")
                        append(DeviceIdentityStore.shortDeviceId(deviceId))
                        append("...)")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onScanQrClick,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Сканировать QR")
                }
                if (server != null) {
                    OutlinedButton(
                        onClick = onReconnectClick,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Переподключить")
                    }
                }
            }

            if (server != null) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    TextButton(onClick = onUnpairClick) {
                        Text(
                            text = "Отвязать ПК",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TestNotificationCard(
    isConnected: Boolean,
    onSendTestNotificationClick: () -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Проверка доставки",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (isConnected) {
                    "Отправит пробное уведомление напрямую на ПК по защищённому каналу TLS 1.3 mTLS."
                } else {
                    "Подключитесь к ПК, чтобы отправить пробное уведомление."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onSendTestNotificationClick,
                enabled = isConnected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Отправить пробное уведомление")
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    permissions: PermissionStatus,
    onRequestCameraPermission: () -> Unit,
    onRequestPostNotificationsPermission: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Разрешения",
                style = MaterialTheme.typography.titleMedium,
            )

            PermissionRow(
                title = "Камера",
                description = "Сканирование QR-кода для сопряжения с ПК",
                granted = permissions.cameraGranted,
                statusText = if (permissions.cameraGranted) "Выдано" else "Требуется",
                actionLabel = "Разрешить",
                onAction = onRequestCameraPermission,
            )

            HorizontalDivider()

            PermissionRow(
                title = "Уведомления приложения",
                description = "Постоянный индикатор фонового соединения",
                granted = permissions.postNotificationsGranted,
                statusText = if (permissions.postNotificationsGranted) "Выдано" else "Требуется",
                actionLabel = "Разрешить",
                onAction = onRequestPostNotificationsPermission,
            )

            HorizontalDivider()

            PermissionRow(
                title = "Доступ к уведомлениям",
                description = "Перехват уведомлений приложений для отправки на ПК",
                granted = permissions.notificationListenerGranted,
                statusText = when {
                    permissions.notificationListenerGranted && permissions.notificationListenerConnected ->
                        "Активно"
                    permissions.notificationListenerGranted ->
                        "Выдано (ожидание)"
                    else ->
                        "Требуется"
                },
                actionLabel = "Открыть настройки",
                onAction = onOpenNotificationListenerSettings,
            )
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    granted: Boolean,
    statusText: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = if (granted) COLOR_GREEN else MaterialTheme.colorScheme.error,
            )
        }

        if (!granted) {
            OutlinedButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

private fun describeConnection(
    state: SyncConnectionState,
    lastRttMs: Long?,
): Triple<Color, String, String> = when (state) {
    SyncConnectionState.Disconnected -> Triple(
        COLOR_GRAY,
        "Отключено",
        "Фоновый сервис синхронизации остановлен.",
    )

    SyncConnectionState.Unpaired -> Triple(
        COLOR_GRAY,
        "Не сопряжено",
        "Отсканируйте QR-код на ПК для первичной привязки.",
    )

    is SyncConnectionState.Connecting -> Triple(
        COLOR_AMBER,
        "Подключение...",
        "Установка TLS 1.3 mTLS с ${state.host}:${state.port}",
    )

    is SyncConnectionState.Connected -> {
        val rttPart = lastRttMs?.let { " • Ping: $it мс" }.orEmpty()
        Triple(
            COLOR_GREEN,
            "Подключено к ${state.serverName}",
            "TLS 1.3 mTLS • ${state.host}:${state.port}$rttPart",
        )
    }

    is SyncConnectionState.Reconnecting -> {
        val delaySec = (state.nextDelayMs / 1000L).coerceAtLeast(1L)
        val reason = state.lastError?.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
        Triple(
            COLOR_AMBER,
            "Переподключение (#${state.attempt})",
            "Следующая попытка через $delaySec с$reason",
        )
    }
}

private val COLOR_GREEN = Color(0xFF2E7D32)
private val COLOR_AMBER = Color(0xFFEF6C00)
private val COLOR_GRAY = Color(0xFF757575)