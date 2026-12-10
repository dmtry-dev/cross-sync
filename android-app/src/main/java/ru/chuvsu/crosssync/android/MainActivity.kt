package ru.chuvsu.crosssync.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import ru.chuvsu.crosssync.android.data.DeviceIdentityStore
import ru.chuvsu.crosssync.android.data.TrustedServerStore
import ru.chuvsu.crosssync.android.service.SyncForegroundService
import ru.chuvsu.crosssync.android.service.SyncNotificationListener
import ru.chuvsu.crosssync.android.service.SyncRuntime
import ru.chuvsu.crosssync.android.ui.PermissionStatus
import ru.chuvsu.crosssync.android.ui.QrScannerScreen
import ru.chuvsu.crosssync.android.ui.StatusScreen
import ru.chuvsu.crosssync.android.ui.theme.CrossSyncTheme
import ru.chuvsu.crosssync.protocol.NotificationEvent

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val identityStore = DeviceIdentityStore.getInstance(this)
        val serverStore = TrustedServerStore.getInstance(this)
        val deviceName = identityStore.deviceDisplayName()

        setContent {
            CrossSyncTheme {
                val scope = rememberCoroutineScope()
                val lifecycleOwner = LocalLifecycleOwner.current
                val snackbarHostState = remember { SnackbarHostState() }

                var showScanner by remember { mutableStateOf(false) }
                var deviceId by remember { mutableStateOf<String?>(null) }
                var testCounter by remember { mutableIntStateOf(0) }

                val server by serverStore.serverFlow.collectAsState()
                val connectionState by SyncRuntime.connectionState.collectAsState()
                val lastRttMs by SyncRuntime.lastRttMs.collectAsState()
                val listenerConnected by SyncNotificationListener.isConnected.collectAsState()

                var cameraGranted by remember { mutableStateOf(isCameraGranted(this)) }
                var postNotificationsGranted by remember {
                    mutableStateOf(isPostNotificationsGranted(this))
                }
                var notificationListenerGranted by remember {
                    mutableStateOf(SyncNotificationListener.isPermissionGranted(this))
                }

                val cameraPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    cameraGranted = granted
                }

                val postNotificationsLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    postNotificationsGranted = granted
                }

                // Инициализируем/загружаем постоянный EC-сертификат устройства в фоне
                LaunchedEffect(Unit) {
                    deviceId = identityStore.getOrCreate().deviceId
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !postNotificationsGranted
                    ) {
                        postNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }

                // Автозапуск фонового сервиса, если ПК уже сопряжён
                LaunchedEffect(server?.serverDeviceId) {
                    if (server != null) {
                        SyncForegroundService.start(this@MainActivity)
                    }
                }

                // Обновляем статусы разрешений при возврате из системных настроек
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            cameraGranted = isCameraGranted(this@MainActivity)
                            postNotificationsGranted = isPostNotificationsGranted(this@MainActivity)
                            notificationListenerGranted =
                                SyncNotificationListener.isPermissionGranted(this@MainActivity)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                BackHandler(enabled = showScanner) {
                    showScanner = false
                }

                if (showScanner) {
                    QrScannerScreen(
                        onPaired = { pairedServer ->
                            showScanner = false
                            SyncForegroundService.reconnect(this@MainActivity)
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    "Сопряжено с ${pairedServer.serverName.ifBlank { pairedServer.host }}",
                                )
                            }
                        },
                        onCancel = { showScanner = false },
                    )
                } else {
                    StatusScreen(
                        deviceName = deviceName,
                        deviceId = deviceId,
                        server = server,
                        connectionState = connectionState,
                        lastRttMs = lastRttMs,
                        permissions = PermissionStatus(
                            cameraGranted = cameraGranted,
                            postNotificationsGranted = postNotificationsGranted,
                            notificationListenerGranted = notificationListenerGranted,
                            notificationListenerConnected = listenerConnected,
                        ),
                        snackbarHostState = snackbarHostState,
                        onScanQrClick = { showScanner = true },
                        onReconnectClick = {
                            SyncForegroundService.reconnect(this@MainActivity)
                        },
                        onUnpairClick = {
                            SyncForegroundService.stop(this@MainActivity)
                            serverStore.clear()
                            scope.launch {
                                snackbarHostState.showSnackbar("Сопряжение с ПК сброшено")
                            }
                        },
                        onSendTestNotificationClick = {
                            testCounter += 1
                            val event = NotificationEvent.newBuilder()
                                .setNotificationId(TEST_NOTIFICATION_ID_BASE + testCounter)
                                .setPackageName(packageName)
                                .setAppName("CrossSync")
                                .setTitle("Пробное уведомление #$testCounter")
                                .setText("Связь с $deviceName по TLS 1.3 mTLS работает")
                                .setIsRemoved(false)
                                .build()

                            val queued = SyncRuntime.enqueueNotification(event)
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    if (queued) {
                                        "Пробное уведомление #$testCounter отправлено на ПК"
                                    } else {
                                        "Не удалось поставить уведомление в очередь"
                                    },
                                )
                            }
                        },
                        onRequestCameraPermission = {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onRequestPostNotificationsPermission = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                postNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        onOpenNotificationListenerSettings = {
                            openNotificationListenerSettings()
                        },
                    )
                }
            }
        }
    }

    private fun openNotificationListenerSettings() {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        runCatching {
            startActivity(intent)
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    companion object {
        private const val TEST_NOTIFICATION_ID_BASE = 900_000

        private fun isCameraGranted(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED
        }

        private fun isPostNotificationsGranted(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }
    }
}