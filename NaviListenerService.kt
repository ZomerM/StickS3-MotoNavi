package com.example.sticks3navi

import android.annotation.SuppressLint
import android.app.Notification
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.random.Random

@SuppressLint("MissingPermission")
class NaviListenerService : NotificationListenerService(), LocationListener {

    companion object {
        const val STICK_MAC = "70:04:1D:DA:5E:D1"
        val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        val CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
        val STATUS_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a9")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        var instance: NaviListenerService? = null
    }

    private var bluetoothGatt: BluetoothGatt? = null
    private var targetChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var currentSpeedKmh = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var currentTrafficCode = "NONE"
    private var lastTrafficFetchMs = 0L

    private var demoStepIndex = 0
    private val allManeuvers = listOf(
        "S", "SL", "SR", "L", "R",
        "HL", "HR", "FL", "FR", "UL",
        "UR", "RND_IN", "RND_OUT", "FERRY_IN", "FERRY_OUT",
        "EX_L", "EX_R", "WP", "F", "UNK"
    )
    private val demoStreets = listOf(
        "ул. Ленина", "Тверская ул.", "МКАД 42 км", "Ленинградское ш.",
        "Садовое кольцо", "Кутузовский пр-т", "пр-т Мира", "ул. Арбат",
        "СВХ Север", "ТТК Внешнее", "ш. Энтузиастов", "ул. Покровка"
    )
    private val demoDistances = listOf(
        "50 м", "120 м", "250 м", "400 м", "650 м", "1.2 км", "2.5 км", "30 м"
    )
    private val demoLimits = listOf(40, 60, 80, 90, 110)
    private val demoTraffic = listOf("NONE", "FREE", "MEDIUM", "JAM", "HARD")

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        MainActivity.currentStatus = "Служба запущена. Подключаюсь к $STICK_MAC..."
        startGpsTracking()
        connectDirectToStick()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        stopDemoMode()
        instance = null
    }

    private fun startGpsTracking() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this)
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                fetchTrafficByGps(it.latitude, it.longitude)
            }
        } catch (_: Exception) {}
    }

    override fun onLocationChanged(location: Location) {
        currentSpeedKmh = (location.speed * 3.6f).toInt()
        val now = System.currentTimeMillis()
        if (now - lastTrafficFetchMs >= 60_000L) {
            lastTrafficFetchMs = now
            fetchTrafficByGps(location.latitude, location.longitude)
        }
    }

    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    private fun getCurrentTimeFormatted(): String {
        val cal = Calendar.getInstance()
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    fun syncClockWithStick() {
        val cal = Calendar.getInstance()
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        sendToStick("CMD|TIME|$h|$m")
    }

    private fun fetchTrafficByGps(lat: Double, lon: Double) {
        networkExecutor.execute {
            try {
                val url = URL("https://yandex.ru")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }

                if (conn.responseCode == 200) {
                    val xml = conn.inputStream.bufferedReader().use { it.readText() }
                    val levelMatch = Regex("""<level>(\d+)</level>""").find(xml)
                    val level = levelMatch?.groupValues?.get(1)?.toIntOrNull()

                    currentTrafficCode = when {
                        level == null -> "NONE"
                        level <= 3 -> "FREE"
                        level <= 6 -> "MEDIUM"
                        level <= 9 -> "JAM"
                        else -> "HARD"
                    }
                } else {
                    currentTrafficCode = "NONE"
                }
                conn.disconnect()
            } catch (_: Exception) {
                currentTrafficCode = "NONE"
            }
        }
    }

    fun connectDirectToStick() {
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return
            if (!adapter.isEnabled) {
                MainActivity.currentStatus = "Включите Bluetooth на телефоне!"
                return
            }

            bluetoothGatt?.close()
            bluetoothGatt = null
            targetChar = null
            statusChar = null

            MainActivity.currentStatus = "Подключение к $STICK_MAC..."
            val device = adapter.getRemoteDevice(STICK_MAC)
            bluetoothGatt = device.connectGatt(
                this,
                true,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (e: Exception) {
            MainActivity.currentStatus = "Ошибка БТ: ${e.message}"
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                MainActivity.currentStatus = "Соединено! Поиск сервиса..."
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                MainActivity.currentStatus = "Отключено (status=$status). Ожидание стика..."
                targetChar = null
                statusChar = null
                MainActivity.stickSavedDevices = "Нет подключения"
                mainHandler.postDelayed({
                    connectDirectToStick()
                }, 2000)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val service = gatt.getService(SERVICE_UUID) ?: return
            targetChar = service.getCharacteristic(CHAR_UUID)
            statusChar = service.getCharacteristic(STATUS_CHAR_UUID)

            statusChar?.let { sChar ->
                gatt.setCharacteristicNotification(sChar, true)
                val descriptor = sChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                }
            }

            if (targetChar != null) {
                MainActivity.currentStatus = "Подключено к StickS3-Navi!"
                // Синхронизируем часы телефона со стиком и запрашиваем статус настроек
                mainHandler.postDelayed({
                    syncClockWithStick()
                }, 300)
                mainHandler.postDelayed({
                    sendToStick("CMD|GET_STATUS")
                }, 700)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == STATUS_CHAR_UUID) {
                parseStickStatus(value.toString(Charsets.UTF_8))
            }
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == STATUS_CHAR_UUID) {
                parseStickStatus(characteristic.value.toString(Charsets.UTF_8))
            }
        }
    }

    private fun parseStickStatus(raw: String) {
        val parts = raw.split("|")
        if (parts.size >= 5 && parts.get(0) == "STATUS") {
            mainHandler.post {
                MainActivity.stickSoundEnabled = (parts.get(1) == "1")
                MainActivity.stickHooliganMode = (parts.get(2) == "1")
                MainActivity.stickFirmwareVersion = parts.get(3)
                MainActivity.stickSavedDevices = parts.get(4)
            }
        }
    }
    fun setStickSound(enabled: Boolean) {
        MainActivity.stickSoundEnabled = enabled
        sendToStick(if (enabled) "CMD|SOUND|1" else "CMD|SOUND|0")
    }
    fun setStickHooligan(enabled: Boolean) {
        MainActivity.stickHooliganMode = enabled
        sendToStick(if (enabled) "CMD|HOOLIGAN|1" else "CMD|HOOLIGAN|0")
    }
    fun resetStickBluetooth() {
        MainActivity.stickSavedDevices = "Сброшено (Сопряжение...)"
        sendToStick("CMD|RESET_BT")
    }
    fun requestStickStatus() {
        syncClockWithStick()
        mainHandler.postDelayed({
            sendToStick("CMD|GET_STATUS")
        }, 250)
    }
    fun startDemoMode() {
        if (targetChar == null) {
            connectDirectToStick()
        }
        MainActivity.isDemoRunning = true
        demoStepIndex = 0
        mainHandler.removeCallbacks(demoRunnable)
        mainHandler.post(demoRunnable)
    }
    fun stopDemoMode() {
        MainActivity.isDemoRunning = false
        mainHandler.removeCallbacks(demoRunnable)
        MainActivity.currentStatus = "Демо режим остановлен"
        val timeNow = getCurrentTimeFormatted()
        sendToStick("S|-- м|0|60|Ожидание|D|NONE|$timeNow")
    }
    private val demoRunnable = object : Runnable {
        override fun run() {
            if (!MainActivity.isDemoRunning) return
            if (demoStepIndex >= allManeuvers.size * 2) {
                stopDemoMode()
                MainActivity.currentStatus = "Демо режим завершён (40/40)"
                return
            }
            val isLightTheme = demoStepIndex >= allManeuvers.size
            val maneuverIdx = demoStepIndex % allManeuvers.size
            val dir = allManeuvers[maneuverIdx]
            val themeCode = if (isLightTheme) "L" else "D"
            val themeLabel = if (isLightTheme) "Светлая" else "Тёмная"
            val limit = demoLimits.random()
            val speed = when (demoStepIndex % 4) {
                0 -> (limit - Random.nextInt(0, 15)).coerceAtLeast(0)
                1 -> limit + Random.nextInt(5, 19)
                2 -> limit + Random.nextInt(25, 45)
                else -> limit + Random.nextInt(60, 75)
            }
            val dist = demoDistances.random()
            val street = demoStreets.random()
            val traffic = demoTraffic[demoStepIndex % demoTraffic.size]
            val timeNow = getCurrentTimeFormatted()
            val payload = "$dir|$dist|$speed|$limit|$street|$themeCode|$traffic|$timeNow"
            MainActivity.currentStatus = "Демо [$themeLabel ${maneuverIdx + 1}/20]: $dir ($traffic)"
            sendToStick(payload)
            demoStepIndex++
            mainHandler.postDelayed(this, 2200L)
        }
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (MainActivity.isDemoRunning) return
        val pkg = sbn.packageName
        if (pkg != "ru.yandex.yandexmaps" && pkg != "ru.yandex.yandexnavi") return
        if (targetChar == null) {
            connectDirectToStick()
            return
        }
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
        val combined = "$title $text".lowercase()
        val dir = when {
            combined.contains("паром") && (combined.contains("съед") || combined.contains("покин")) -> "FERRY_OUT"
            combined.contains("паром") -> "FERRY_IN"
            combined.contains("съезд") && combined.contains("лев") -> "EX_L"
            combined.contains("съезд") -> "EX_R"
            (combined.contains("кругов") || combined.contains("кольц")) && combined.contains("съезд") -> "RND_OUT"
            combined.contains("кругов") || combined.contains("кольц") -> "RND_IN"
            combined.contains("разворот") && combined.contains("прав") -> "UR"
            combined.contains("разворот") -> "UL"
            combined.contains("резко налево") || combined.contains("круто налево") -> "HL"
            combined.contains("резко направо") || combined.contains("круто направо") -> "HR"
            combined.contains("развилк") && combined.contains("лев") -> "FL"
            combined.contains("развилк") && combined.contains("прав") -> "FR"
            combined.contains("левее") -> "SL"
            combined.contains("налево") -> "L"
            combined.contains("правее") -> "SR"
            combined.contains("направо") -> "R"
            combined.contains("промежуточн") || combined.contains("точка маршрута") -> "WP"
            combined.contains("финиш") || combined.contains("прибыли") || combined.contains("конечн") -> "F"
            else -> "S"
        }
        val distRegex = Regex("""\d+[.,]?\d*\s?(м|км)""")
        val dist = distRegex.find(combined)?.value ?: "-- м"
        val street = when {
            subText.isNotBlank() -> subText
            text.isNotBlank() && !text.lowercase().contains("поверните") -> text
            else -> "По маршруту"
        }
        val limitRegex = Regex("""(?:ограничение|лимит|скорость)\s*(\d{2,3})""")
        val detectedLimit = limitRegex.find(combined)?.groupValues?.get(1)?.toIntOrNull()
        val speedLimit = detectedLimit ?: when {
            street.contains("МКАД", true) || street.contains("МСД", true) || street.contains("СВХ", true) -> 100
            street.contains("ТТК", true) -> 80
            street.contains("шоссе", true) || street.contains("трасса", true) -> 90
            else -> 60
        }
        val effectiveTraffic = when {
            combined.contains("10 баллов") || combined.contains("перекрыт") -> "HARD"
            combined.contains("пробк") || combined.contains("затор") -> "JAM"
            combined.contains("затрудн") || combined.contains("плотн") -> "MEDIUM"
            else -> currentTrafficCode
        }
        val timeNow = getCurrentTimeFormatted()
        val payload = "$dir|$dist|$currentSpeedKmh|$speedLimit|$street|KEEP|$effectiveTraffic|$timeNow"
        MainActivity.currentStatus = "Отправлено: $payload"
        sendToStick(payload)
    }
    fun sendToStick(data: String) {
        val char = targetChar ?: return
        val gatt = bluetoothGatt ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                char,
                data.toByteArray(Charsets.UTF_8),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
        } else {
            @Suppress("DEPRECATION")
            char.value = data.toByteArray(Charsets.UTF_8)
            @Suppress("DEPRECATION")
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(char)
        }
    }
}