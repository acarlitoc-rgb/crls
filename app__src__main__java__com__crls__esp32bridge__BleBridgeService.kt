package com.crls.esp32bridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Foreground Service que mantém a conexão BLE com o ESP32_Terminal e envia:
 * HORA:HH:MM, BAT:XX%, WIFI:ON|OFF e MSG:Título - Texto.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleBridgeService : Service() {

    interface Listener {
        fun onStatus(status: String)
        fun onLog(line: String)
    }

    companion object {
        const val DEVICE_NAME = "ESP32_Terminal"
        val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val RX_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")

        const val ACTION_CONNECT = "com.crls.esp32bridge.CONNECT"
        const val ACTION_DISCONNECT = "com.crls.esp32bridge.DISCONNECT"

        /** Terminador de linha após cada comando. Use "" se o seu código do ESP32 não espera \n. */
        private const val LINE_END = "\n"
        private const val MAX_MSG = 60
        private const val CHANNEL_ID = "crls_ble"

        @Volatile var instance: BleBridgeService? = null
        @Volatile var listener: Listener? = null
        @Volatile var status: String = "Desconectado"
        @Volatile var active: Boolean = false

        /** Envia MSG:<texto> (limitado a 60 caracteres, sem acentos). */
        fun sendMsg(text: String) {
            send("MSG:" + clip(text))
        }

        /** Envia um comando completo. Retorna false se não houver conexão ativa. */
        fun send(cmd: String): Boolean {
            val s = instance ?: return false
            s.main.post { s.enqueue(cmd) }
            return s.connected
        }

        private fun clip(t: String): String {
            val s = sanitize(t)
            return if (s.length > MAX_MSG) s.substring(0, MAX_MSG) else s
        }

        /** Remove acentos e caracteres que o OLED não mostra; troca quebras de linha por espaço. */
        private fun sanitize(t: String): String {
            val s = Normalizer.normalize(t, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            val b = StringBuilder()
            for (c in s) {
                when {
                    c == '\n' || c == '\r' || c == '\t' -> b.append(' ')
                    c.code in 32..126 -> b.append(c)
                    else -> b.append('?')
                }
            }
            return b.toString().trim()
        }
    }

    private val main = Handler(Looper.getMainLooper())

    private var adapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null

    private var scanning = false
    private var autoReconnect = false
    @Volatile private var connected = false
    private var lastAddress: String? = null
    private var mtu = 23

    private val queue = ArrayDeque<ByteArray>()
    private var writing = false

    private var curBat = -1
    private var curWifi = false

    private lateinit var cm: ConnectivityManager
    private var netCb: ConnectivityManager.NetworkCallback? = null

    // ------------------------------------------------------------ ciclo de vida

    override fun onCreate() {
        super.onCreate()
        instance = this
        active = true
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        curWifi = isWifiNow()
        registerEventReceivers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (intent?.action == ACTION_DISCONNECT) {
            userDisconnect()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        autoReconnect = true
        if (!connected && gatt == null && !scanning) startScan()
        return START_STICKY
    }

    override fun onDestroy() {
        autoReconnect = false
        main.removeCallbacksAndMessages(null)
        stopScanQuiet()
        closeGatt()
        unregisterEventReceivers()
        instance = null
        active = false
        setStatus("Desconectado")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Ponte ESP32", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ESP32 Terminal Bridge")
            .setContentText("Ponte Bluetooth ativa")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(1, n)
        }
    }

    // ------------------------------------------------------------ status / log

    private fun setStatus(s: String) {
        status = s
        val l = listener ?: return
        main.post { l.onStatus(s) }
    }

    private fun log(s: String) {
        val l = listener ?: return
        main.post { l.onLog(s) }
    }

    // ------------------------------------------------------------ scan

    private fun hasBtPerms(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission("android.permission.BLUETOOTH_SCAN") == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == PackageManager.PERMISSION_GRANTED
        }

    private val scanTimeout = Runnable {
        if (scanning) {
            stopScanQuiet()
            setStatus("ESP32 não encontrado")
            scheduleReconnect()
        }
    }

    private val reconnectRun = Runnable {
        if (autoReconnect && !connected && !scanning) startScan()
    }

    private fun startScan() {
        if (!hasBtPerms()) {
            setStatus("Sem permissão de Bluetooth")
            return
        }
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            setStatus("Bluetooth desligado")
            scheduleReconnect()
            return
        }
        // Reconexão rápida direto pelo endereço salvo
        lastAddress?.let { addr ->
            try {
                setStatus("Reconectando...")
                connect(ad.getRemoteDevice(addr))
                return
            } catch (_: IllegalArgumentException) {
            }
        }
        scanner = ad.bluetoothLeScanner
        val sc = scanner
        if (sc == null) {
            setStatus("Scanner BLE indisponível")
            scheduleReconnect()
            return
        }
        scanning = true
        setStatus("Buscando $DEVICE_NAME...")
        sc.startScan(scanCb)
        main.postDelayed(scanTimeout, 15000)
    }

    private fun stopScanQuiet() {
        main.removeCallbacks(scanTimeout)
        if (scanning) {
            try { scanner?.stopScan(scanCb) } catch (_: Exception) { }
        }
        scanning = false
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device
            val rec = result.scanRecord
            val name = d.name ?: rec?.deviceName
            val byName = name == DEVICE_NAME
            val byUuid = rec?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (byName || byUuid) {
                stopScanQuiet()
                connect(d)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            setStatus("Falha no scan ($errorCode)")
            scheduleReconnect()
        }
    }

    // ------------------------------------------------------------ GATT

    private fun connect(d: BluetoothDevice) {
        lastAddress = d.address
        setStatus("Conectando...")
        closeGatt()
        gatt = d.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt() {
        connected = false
        rx = null
        writing = false
        queue.clear()
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) { }
            try { it.close() } catch (_: Exception) { }
        }
        gatt = null
    }

    private fun userDisconnect() {
        autoReconnect = false
        main.removeCallbacksAndMessages(null)
        stopScanQuiet()
        closeGatt()
        setStatus("Desconectado")
    }

    private fun scheduleReconnect() {
        if (!autoReconnect) return
        main.removeCallbacks(reconnectRun)
        main.postDelayed(reconnectRun, 4000)
    }

    private val gattCb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && st == BluetoothGatt.GATT_SUCCESS) {
                main.post {
                    if (g !== gatt) return@post
                    setStatus("Negociando...")
                    if (!g.requestMtu(185)) g.discoverServices()
                }
            } else {
                main.post {
                    if (g !== gatt) return@post
                    val was = connected
                    closeGatt()
                    setStatus(if (autoReconnect) "Desconectado - tentando reconectar" else "Desconectado")
                    if (was) log("Conexão perdida")
                    scheduleReconnect()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, st: Int) {
            main.post {
                if (g !== gatt) return@post
                mtu = newMtu
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post {
                if (g !== gatt) return@post
                val c = g.getService(SERVICE_UUID)?.getCharacteristic(RX_UUID)
                if (c == null) {
                    setStatus("Serviço UART não encontrado")
                    closeGatt()
                    scheduleReconnect()
                    return@post
                }
                c.writeType =
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    else
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                rx = c
                connected = true
                setStatus("Conectado a $DEVICE_NAME")
                log("Conectado (MTU $mtu)")
                sendInitialState()
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            st: Int
        ) {
            main.post {
                queue.poll()
                writing = false
                pump()
            }
        }
    }

    // ------------------------------------------------------------ fila de escrita

    private fun enqueue(cmd: String) {
        if (!connected || rx == null) return
        val clean = if (cmd.startsWith("MSG:")) "MSG:" + clip(cmd.substring(4)) else cmd
        val all = (clean + LINE_END).toByteArray(StandardCharsets.UTF_8)
        val chunk = maxOf(20, mtu - 3)
        if (queue.size > 200) queue.clear()
        var i = 0
        while (i < all.size) {
            val len = minOf(chunk, all.size - i)
            queue.add(all.copyOfRange(i, i + len))
            i += len
        }
        log("> $clean")
        pump()
    }

    private fun pump() {
        val c = rx
        val g = gatt
        if (writing || c == null || g == null) return
        val next = queue.peek() ?: return
        c.value = next
        writing = g.writeCharacteristic(c)
        if (!writing) main.postDelayed({ pump() }, 150)
    }

    private fun nowHHmm(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    private fun sendInitialState() {
        enqueue("HORA:" + nowHHmm())
        if (curBat >= 0) enqueue("BAT:$curBat%")
        enqueue(if (curWifi) "WIFI:ON" else "WIFI:OFF")
    }

    // ------------------------------------------------------------ eventos do Android

    private val batteryRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) = handleBattery(i)
    }

    private val timeRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            enqueue("HORA:" + nowHHmm())
        }
    }

    private fun handleBattery(i: Intent?) {
        if (i == null) return
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val pct = level * 100 / scale
        if (pct != curBat) {
            curBat = pct
            enqueue("BAT:$pct%")
        }
    }

    private fun isWifiNow(): Boolean = try {
        val n = cm.activeNetwork
        val nc = if (n == null) null else cm.getNetworkCapabilities(n)
        nc?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (_: Exception) {
        false
    }

    private fun registerEventReceivers() {
        val bf = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val tf = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        val sticky: Intent?
        if (Build.VERSION.SDK_INT >= 33) {
            sticky = registerReceiver(batteryRx, bf, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(timeRx, tf, Context.RECEIVER_NOT_EXPORTED)
        } else {
            sticky = registerReceiver(batteryRx, bf)
            registerReceiver(timeRx, tf)
        }
        handleBattery(sticky)

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { curWifi = true; enqueue("WIFI:ON") }
            }

            override fun onLost(network: Network) {
                main.post { curWifi = false; enqueue("WIFI:OFF") }
            }
        }
        netCb = cb
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        try { cm.registerNetworkCallback(req, cb) } catch (_: Exception) { }
    }

    private fun unregisterEventReceivers() {
        try { unregisterReceiver(batteryRx) } catch (_: Exception) { }
        try { unregisterReceiver(timeRx) } catch (_: Exception) { }
        netCb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) { } }
    }
}
