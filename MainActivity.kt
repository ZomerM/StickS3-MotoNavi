package com.example.sticks3navi

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.TextUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : ComponentActivity() {

    companion object {
        var currentStatus by mutableStateOf("Ожидание запуска службы...")
        var isDemoRunning by mutableStateOf(false)

        var stickSoundEnabled by mutableStateOf(true)
        var stickHooliganMode by mutableStateOf(true)
        var stickFirmwareVersion by mutableStateOf("v0.13.15")
        var stickSavedDevices by mutableStateOf("Ожидание данных со стика...")
        var pairedStickMac by mutableStateOf("")

        // 0 = Светлая, 1 = Тёмная, 2 = Авто
        var stickThemeMode by mutableIntStateOf(1)
        var appThemeMode by mutableIntStateOf(2)
        var isAutoDaytimeNow by mutableStateOf(true)

        // 0 = Горизонт. (кнопка снизу), 1 = Правша (кнопка справа), 2 = Левша (кнопка слева)
        var stickOrientationMode by mutableIntStateOf(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (checkNotificationListenerEnabled(this)) {
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(this, NaviListenerService::class.java)
                )
            } catch (_: Exception) {}
        }

        val prefs = getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
        stickThemeMode = prefs.getInt("stick_theme_mode", 1)
        appThemeMode = prefs.getInt("app_theme_mode", 2)
        stickOrientationMode = prefs.getInt("stick_orientation_mode", 0)
        pairedStickMac = prefs.getString("saved_stick_mac", "") ?: ""
        isAutoDaytimeNow = NaviListenerService.isDaytimeByGps()

        setContent {
            val context = LocalContext.current
            val lifecycleOwner = LocalLifecycleOwner.current

            var showServiceMenu by remember { mutableStateOf(false) }
            var hasBtAndGpsPerms by remember { mutableStateOf(checkBtAndGpsPermissions(context)) }
            var hasNotifPerm by remember { mutableStateOf(checkNotificationListenerEnabled(context)) }

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        hasBtAndGpsPerms = checkBtAndGpsPermissions(context)
                        hasNotifPerm = checkNotificationListenerEnabled(context)
                        isAutoDaytimeNow = NaviListenerService.isDaytimeByGps()
                        if (hasNotifPerm && NaviListenerService.instance == null) {
                            try {
                                NotificationListenerService.requestRebind(
                                    ComponentName(context, NaviListenerService::class.java)
                                )
                            } catch (_: Exception) {}
                        }
                        NaviListenerService.instance?.syncClockWithStick()
                        NaviListenerService.instance?.applyAutoThemeIfNeeded()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            val isAppDark = when (appThemeMode) {
                0 -> false
                1 -> true
                else -> !isAutoDaytimeNow
            }
            val colorScheme = if (isAppDark) darkColorScheme() else lightColorScheme()

            MaterialTheme(colorScheme = colorScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (showServiceMenu) {
                        BackHandler {
                            showServiceMenu = false
                        }
                        ServiceMenuScreen(
                            onBack = { showServiceMenu = false },
                            onAppThemeChanged = { newMode ->
                                appThemeMode = newMode
                                isAutoDaytimeNow = NaviListenerService.isDaytimeByGps()
                                prefs.edit().putInt("app_theme_mode", newMode).apply()
                            }
                        )
                    } else {
                        MainScreen(
                            showBtGpsButton = !hasBtAndGpsPerms,
                            showNotifButton = !hasNotifPerm,
                            onOpenSettings = {
                                NaviListenerService.instance?.requestStickStatus()
                                showServiceMenu = true
                            },
                            onRequestPermissions = {
                                val perms = mutableListOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    perms.add(Manifest.permission.BLUETOOTH_SCAN)
                                    perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                                }
                                ActivityCompat.requestPermissions(
                                    this@MainActivity,
                                    perms.toTypedArray(),
                                    101
                                )
                            },
                            onOpenNotifSettings = {
                                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            },
                            onLaunchNavigator = {
                                launchYandexNavigator(context)
                            }
                        )
                    }
                }
            }
        }
    }
}

fun checkBtAndGpsPermissions(context: Context): Boolean {
    val fineLoc = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val btScan = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED
        val btConn = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        fineLoc && btScan && btConn
    } else {
        fineLoc
    }
}

fun checkNotificationListenerEnabled(context: Context): Boolean {
    val pkgName = context.packageName
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
    if (!TextUtils.isEmpty(flat)) {
        val names = flat.split(":")
        for (name in names) {
            val cn = ComponentName.unflattenFromString(name)
            if (cn != null && TextUtils.equals(pkgName, cn.packageName)) {
                return true
            }
        }
    }
    return false
}
fun launchYandexNavigator(context: Context) {
    val pm = context.packageManager
    val naviIntent = pm.getLaunchIntentForPackage("ru.yandex.yandexnavi")
    val mapsIntent = pm.getLaunchIntentForPackage("ru.yandex.yandexmaps")
    when {
        naviIntent != null -> {
            naviIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(naviIntent)
        }
        mapsIntent != null -> {
            mapsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(mapsIntent)
        }
        else -> {
            val marketIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=ru.yandex.yandexnavi")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(marketIntent)
            } catch (_: Exception) {
                MainActivity.currentStatus = "Установите Яндекс Навигатор"
            }
        }
    }
}
@Composable
fun MainScreen(
    showBtGpsButton: Boolean,
    showNotifButton: Boolean,
    onOpenSettings: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenNotifSettings: () -> Unit,
    onLaunchNavigator: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = MainActivity.currentStatus,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center
            )

            if (showBtGpsButton) {
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedButton(
                    onClick = onRequestPermissions,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("1. Выдать права Bluetooth и GPS")
                }
            }
            if (showNotifButton) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onOpenNotifSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("2. Разрешить чтение уведомлений")
                }
            }
        }

        Button(
            onClick = onLaunchNavigator,
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(56.dp)
        ) {
            Text(
                text = "Запустить Я.Навигатор",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        FloatingActionButton(
            onClick = onOpenSettings,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 16.dp)
        ) {
            GearIcon()
        }
    }
}

@Composable
fun GearIcon() {
    val gearColor = MaterialTheme.colorScheme.onPrimaryContainer
    Canvas(modifier = Modifier.size(26.dp)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val outerR = size.minDimension * 0.44f
        val innerR = size.minDimension * 0.30f
        val holeR = size.minDimension * 0.14f
        for (i in 0 until 8) {
            val angleRad = Math.toRadians(i * 45.0)
            val start = Offset(
                center.x + (innerR * cos(angleRad)).toFloat(),
                center.y + (innerR * sin(angleRad)).toFloat()
            )
            val end = Offset(
                center.x + (outerR * cos(angleRad)).toFloat(),
                center.y + (outerR * sin(angleRad)).toFloat()
            )
            drawLine(
                color = gearColor,
                start = start,
                end = end,
                strokeWidth = 3.2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        drawCircle(
            color = gearColor,
            radius = innerR,
            center = center,
            style = Stroke(width = 3.0.dp.toPx())
        )
        drawCircle(
            color = gearColor,
            radius = holeR,
            center = center
        )
    }
}

@Composable
fun CircleBackButton(onClick: () -> Unit) {
    val strokeColor = MaterialTheme.colorScheme.onBackground
    Canvas(
        modifier = Modifier
            .size(44.dp)
            .clickable { onClick() }
            .padding(4.dp)
    ) {
        val strokeWidth = 3.2.dp.toPx()
        val radius = (size.minDimension - strokeWidth) / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        drawCircle(
            color = strokeColor,
            radius = radius,
            center = center,
            style = Stroke(width = strokeWidth)
        )
        val arrowLeft = center.x - radius * 0.45f
        val arrowRight = center.x + radius * 0.45f
        drawLine(
            color = strokeColor,
            start = Offset(arrowRight, center.y),
            end = Offset(arrowLeft, center.y),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )
        val tipSize = radius * 0.35f
        drawLine(
            color = strokeColor,
            start = Offset(arrowLeft, center.y),
            end = Offset(arrowLeft + tipSize, center.y - tipSize),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )
        drawLine(
            color = strokeColor,
            start = Offset(arrowLeft, center.y),
            end = Offset(arrowLeft + tipSize, center.y + tipSize),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )
    }
}

@Composable
fun TripleOptionSelector(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val shape = RoundedCornerShape(10.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.outline, shape)
    ) {
        options.forEachIndexed { index, label ->
            val isSelected = selectedIndex == index
            val bgColor = if (isSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
            }
            val textColor = if (isSelected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurface
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .background(bgColor)
                    .clickable { onSelect(index) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = textColor,
                    fontSize = 14.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                )
            }
        }
    }
}

@Composable
fun ServiceMenuScreen(
    onBack: () -> Unit,
    onAppThemeChanged: (Int) -> Unit
) {
    val scrollState = rememberScrollState()
    val stickThemeHint = when (MainActivity.stickThemeMode) {
        0 -> "Светлая"
        1 -> "Темная"
        else -> "Авто"
    }
    val appThemeHint = when (MainActivity.appThemeMode) {
        0 -> "Светлая"
        1 -> "Темная"
        else -> "Авто"
    }
    val orientationHint = when (MainActivity.stickOrientationMode) {
        0 -> "Горизонт."
        1 -> "Правша"
        else -> "Левша"
    }
    val savedMacText = if (MainActivity.pairedStickMac.isBlank()) "Не выбран (автопоиск)" else MainActivity.pairedStickMac

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            CircleBackButton(onClick = onBack)
            Spacer(modifier = Modifier.width(16.dp))
            Text(
                text = "Сервисное меню",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()

        // === ПЕРВЫЙ ПУНКТ: ДЕМО РЕЖИМ ===
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Text(
                text = "Отладка экрана",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    val svc = NaviListenerService.instance
                    if (svc != null) {
                        if (MainActivity.isDemoRunning) {
                            svc.stopDemoMode()
                        } else {
                            svc.startDemoMode()
                        }
                    } else {
                        MainActivity.currentStatus = "Служба не активна!"
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (MainActivity.isDemoRunning) Color(0xFFD32F2F) else MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (MainActivity.isDemoRunning) "Остановить демо режим" else "Демо режим")
            }
        }
        HorizontalDivider()

        // === БЛОК 1: ПАМЯТЬ БТ ===
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Text(
                text = "Память БТ",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Привязанный стик: $savedMacText",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Статус стика: ${MainActivity.stickSavedDevices}",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    NaviListenerService.instance?.forgetAndRescanStick()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Найти / Сменить стик")
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    NaviListenerService.instance?.resetStickBluetooth()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFD32F2F)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Сбросить память БТ на стике")
            }
        }
        HorizontalDivider()
// === БЛОК 2: ЗВУК ===
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Звук",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (MainActivity.stickSoundEnabled) "Звуковые уведомления включены" else "Без звука",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Switch(
                checked = MainActivity.stickSoundEnabled,
                onCheckedChange = { checked ->
                    NaviListenerService.instance?.setStickSound(checked)
                }
            )
        }
        HorizontalDivider()
// === БЛОК 3: ХУЛИГАН ===
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Хулиган",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (MainActivity.stickHooliganMode) "Подсветка и мигание при превышении" else "Спокойный режим спидометра",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Switch(
                checked = MainActivity.stickHooliganMode,
                onCheckedChange = { checked ->
                    NaviListenerService.instance?.setStickHooligan(checked)
                }
            )
        }
        HorizontalDivider()
// === БЛОК 4: ТЕМА НА УСТРОЙСТВЕ ===
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Тема на устройстве",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stickThemeHint,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            TripleOptionSelector(
                options = listOf("Светлая", "Тёмная", "Авто"),
                selectedIndex = MainActivity.stickThemeMode,
                onSelect = { newMode ->
                    NaviListenerService.instance?.setStickThemeMode(newMode)
                }
            )
        }
        HorizontalDivider()
// === БЛОК 5: ТЕМА В ПРИЛОЖЕНИИ ===
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Тема в приложении",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = appThemeHint,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            TripleOptionSelector(
                options = listOf("Светлая", "Тёмная", "Авто"),
                selectedIndex = MainActivity.appThemeMode,
                onSelect = { newMode ->
                    onAppThemeChanged(newMode)
                }
            )
        }
        HorizontalDivider()
// === БЛОК 6: ОРИЕНТАЦИЯ (ПЕРЕД ВЕРСИЕЙ) ===
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Ориентация",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = orientationHint,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            TripleOptionSelector(
                options = listOf("Горизонт.", "Правша", "Левша"),
                selectedIndex = MainActivity.stickOrientationMode,
                onSelect = { newOrient ->
                    NaviListenerService.instance?.setStickOrientationMode(newOrient)
                }
            )
        }
        HorizontalDivider()
// === БЛОК 7: ВЕРСИЯ (ВСЕГДА В САМОМ НИЗУ) ===
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Text(
                text = "Версия",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Прошивка стика: ${MainActivity.stickFirmwareVersion}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Приложение: v0.13.15",
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}