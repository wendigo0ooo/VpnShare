package com.wendigo0ooo.vpnshare

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var roleGroup: MaterialButtonToggleGroup
    private lateinit var shareSection: LinearLayout
    private lateinit var connectCard: View
    private lateinit var modeGroup: MaterialButtonToggleGroup
    private lateinit var toggleButton: MaterialButton
    private lateinit var statusText: TextView
    private lateinit var errorText: TextView
    private lateinit var infoText: TextView
    private lateinit var qrImage: ImageView
    private lateinit var qrHint: TextView
    private lateinit var devicesSummary: TextView
    private lateinit var trafficText: TextView
    private lateinit var devicesContainer: LinearLayout
    private lateinit var resetDevices: MaterialButton

    private lateinit var serverIpInput: EditText
    private lateinit var portInput: EditText
    private lateinit var connectButton: MaterialButton
    private lateinit var vpnStatusText: TextView

    private var lastDeviceSig = ""
    private var lastQrText: String? = null
    private var lastQrBitmap: Bitmap? = null

    private lateinit var wifiManager: WifiManager
    private var pendingStartMode: String? = null
    private var wifiReceiver: BroadcastReceiver? = null

    private var prevDown = 0L
    private var prevUp = 0L
    private var prevTime = 0L

    // Bağlan (TUN istemci) modu durumu
    private var pendingVpnHost: String? = null
    private var pendingVpnPort: Int = ShareState.SOCKS_PORT
    private var vpnLocalError: String? = null

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val host = pendingVpnHost
            pendingVpnHost = null
            if (result.resultCode == RESULT_OK && host != null) {
                startVpnClient(host, pendingVpnPort)
            } else if (host != null) {
                vpnLocalError = getString(R.string.vpn_permission_denied)
                updateVpnUi()
            }
        }

    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Android 15+ (target 35) edge-to-edge zorunlu: içerik sistem çubuklarının
        // altına girmesin diye kök görünüme inset boşluğu uygula.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootScroll)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        modeGroup = findViewById(R.id.modeGroup)
        toggleButton = findViewById(R.id.toggleButton)
        statusText = findViewById(R.id.statusText)
        errorText = findViewById(R.id.errorText)
        infoText = findViewById(R.id.infoText)
        qrImage = findViewById(R.id.qrImage)
        qrHint = findViewById(R.id.qrHint)
        devicesSummary = findViewById(R.id.devicesSummary)
        trafficText = findViewById(R.id.trafficText)
        devicesContainer = findViewById(R.id.devicesContainer)
        resetDevices = findViewById(R.id.resetDevices)

        roleGroup = findViewById(R.id.roleGroup)
        shareSection = findViewById(R.id.shareSection)
        connectCard = findViewById(R.id.connectCard)
        serverIpInput = findViewById(R.id.serverIpInput)
        portInput = findViewById(R.id.portInput)
        connectButton = findViewById(R.id.connectButton)
        vpnStatusText = findViewById(R.id.vpnStatusText)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        serverIpInput.setText(prefs.getString(KEY_VPN_HOST, ""))
        portInput.setText(prefs.getInt(KEY_VPN_PORT, ShareState.SOCKS_PORT).toString())

        roleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val connect = checkedId == R.id.roleConnect
            if (connect) {
                // Aynı anda iki rol çalışmasın: paylaşım varsa durdur.
                if (ShareState.running || ShareState.preparing) {
                    try {
                        startService(
                            Intent(this, ShareService::class.java)
                                .setAction(ShareService.ACTION_STOP)
                        )
                    } catch (_: Exception) {
                    }
                }
            } else {
                // Paylaş moduna dönerken açık TUN istemcisini kapat.
                if (VpnClientService.isRunning || VpnClientService.connecting) {
                    disconnectVpn()
                }
            }
            applyRole(connect)
        }
        val startInConnect = VpnClientService.isRunning || VpnClientService.connecting
        if (startInConnect) roleGroup.check(R.id.roleConnect)
        applyRole(startInConnect)

        connectButton.setOnClickListener { onVpnButtonClicked() }
        portInput.setOnEditorActionListener { _, _, _ ->
            onVpnButtonClicked()
            true
        }

        resetDevices.setOnClickListener {
            ClientStats.reset()
            lastDeviceSig = ""
            updateUi()
        }

        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        requestPermissions()

        toggleButton.setOnClickListener {
            if (ShareState.running || ShareState.preparing) {
                startService(
                    Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP)
                )
            } else {
                val mode = when (modeGroup.checkedButtonId) {
                    R.id.modeHotspot -> ShareState.MODE_HOTSPOT
                    R.id.modeLan -> ShareState.MODE_LAN
                    else -> ShareState.MODE_P2P
                }
                beginStart(mode)
            }
            handler.postDelayed({ updateUi() }, 400)
        }
    }

    private fun beginStart(mode: String) {
        lastDeviceSig = ""
        ShareState.error = null
        if (mode == ShareState.MODE_P2P && !wifiManager.isWifiEnabled) {
            promptEnableWifi(mode)
        } else {
            startSharing(mode)
        }
    }

    private fun startSharing(mode: String) {
        ContextCompat.startForegroundService(
            this,
            Intent(this, ShareService::class.java)
                .setAction(ShareService.ACTION_START)
                .putExtra(ShareService.EXTRA_MODE, mode)
        )
    }

    private fun promptEnableWifi(mode: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.wifi_off_title)
            .setMessage(R.string.wifi_off_message)
            .setPositiveButton(R.string.wifi_enable) { _, _ -> enableWifi(mode) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun enableWifi(mode: String) {
        pendingStartMode = mode
        if (Build.VERSION.SDK_INT >= 29) {
            // Android 10+ uygulamaya Wi-Fi'yi doğrudan açma izni vermez;
            // sistemin Wi-Fi panelini gösteririz, kullanıcı açar.
            openWifiPanel()
        } else {
            @Suppress("DEPRECATION")
            val ok = wifiManager.setWifiEnabled(true)
            if (ok) {
                registerWifiReceiver()
            } else {
                openWifiPanel()
            }
        }
    }

    private fun openWifiPanel() {
        registerWifiReceiver()
        val panel = if (Build.VERSION.SDK_INT >= 29) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        try {
            panel.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(panel)
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun registerWifiReceiver() {
        if (wifiReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (wifiManager.isWifiEnabled) {
                    unregisterWifiReceiver()
                    val mode = pendingStartMode
                    pendingStartMode = null
                    if (mode != null) {
                        startSharing(mode)
                        handler.post({ updateUi() })
                    }
                }
            }
        }
        wifiReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun unregisterWifiReceiver() {
        wifiReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        wifiReceiver = null
    }

    override fun onResume() {
        super.onResume()
        prevTime = 0L // duraklatma sonrası ilk hız hesabı bozulmasın
        updateVpnUi()
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresh)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        unregisterWifiReceiver()
        super.onDestroy()
    }

    private fun requestPermissions() {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val toRequest = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (toRequest.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, toRequest.toTypedArray(), 1)
        }
    }

    private fun updateUi() {
        val running = ShareState.running
        val preparing = ShareState.preparing

        when {
            running -> {
                statusText.text = getString(R.string.status_running)
                toggleButton.text = getString(R.string.stop)
            }
            preparing -> {
                statusText.text = getString(R.string.status_starting)
                toggleButton.text = getString(R.string.stop)
            }
            else -> {
                statusText.text = getString(R.string.status_stopped)
                toggleButton.text = getString(R.string.start)
            }
        }

        val enableModes = !running && !preparing
        for (i in 0 until modeGroup.childCount) {
            modeGroup.getChildAt(i).isEnabled = enableModes
        }

        ShareState.error?.let {
            errorText.visibility = TextView.VISIBLE
            errorText.text = it
        } ?: run {
            errorText.visibility = TextView.GONE
        }

        val sb = StringBuilder()
        val ip = ShareState.proxyIp
        ShareState.ssid?.let { sb.append(getString(R.string.label_ssid, it)).append('\n') }
        ShareState.password?.let { sb.append(getString(R.string.label_pass, it)).append('\n') }
        if (ip != null && ip != "0.0.0.0" && (ShareState.httpOk || ShareState.socksOk)) {
            sb.append('\n')
            if (ShareState.httpOk) {
                sb.append(getString(R.string.label_http, ip, ShareState.httpPort)).append('\n')
            }
            if (ShareState.socksOk) {
                sb.append(getString(R.string.label_socks, ip, ShareState.socksPort)).append('\n')
            }
        }
        infoText.text = sb.toString().trimEnd()

        val ssid = ShareState.ssid
        val pass = ShareState.password
        if (running && ssid != null && ShareState.mode != ShareState.MODE_LAN) {
            val qrText = "WIFI:T:WPA;S:${escapeWifi(ssid)};P:${escapeWifi(pass ?: "")};;"
            if (qrText != lastQrText) {
                lastQrText = qrText
                lastQrBitmap = qrBitmap(qrText, 512)
            }
            val bmp = lastQrBitmap
            if (bmp != null) {
                if (qrImage.tag !== bmp) {
                    qrImage.setImageBitmap(bmp)
                    qrImage.tag = bmp
                }
                qrImage.visibility = ImageView.VISIBLE
                qrHint.visibility = TextView.VISIBLE
            } else {
                hideQr()
            }
        } else {
            hideQr()
        }

        updateTraffic()
        renderDevices()
        updateVpnUi()
    }

    // ---------- Bağlan (TUN istemci) modu ----------

    private fun applyRole(connect: Boolean) {
        shareSection.visibility = if (connect) View.GONE else View.VISIBLE
        connectCard.visibility = if (connect) View.VISIBLE else View.GONE
    }

    private fun onVpnButtonClicked() {
        if (VpnClientService.isRunning || VpnClientService.connecting) {
            disconnectVpn()
            return
        }
        vpnLocalError = null
        val host = serverIpInput.text.toString().trim().replace(',', '.')
        val port = portInput.text.toString().trim().toIntOrNull()

        if (!isValidIpv4(host)) {
            vpnLocalError = getString(R.string.vpn_invalid_ip)
            updateVpnUi()
            return
        }
        if (port == null || port !in 1..65535) {
            vpnLocalError = getString(R.string.vpn_invalid_port)
            updateVpnUi()
            return
        }

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_VPN_HOST, host)
            .putInt(KEY_VPN_PORT, port)
            .apply()

        val prepareIntent = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            vpnLocalError = getString(R.string.vpn_prepare_unavailable)
            updateVpnUi()
            return
        }

        if (prepareIntent == null) {
            startVpnClient(host, port)
        } else {
            pendingVpnHost = host
            pendingVpnPort = port
            try {
                vpnPermissionLauncher.launch(prepareIntent)
            } catch (e: Exception) {
                pendingVpnHost = null
                vpnLocalError = getString(R.string.vpn_prepare_unavailable)
                updateVpnUi()
            }
        }
    }

    private fun startVpnClient(host: String, port: Int) {
        pendingVpnHost = null
        vpnLocalError = null
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, VpnClientService::class.java)
                    .setAction(VpnClientService.ACTION_CONNECT)
                    .putExtra(VpnClientService.EXTRA_HOST, host)
                    .putExtra(VpnClientService.EXTRA_PORT, port)
            )
        } catch (e: Exception) {
            vpnLocalError = e.message ?: getString(R.string.vpn_prepare_unavailable)
        }
        handler.postDelayed({ updateUi() }, 400)
    }

    private fun disconnectVpn() {
        vpnLocalError = null
        try {
            startService(
                Intent(this, VpnClientService::class.java)
                    .setAction(VpnClientService.ACTION_DISCONNECT)
            )
        } catch (_: Exception) {
        }
        handler.postDelayed({ updateUi() }, 300)
    }

    private fun updateVpnUi() {
        val running = VpnClientService.isRunning
        val connecting = VpnClientService.connecting
        val error = vpnLocalError ?: VpnClientService.error

        when {
            running -> {
                vpnStatusText.text = getString(R.string.vpn_connected)
                vpnStatusText.setTextColor(0xFF1B5E20.toInt())
                connectButton.text = getString(R.string.disconnect)
            }
            connecting -> {
                vpnStatusText.text = getString(R.string.connecting)
                vpnStatusText.setTextColor(0xFF6D4C41.toInt())
                connectButton.text = getString(R.string.disconnect)
            }
            else -> {
                vpnStatusText.text = if (error != null) {
                    getString(R.string.vpn_error, error)
                } else {
                    getString(R.string.vpn_disconnected)
                }
                vpnStatusText.setTextColor(
                    if (error != null) 0xFFC62828.toInt() else 0xFF555555.toInt()
                )
                connectButton.text = getString(R.string.connect)
            }
        }

        val editable = !running && !connecting
        serverIpInput.isEnabled = editable
        portInput.isEnabled = editable
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { p ->
            if (p.isEmpty() || p.length > 3) return false
            if (p.length > 1 && p[0] == '0') return false // sekizli yorumlamaya yol açmasın
            if (!p.all { it.isDigit() }) return false
            p.toInt()
        }
        if (nums.any { it !in 0..255 }) return false
        if (nums[0] == 0 || nums[0] == 255) return false
        return true
    }

    private fun updateTraffic() {
        val curDown = ClientStats.totalDown()
        val curUp = ClientStats.totalUp()
        val now = System.currentTimeMillis()
        var downSpeed = 0L
        var upSpeed = 0L
        if (prevTime > 0 && now > prevTime) {
            val dt = (now - prevTime) / 1000.0
            downSpeed = ((curDown - prevDown) / dt).toLong().coerceAtLeast(0)
            upSpeed = ((curUp - prevUp) / dt).toLong().coerceAtLeast(0)
        }
        prevDown = curDown
        prevUp = curUp
        prevTime = now

        trafficText.text = getString(
            R.string.traffic_summary,
            fmtBytes(curDown),
            fmtBytes(curUp),
            fmtBytes(downSpeed),
            fmtBytes(upSpeed)
        )
    }

    private fun hideQr() {
        qrImage.setImageDrawable(null)
        qrImage.tag = null
        qrImage.visibility = ImageView.GONE
        qrHint.visibility = TextView.GONE
    }

    private fun renderDevices() {
        val list = ClientStats.snapshot()
        // Yapısal imza: trafik sayaçları DIŞINDAKİ alanlar değişince satırları yeniden kur.
        // Aksi halde trafik akarken saniyede bir tüm satırlar yeniden şişiriliyordu.
        val sig = buildString {
            append(ClientStats.activeCount()).append('#')
            for (c in list) {
                append(c.ip)
                    .append(c.active.get()).append(c.connections.get())
                    .append(c.type).append(c.hostname)
                    .append(BlockList.isBlocked(c.ip)).append('|')
            }
        }
        if (sig != lastDeviceSig) {
            lastDeviceSig = sig
            devicesSummary.text = getString(
                R.string.devices_summary,
                ClientStats.activeCount(),
                ClientStats.totalCount()
            )
            devicesContainer.removeAllViews()

            if (list.isEmpty()) {
                val tv = TextView(this)
                tv.text = getString(R.string.devices_empty)
                tv.textSize = 13f
                devicesContainer.addView(tv)
                return
            }
            for (c in list) {
                addDeviceRow(c)
            }
            return
        }
        updateDeviceTraffic(list)
    }

    private fun deviceLabel(c: ClientInfo): String {
        val name = c.hostname ?: c.type ?: "Bilinmiyor"
        var label = getString(
            R.string.conn_info,
            c.ip,
            name,
            fmtBytes(c.down.get()),
            fmtBytes(c.up.get()),
            c.connections.get()
        )
        if (BlockList.isBlocked(c.ip)) label += getString(R.string.blocked_suffix)
        return label
    }

    private fun addDeviceRow(c: ClientInfo) {
        val row = layoutInflater.inflate(R.layout.item_device, devicesContainer, false)
        row.tag = c.ip
        val text = row.findViewById<TextView>(R.id.rowText)
        val button = row.findViewById<MaterialButton>(R.id.rowButton)

        val blocked = BlockList.isBlocked(c.ip)
        text.text = deviceLabel(c)
        text.setTextColor(
            when {
                blocked -> 0xFFB71C1C.toInt()
                c.active.get() > 0 -> 0xFF1B5E20.toInt()
                else -> 0xFF555555.toInt()
            }
        )
        button.text = getString(if (blocked) R.string.unblock else R.string.block)
        button.setOnClickListener {
            if (BlockList.isBlocked(c.ip)) {
                BlockList.unblock(c.ip)
            } else {
                BlockList.block(c.ip)
            }
            lastDeviceSig = ""
            updateUi()
        }
        devicesContainer.addView(row)
    }

    /** Satırları yeniden kurmadan yalnız trafik metnini günceller. */
    private fun updateDeviceTraffic(list: List<ClientInfo>) {
        if (devicesContainer.childCount != list.size) return
        for (i in list.indices) {
            val c = list[i]
            val row = devicesContainer.getChildAt(i)
            if (row.tag != c.ip) continue
            row.findViewById<TextView>(R.id.rowText)?.text = deviceLabel(c)
        }
    }

    private fun escapeWifi(value: String): String {
        val sb = StringBuilder()
        for (c in value) {
            if (c == '\\' || c == ';' || c == ',' || c == ':' || c == '"') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    private fun fmtBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = 1024.0
        return when {
            bytes < 1024L * 1024 -> String.format(Locale.US, "%.1f KB", bytes / kb)
            bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (kb * 1024))
            else -> String.format(Locale.US, "%.2f GB", bytes / (kb * 1024 * 1024))
        }
    }

    private fun qrBitmap(text: String, size: Int): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, size, 0, 0, size, size)
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val PREFS_NAME = "vpnshare"
        private const val KEY_VPN_HOST = "vpn_host"
        private const val KEY_VPN_PORT = "vpn_port"
    }
}
