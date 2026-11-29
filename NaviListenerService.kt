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
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan
import kotlin.random.Random

@SuppressLint("MissingPermission")
class NaviListenerService : NotificationListenerService(), LocationListener {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        val CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
        val STATUS_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a9")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        var instance: NaviListenerService? = null

        var lastLat: Double = 55.7558
        var lastLon: Double = 37.6173

        fun isDaytimeByGps(lat: Double = lastLat, lon: Double = lastLon): Boolean {
            val cal = Calendar.getInstance()
            val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
            val tzOffsetHours = cal.timeZone.getOffset(cal.timeInMillis) / 3600000.0
            val nowHours = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0

            val sunrise = calcSunTimeHours(dayOfYear, lat, lon, tzOffsetHours, isSunrise = true)
            val sunset = calcSunTimeHours(dayOfYear, lat, lon, tzOffsetHours, isSunrise = false)

            if (sunrise.isNaN() || sunset.isNaN()) {
                val month = cal.get(Calendar.MONTH)
                val isSummerNorth = (lat >= 0 && month in 3..8) || (lat < 0 && (month >= 9 || month <= 2))
                return isSummerNorth
            }
            return nowHours in sunrise..sunset
        }

        private fun calcSunTimeHours(
            dayOfYear: Int,
            lat: Double,
            lon: Double,
            tzOffset: Double,
            isSunrise: Boolean
        ): Double {
            val zenith = 90.833
            val lngHour = lon / 15.0
            val t = if (isSunrise) {
                dayOfYear + ((6.0 - lngHour) / 24.0)
            } else {
                dayOfYear + ((18.0 - lngHour) / 24.0)
            }

            val m = (0.9856 * t) - 3.289
            var l = m + (1.916 * sin(Math.toRadians(m))) + (0.020 * sin(Math.toRadians(2 * m))) + 282.634
            l = (l + 360.0) % 360.0

            var ra = Math.toDegrees(kotlin.math.atan(0.91764 * tan(Math.toRadians(l))))
            ra = (ra + 360.0) % 360.0
            val lQuadrant = floor(l / 90.0) * 90.0
            val raQuadrant = floor(ra / 90.0) * 90.0
            ra = (ra + (lQuadrant - raQuadrant)) / 15.0

            val sinDec = 0.39782 * sin(Math.toRadians(l))
            val cosDec = cos(asin(sinDec))

            val cosH = (cos(Math.toRadians(zenith)) - (sinDec * sin(Math.toRadians(lat)))) /
                    (cosDec * cos(Math.toRadians(lat)))
            if (cosH > 1.0 || cosH < -1.0) return Double.NaN

            val h = if (isSunrise) {
                (360.0 - Math.toDegrees(acos(cosH))) / 15.0
            } else {
                Math.toDegrees(acos(cosH)) / 15.0
            }

            val localMeanTime = h + ra - (0.06571 * t) - 6.622
            var utc = (localMeanTime - lngHour) % 24.0
            if (utc < 0) utc += 24.0

            var localTime = (utc + tzOffset) % 24.0
            if (localTime < 0) localTime += 24.0
            return localTime
        }
    }

    private var bluetoothGatt: BluetoothGatt? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var isScanning = false
    private var targetChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var currentSpeedKmh = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var currentTrafficCode = "FREE"
    private var lastTrafficFetchMs = 0L

    @Volatile
    private var currentStreetByGps = "По маршруту"
    private var lastGeocodeMs = 0L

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

    private val autoThemeRunnable = object : Runnable {
        override fun run() {
            applyAutoThemeIfNeeded()
            mainHandler.postDelayed(this, 30_000L)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        loadSavedPrefs()
        MainActivity.currentStatus = "Служба запущена. Поиск стика..."
        startGpsTracking()
        connectOrScanForStick()
        mainHandler.removeCallbacks(autoThemeRunnable)
        mainHandler.post(autoThemeRunnable)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        stopBleScan()
        mainHandler.removeCallbacks(autoThemeRunnable)
        stopDemoMode()
        instance = null
    }

    private fun loadSavedPrefs() {
        val prefs = getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
        MainActivity.stickThemeMode = prefs.getInt("stick_theme_mode", 1)
        MainActivity.appThemeMode = prefs.getInt("app_theme_mode", 2)
        MainActivity.stickOrientationMode = prefs.getInt("stick_orientation_mode", 0)
        MainActivity.pairedStickMac = prefs.getString("saved_stick_mac", "") ?: ""
    }

    private fun savePairedStickMac(mac: String) {
        MainActivity.pairedStickMac = mac
        getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("saved_stick_mac", mac)
            .apply()
    }

    fun forgetAndRescanStick() {
        stopBleScan()
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        targetChar = null
        statusChar = null
        savePairedStickMac("")
        MainActivity.stickSavedDevices = "Поиск нового стика..."
        startBleScan()
    }

    fun connectOrScanForStick() {
        val savedMac = MainActivity.pairedStickMac
        if (savedMac.isNotBlank()) {
            connectToMac(savedMac)
        } else {
            startBleScan()
        }
    }

    private fun startBleScan() {
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return
            if (!adapter.isEnabled) {
                MainActivity.currentStatus = "Включите Bluetooth на телефоне!"
                return
            }
            if (isScanning) return

            bleScanner = adapter.bluetoothLeScanner
            if (bleScanner == null) {
                MainActivity.currentStatus = "BLE сканер недоступен"
                return
            }

            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            isScanning = true
            MainActivity.currentStatus = "Поиск устройства StickS3-Navi..."
            bleScanner?.startScan(listOf(filter), settings, scanCallback)

            mainHandler.postDelayed({
                if (isScanning && targetChar == null) {
                    stopBleScan()
                    startBleScanByName()
                }
            }, 12_000L)
        } catch (e: Exception) {
            isScanning = false
            MainActivity.currentStatus = "Ошибка поиска БТ: ${e.message}"
        }
    }

    private fun startBleScanByName() {
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return
            if (!adapter.isEnabled || isScanning) return
            bleScanner = adapter.bluetoothLeScanner ?: return
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            isScanning = true
            MainActivity.currentStatus = "Поиск по имени StickS3-Navi..."
            bleScanner?.startScan(null, settings, scanCallback)
        } catch (_: Exception) {
            isScanning = false
        }
    }
    private fun stopBleScan() {
        if (!isScanning) return
        try {
            bleScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
        isScanning = false
    }
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = result.scanRecord?.deviceName ?: device.name ?: ""
            val hasService = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (hasService || name.contains("StickS3-Navi", ignoreCase = true)) {
                stopBleScan()
                val mac = device.address
                savePairedStickMac(mac)
                connectToMac(mac)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            MainActivity.currentStatus = "Ошибка сканирования BLE ($errorCode)"
        }
    }
    fun applyAutoThemeIfNeeded() {
        val isDay = isDaytimeByGps()
        MainActivity.isAutoDaytimeNow = isDay
        if (MainActivity.stickThemeMode == 2 && targetChar != null && !MainActivity.isDemoRunning) {
            sendToStick(if (isDay) "CMD|AUTO_THEME|L" else "CMD|AUTO_THEME|D")
        }
    }
    private fun startGpsTracking() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 5f, this)
            val lastLoc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            lastLoc?.let {
                lastLat = it.latitude
                lastLon = it.longitude
                applyAutoThemeIfNeeded()
                fetchTrafficByGps(it.latitude, it.longitude)
            }
        } catch (_: Exception) {}
    }
    override fun onLocationChanged(location: Location) {
        lastLat = location.latitude
        lastLon = location.longitude
        currentSpeedKmh = (location.speed * 3.6f).toInt()
        updateStreetByGps(location.latitude, location.longitude)
        val now = System.currentTimeMillis()
        if (now - lastTrafficFetchMs >= 60_000L) {
            lastTrafficFetchMs = now
            applyAutoThemeIfNeeded()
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
    private fun updateStreetByGps(lat: Double, lon: Double) {
        val now = System.currentTimeMillis()
        if (now - lastGeocodeMs < 15_000L) return
        lastGeocodeMs = now
        networkExecutor.execute {
            try {
                val geocoder = Geocoder(this, Locale("ru"))
                @Suppress("DEPRECATION")
                val addresses = geocoder.getFromLocation(lat, lon, 1)
                val street = addresses?.firstOrNull()?.thoroughfare
                if (!street.isNullOrBlank()) {
                    currentStreetByGps = street
                }
            } catch (_: Exception) {}
        }
    }
    private fun fetchTrafficByGps(lat: Double, lon: Double) {
        updateStreetByGps(lat, lon)
        networkExecutor.execute {
            try {
                val url = URL("yandex.ru")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                if (conn.responseCode == 200) {
                    val xml = conn.inputStream.bufferedReader().use { it.readText() }
                    val levelMatch = Regex("""(\d+)""").find(xml)
                    val level = levelMatch?.groupValues?.get(1)?.toIntOrNull()
                    currentTrafficCode = when {
                        level == null -> "FREE"
                        level <= 3 -> "FREE"
                        level <= 6 -> "MEDIUM"
                        level <= 8 -> "JAM"
                        else -> "HARD"
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}
        }
    }
    fun connectToMac(mac: String) {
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

            MainActivity.currentStatus = "Подключение к $mac..."
            val device = adapter.getRemoteDevice(mac)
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
                MainActivity.currentStatus = "Отключено (status=$status). Поиск стика..."
                targetChar = null
                statusChar = null
                MainActivity.stickSavedDevices = "Нет подключения"
                mainHandler.postDelayed({
                    connectOrScanForStick()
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
                val addr = gatt.device?.address ?: MainActivity.pairedStickMac
                MainActivity.currentStatus = "Подключено к StickS3-Navi ($addr)"
                mainHandler.postDelayed({
                    syncClockWithStick()
                }, 300)
                mainHandler.postDelayed({
                    sendToStick("CMD|GET_STATUS")
                }, 650)
                mainHandler.postDelayed({
                    applyAutoThemeIfNeeded()
                }, 1000)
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
        if (parts.size >= 5 && parts.getOrNull(0) == "STATUS") {
            mainHandler.post {
                MainActivity.stickSoundEnabled = (parts.getOrNull(1) == "1")
                MainActivity.stickHooliganMode = (parts.getOrNull(2) == "1")
                MainActivity.stickFirmwareVersion = parts.getOrNull(3) ?: "v0.13.15"
                MainActivity.stickSavedDevices = parts.getOrNull(4) ?: "Нет"

                val remoteMode = parts.getOrNull(5)?.trim()?.toIntOrNull()
                if (remoteMode != null && remoteMode in 0..2) {
                    MainActivity.stickThemeMode = remoteMode
                    getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putInt("stick_theme_mode", remoteMode)
                        .apply()
                    if (remoteMode == 2) {
                        applyAutoThemeIfNeeded()
                    }
                }

                val remoteOrient = parts.getOrNull(6)?.trim()?.toIntOrNull()
                if (remoteOrient != null && remoteOrient in 0..2) {
                    MainActivity.stickOrientationMode = remoteOrient
                    getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putInt("stick_orientation_mode", remoteOrient)
                        .apply()
                }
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

    fun setStickThemeMode(mode: Int) {
        MainActivity.stickThemeMode = mode
        getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("stick_theme_mode", mode)
            .apply()

        val isDay = isDaytimeByGps()
        MainActivity.isAutoDaytimeNow = isDay
        val autoFlag = if (isDay) "L" else "D"
        sendToStick("CMD|THEME_MODE|$mode|$autoFlag")
    }

    fun setStickOrientationMode(mode: Int) {
        MainActivity.stickOrientationMode = mode
        getSharedPreferences("moto_navi_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("stick_orientation_mode", mode)
            .apply()
        sendToStick("CMD|ORIENTATION|$mode")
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
            connectOrScanForStick()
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
        val restoreTheme = when (MainActivity.stickThemeMode) {
            0 -> "L"
            1 -> "D"
            else -> if (isDaytimeByGps()) "L" else "D"
        }
        sendToStick("S|-- м|0|60|Ожидание|$restoreTheme|NONE|$timeNow")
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

    private fun findImageViewDrawable(view: View?): Drawable? {
        if (view == null) return null
        if (view is ImageView && view.drawable != null) {
            return view.drawable
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findImageViewDrawable(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun detectManeuverFromNotificationIcon(notification: Notification): String {
        return try {
            var drawable: Drawable? = notification.getLargeIcon()?.loadDrawable(this)

            if (drawable == null) {
                val rv = notification.bigContentView ?: notification.contentView
                if (rv != null) {
                    val parent = FrameLayout(this)
                    val inflated = rv.apply(this, parent)
                    drawable = findImageViewDrawable(inflated)
                }
            }
            if (drawable == null) return "S"
            val size = 32
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, size, size, true)
            } else {
                val created = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(created)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
                created
            }
            var minX = size
            var maxX = 0
            var minY = size
            var maxY = 0
            val grid = Array(size) { BooleanArray(size) }
            var totalActive = 0
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val p = bmp.getPixel(x, y)
                    val a = Color.alpha(p)
                    val lum = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
                    if (a > 100 && lum > 140) {
                        grid[y][x] = true
                        totalActive++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (totalActive < 10 || maxX <= minX || maxY <= minY) return "S"
            val boxW = (maxX - minX + 1).toDouble()
            val boxH = (maxY - minY + 1).toDouble()
            val midX = (minX + maxX) / 2.0
            var midLeftPixels = 0
            var midRightPixels = 0
            var midCenterPixels = 0
            var bottomLeftLow = 0
            var bottomRightLow = 0
            for (y in minY..maxY) {
                val relY = (y - minY) / boxH
                for (x in minX..maxX) {
                    if (!grid[y][x]) continue
                    if (relY in 0.35..0.75) {
                        when {
                            x < midX - 1.5 -> midLeftPixels++
                            x > midX + 1.5 -> midRightPixels++
                            else -> midCenterPixels++
                        }
                    }
                    if (relY > 0.72) {
                        if (x < midX) bottomLeftLow++ else bottomRightLow++
                    }
                }
            }
            if (midLeftPixels >= 4 && midRightPixels >= 4 && midCenterPixels <= 2 && (boxW / boxH) > 0.65) {
                return if (bottomRightLow >= bottomLeftLow) "UL" else "UR"
            }
            var topSumX = 0.0
            var topCount = 0
            var botSumX = 0.0
            var botCount = 0
            for (y in minY..maxY) {
                val relY = (y - minY) / boxH
                for (x in minX..maxX) {
                    if (!grid[y][x]) continue
                    if (relY < 0.35) {
                        topSumX += x
                        topCount++
                    } else if (relY > 0.65) {
                        botSumX += x
                        botCount++
                    }
                }
            }
            if (topCount == 0 || botCount == 0) return "S"
            val dxNorm = ((topSumX / topCount) - (botSumX / botCount)) / boxW
            when {
                dxNorm >= 0.22 -> "R"
                dxNorm >= 0.08 -> "SR"
                dxNorm <= -0.22 -> "L"
                dxNorm <= -0.08 -> "SL"
                else -> "S"
            }
        } catch (_: Exception) {
            "S"
        }
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (MainActivity.isDemoRunning) return
        val pkg = sbn.packageName
        if (pkg != "ru.yandex.yandexmaps" && pkg != "ru.yandex.yandexnavi") return
        if (targetChar == null) {
            connectOrScanForStick()
            return
        }
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
        val combined = "$title $text".lowercase()
        var dir = when {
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
        if (dir == "S" && !combined.contains("прямо")) {
            dir = detectManeuverFromNotificationIcon(sbn.notification)
        }
        val distRegex = Regex("""\d+[.,]?\d*\s?(м|км)""")
        val dist = distRegex.find(combined)?.value ?: "-- м"
        val street = when {
            subText.isNotBlank() -> subText
            text.isNotBlank() && !text.lowercase().contains("поверните") && !distRegex.matches(text.trim()) -> text
            else -> currentStreetByGps
        }
        if (dir == "S" && dist == "-- м" && street == "По маршруту") {
            return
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
        val themeFlag = when (MainActivity.stickThemeMode) {
            0 -> "L"
            1 -> "D"
            else -> if (isDaytimeByGps()) "L" else "D"
        }
        val timeNow = getCurrentTimeFormatted()
        val payload = "$dir|$dist|$currentSpeedKmh|$speedLimit|$street|$themeFlag|$effectiveTraffic|$timeNow"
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