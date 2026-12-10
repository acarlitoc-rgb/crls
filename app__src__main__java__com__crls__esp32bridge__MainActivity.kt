package com.crls.esp32bridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), BleBridgeService.Listener {

    private companion object {
        const val REQ_PERMS = 10
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvNotifAccess: TextView
    private lateinit var tvLog: TextView
    private lateinit var etTest: EditText
    private lateinit var btnConnect: Button
    private val logBuf = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvNotifAccess = findViewById(R.id.tvNotifAccess)
        tvLog = findViewById(R.id.tvLog)
        etTest = findViewById(R.id.etTest)
        btnConnect = findViewById(R.id.btnConnect)

        btnConnect.setOnClickListener {
            if (BleBridgeService.active) disconnectBridge() else requestPermsAndConnect()
        }

        findViewById<Button>(R.id.btnNotif).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<Button>(R.id.btnSendTest).setOnClickListener {
            val t = etTest.text.toString().trim()
            if (t.isEmpty()) return@setOnClickListener
            if (!BleBridgeService.send("MSG:$t")) {
                Toast.makeText(this, "Conecte ao ESP32 primeiro", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        BleBridgeService.listener = this
        tvStatus.text = "Status BLE: ${BleBridgeService.status}"
        updateConnectButton()
        refreshNotifAccess()
    }

    override fun onPause() {
        super.onPause()
        BleBridgeService.listener = null
    }

    private fun updateConnectButton() {
        btnConnect.setText(if (BleBridgeService.active) R.string.disconnect else R.string.connect)
    }

    private fun refreshNotifAccess() {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        val on = flat?.contains(packageName) == true
        tvNotifAccess.text =
            if (on) "Acesso a notificações: ativo"
            else "Acesso a notificações: INATIVO (use o botão abaixo)"
    }

    // ------------------------------------------------------------ permissões

    private fun requestPermsAndConnect() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            need.add(Manifest.permission.BLUETOOTH_SCAN)
            need.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)

        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startBridge()
        else requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val btOk = if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        if (btOk) startBridge()
        else Toast.makeText(this, "A permissão de Bluetooth é obrigatória", Toast.LENGTH_LONG).show()
    }

    private fun startBridge() {
        val i = Intent(this, BleBridgeService::class.java).setAction(BleBridgeService.ACTION_CONNECT)
        startForegroundService(i)
        btnConnect.setText(R.string.disconnect)
    }

    private fun disconnectBridge() {
        val i = Intent(this, BleBridgeService::class.java).setAction(BleBridgeService.ACTION_DISCONNECT)
        startService(i)
        btnConnect.setText(R.string.connect)
    }

    // ------------------------------------------------------------ Listener

    override fun onStatus(status: String) {
        tvStatus.text = "Status BLE: $status"
        updateConnectButton()
    }

    override fun onLog(line: String) {
        logBuf.append(line).append('\n')
        if (logBuf.length > 1500) logBuf.delete(0, logBuf.length - 1500)
        tvLog.text = logBuf.toString()
    }
}
