package ru.chuvsu.crosssync.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.chuvsu.crosssync.core.crypto.IdentityManager
import ru.chuvsu.crosssync.core.transport.TransportDefaults
import ru.chuvsu.crosssync.desktop.db.DesktopDatabase
import ru.chuvsu.crosssync.desktop.db.StoredNotification
import ru.chuvsu.crosssync.desktop.db.TrustedDeviceRecord
import ru.chuvsu.crosssync.desktop.net.NetworkInterfaces
import ru.chuvsu.crosssync.desktop.notify.DesktopNotifier
import ru.chuvsu.crosssync.desktop.server.SyncHubServer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
private val ONLINE_COLOR = Color(0xFF1B873F)
private val OFFLINE_COLOR = Color(0xFF8C959F)

fun main() {
    val dbPath = DesktopDatabase.defaultDatabasePath()
    val dataDir = dbPath.parent
    val hostName = NetworkInterfaces.getHostDisplayName()

    val identity = IdentityManager.loadOrCreate(
        keystorePath = dataDir.resolve("identity.p12"),
        commonName = hostName,
    )
    val database = DesktopDatabase.open(dbPath)
    val errorState = MutableStateFlow<String?>(null)

    val notifier = DesktopNotifier(
        onError = { err ->
            errorState.value = "Ошибка системного уведомления: ${err.message ?: err::class.simpleName}"
        },
    )

    val server = SyncHubServer(
        identity = identity,
        database = database,
        port = TransportDefaults.DEFAULT_PORT,
        serverName = hostName,
        onNotificationReceived = { deviceName, notification ->
            notifier.notify(deviceName, notification)
        },
        onServerError = { err ->
            errorState.value = "Сетевая ошибка: ${err.message ?: err::class.simpleName}"
        },
    )

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    server.start(appScope)

    fun shutdown() {
        runCatching { server.close() }
        runCatching { notifier.close() }
        runCatching { database.close() }
        appScope.cancel()
    }

    application {
        Window(
            onCloseRequest = {
                shutdown()
                exitApplication()
            },
            title = "CrossSync — $hostName",
            state = rememberWindowState(size = DpSize(1040.dp, 680.dp)),
        ) {
            MaterialTheme {
                MainWindowContent(
                    server = server,
                    errorFlow = errorState.asStateFlow(),
                    onDismissError = { errorState.value = null },
                    onTestNotification = {
                        notifier.notifyRaw(
                            caption = "[Тест] CrossSync",
                            body = "Нативные уведомления работают. Хаб слушает порт ${server.boundPort}.",
                        )
                    },
                )
            }
        }
    }
}

@Composable
fun MainWindowContent(
    server: SyncHubServer,
    errorFlow: StateFlow<String?>,
    onDismissError: () -> Unit,
    onTestNotification: () -> Unit,
) {
    val isRunning by server.isRunning.collectAsState()
    val trustedDevices by server.trustedDevices.collectAsState()
    val onlineIds by server.onlineDeviceIds.collectAsState()
    val notifications by server.notifications.collectAsState()
    val lastError by errorFlow.collectAsState()

    var showQrDialog by remember { mutableStateOf(false) }
    var selectedDeviceFilter by remember { mutableStateOf<String?>(null) }
    var devicePendingRevoke by remember { mutableStateOf<TrustedDeviceRecord?>(null) }

    val preferredIp = remember(isRunning) { NetworkInterfaces.pickPreferredIpv4() }
    val deviceNameById = remember(trustedDevices) {
        trustedDevices.associate { it.deviceId to it.name }
    }

    // Сбрасываем фильтр, если выбранное устройство было отозвано
    val effectiveFilter = selectedDeviceFilter?.takeIf { id ->
        trustedDevices.any { it.deviceId == id }
    }
    val visibleNotifications = remember(notifications, effectiveFilter) {
        if (effectiveFilter == null) {
            notifications
        } else {
            notifications.filter { it.deviceId == effectiveFilter }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopHeaderBar(
                isRunning = isRunning,
                hostIp = preferredIp,
                port = server.boundPort.takeIf { it > 0 } ?: TransportDefaults.DEFAULT_PORT,
                onlineCount = onlineIds.size,
                totalTrusted = trustedDevices.size,
                onAddDeviceClick = { showQrDialog = true },
                onTestNotificationClick = onTestNotification,
            )

            HorizontalDivider()

            if (lastError != null) {
                ErrorBanner(
                    message = lastError!!,
                    onDismiss = onDismissError,
                )
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                DevicesSidebar(
                    devices = trustedDevices,
                    onlineIds = onlineIds,
                    selectedDeviceId = effectiveFilter,
                    onSelectDevice = { id ->
                        selectedDeviceFilter = if (selectedDeviceFilter == id) null else id
                    },
                    onRevokeClick = { devicePendingRevoke = it },
                    modifier = Modifier
                        .width(340.dp)
                        .fillMaxHeight(),
                )

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )

                NotificationsFeed(
                    notifications = visibleNotifications,
                    deviceNameById = deviceNameById,
                    activeFilterDeviceName = effectiveFilter?.let { deviceNameById[it] },
                    onClearFilter = { selectedDeviceFilter = null },
                    onClearNotifications = { server.clearNotifications(effectiveFilter) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }

            HorizontalDivider()

            FooterStatusBar(
                serverDeviceId = server.identity.deviceId,
                serverName = server.serverName,
            )
        }
    }

    if (showQrDialog) {
        QrCodeDialog(
            server = server,
            onDismiss = { showQrDialog = false },
        )
    }

    val targetToRevoke = devicePendingRevoke
    if (targetToRevoke != null) {
        AlertDialog(
            onDismissRequest = { devicePendingRevoke = null },
            title = { Text("Отозвать доступ?") },
            text = {
                Text(
                    "Устройство «${targetToRevoke.name}» будет немедленно отключено, " +
                            "удалено из доверенных, а его уведомления будут очищены. " +
                            "Для повторного подключения потребуется заново отсканировать QR-код.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        server.revokeDevice(targetToRevoke.deviceId)
                        if (selectedDeviceFilter == targetToRevoke.deviceId) {
                            selectedDeviceFilter = null
                        }
                        devicePendingRevoke = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Отозвать доступ")
                }
            },
            dismissButton = {
                TextButton(onClick = { devicePendingRevoke = null }) {
                    Text("Отмена")
                }
            },
        )
    }
}

@Composable
private fun TopHeaderBar(
    isRunning: Boolean,
    hostIp: String?,
    port: Int,
    onlineCount: Int,
    totalTrusted: Int,
    onAddDeviceClick: () -> Unit,
    onTestNotificationClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "CrossSync Hub",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (isRunning) ONLINE_COLOR else MaterialTheme.colorScheme.error),
                )
                val endpoint = if (hostIp != null) "$hostIp:$port" else "порт $port (нет LAN IP)"
                Text(
                    text = if (isRunning) {
                        "TLS 1.3 mTLS активен • $endpoint • Онлайн: $onlineCount / $totalTrusted"
                    } else {
                        "Сервер остановлен"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(onClick = onTestNotificationClick) {
                Text("Тест уведомления")
            }
            Button(onClick = onAddDeviceClick) {
                Text("+ Подключить устройство")
            }
        }
    }
}

@Composable
private fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text("Скрыть")
            }
        }
    }
}

@Composable
private fun DevicesSidebar(
    devices: List<TrustedDeviceRecord>,
    onlineIds: Set<String>,
    selectedDeviceId: String?,
    onSelectDevice: (String) -> Unit,
    onRevokeClick: (TrustedDeviceRecord) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.padding(16.dp)) {
        Text(
            text = "Доверенные устройства (${devices.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(12.dp))

        if (devices.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Нет сопряжённых устройств.\nНажмите «+ Подключить устройство» и отсканируйте QR-код на телефоне.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(devices, key = { it.deviceId }) { device ->
                    val isOnline = device.deviceId in onlineIds
                    val isSelected = device.deviceId == selectedDeviceId
                    DeviceCard(
                        device = device,
                        isOnline = isOnline,
                        isSelected = isSelected,
                        onClick = { onSelectDevice(device.deviceId) },
                        onRevokeClick = { onRevokeClick(device) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(
    device: TrustedDeviceRecord,
    isOnline: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onRevokeClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            },
        ),
        border = if (isSelected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (isOnline) ONLINE_COLOR else OFFLINE_COLOR),
                    )
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Text(
                    text = if (isOnline) "Онлайн" else "Офлайн",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isOnline) ONLINE_COLOR else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium,
                )
            }

            Text(
                text = "ID: ${device.deviceId.take(16)}…",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onRevokeClick,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("Отозвать доступ")
                }
            }
        }
    }
}

@Composable
private fun NotificationsFeed(
    notifications: List<StoredNotification>,
    deviceNameById: Map<String, String>,
    activeFilterDeviceName: String?,
    onClearFilter: () -> Unit,
    onClearNotifications: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (activeFilterDeviceName != null) {
                        "Уведомления: $activeFilterDeviceName (${notifications.size})"
                    } else {
                        "Лента уведомлений (${notifications.size})"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (activeFilterDeviceName != null) {
                    TextButton(onClick = onClearFilter) {
                        Text("Показать все")
                    }
                }
            }

            if (notifications.isNotEmpty()) {
                TextButton(onClick = onClearNotifications) {
                    Text("Очистить")
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (notifications.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Новых уведомлений пока нет.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(
                    items = notifications,
                    key = { "${it.deviceId}:${it.notificationId}" },
                ) { notification ->
                    NotificationCard(
                        notification = notification,
                        deviceName = deviceNameById[notification.deviceId] ?: notification.deviceId.take(8),
                    )
                }
            }
        }
    }
}

@Composable
private fun NotificationCard(
    notification: StoredNotification,
    deviceName: String,
) {
    val formattedTime = remember(notification.receivedAt) {
        Instant.ofEpochMilli(notification.receivedAt)
            .atZone(ZoneId.systemDefault())
            .format(TIME_FORMATTER)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            text = deviceName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = notification.appName.ifBlank { notification.packageName },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (notification.title.isNotBlank()) {
                Text(
                    text = notification.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (notification.text.isNotBlank()) {
                Text(
                    text = notification.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FooterStatusBar(
    serverDeviceId: String,
    serverName: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Узел: $serverName",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "Device ID: ${serverDeviceId.take(24)}…",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}