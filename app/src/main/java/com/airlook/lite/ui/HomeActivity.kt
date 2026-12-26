package com.airlook.lite.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.airlook.lite.R
import com.airlook.lite.databinding.ActivityHomeBinding
import com.airlook.lite.network.BleConnectState
import com.airlook.lite.network.WifiDeviceConnector
import com.airlook.lite.protocol.BatteryStatus
import com.airlook.lite.protocol.BoardInfo
import com.airlook.lite.protocol.CameraCommandClient
import com.airlook.lite.protocol.CameraProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramSocket

class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private lateinit var connector: WifiDeviceConnector

    private var telemetryJob: Job? = null
    private var boardInfo: BoardInfo? = null
    private var firmwareVersion: Int = 0
    private var isDeviceConnected = false

    private val prefs by lazy { getSharedPreferences("airlook_lite_prefs", MODE_PRIVATE) }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (allGranted) {
            connector.startBleDiscovery()
        } else {
            Toast.makeText(this, "Bluetooth / location permission is required to discover devices automatically.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseLeft = binding.homeRoot.paddingLeft
        val baseTop = binding.homeRoot.paddingTop
        val baseRight = binding.homeRoot.paddingRight
        val baseBottom = binding.homeRoot.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.homeRoot) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(
                left = baseLeft + sys.left,
                top = baseTop + sys.top,
                right = baseRight + sys.right,
                bottom = baseBottom + sys.bottom
            )
            insets
        }

        connector = WifiDeviceConnector(this)
        setupUi()
        observeBleState()
    }

    override fun onStart() {
        super.onStart()
        connector.startMonitoringWifi()
        startTelemetryLoop()
    }

    override fun onStop() {
        super.onStop()
        telemetryJob?.cancel()
        telemetryJob = null
        connector.stopBleDiscovery()
    }

    override fun onDestroy() {
        super.onDestroy()
        connector.stopMonitoringWifi()
    }

    private fun setupUi() {
        updateTargetFooter()

        binding.btnStartPreview.setOnClickListener {
            launchCameraActivity()
        }

        binding.tvForcePreview.setOnClickListener {
            launchCameraActivity()
        }

        binding.btnBleConnect.setOnClickListener {
            if (!connector.isBluetoothEnabled()) {
                Toast.makeText(this, "Please turn on Bluetooth first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!connector.isWifiEnabled()) {
                Toast.makeText(this, "Please turn on Wi-Fi first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val missing = requiredBlePermissions().filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                connector.startBleDiscovery()
            } else {
                blePermissionLauncher.launch(missing.toTypedArray())
            }
        }

        binding.btnWifiSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            showIpSettingsDialog()
        }
    }

    private fun requiredBlePermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    private fun observeBleState() {
        lifecycleScope.launch {
            connector.bleState.collect { state ->
                when (state) {
                    BleConnectState.Idle -> {
                        binding.btnBleConnect.text = getString(R.string.btn_ble_connect)
                    }
                    BleConnectState.Scanning -> {
                        binding.btnBleConnect.text = "Scanning..."
                        binding.tvSubStatus.text = "Scanning for BLE broadcasts... Make sure the device is powered on."
                    }
                    is BleConnectState.ConnectingWifi -> {
                        binding.btnBleConnect.text = "Connecting to Wi-Fi..."
                        binding.tvSubStatus.text = "Found ${state.ssid}. Joining the hotspot..."
                    }
                    is BleConnectState.Connected -> {
                        binding.btnBleConnect.text = "Wi-Fi connected"
                        binding.tvSubStatus.text = "Connected to ${state.ssid}. Reading device status..."
                    }
                    is BleConnectState.Failed -> {
                        binding.btnBleConnect.text = getString(R.string.btn_ble_connect)
                        Toast.makeText(this@HomeActivity, state.reason, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = lifecycleScope.launch {
            var failCount = 0
            while (isActive) {
                val ip = currentTargetIp()
                val result = withContext(Dispatchers.IO) {
                    val client = CameraCommandClient(ip = ip) {
                        DatagramSocket().also { sock -> connector.activeWifiNetwork.value?.bindSocket(sock) }
                    }
                    val battery = client.getBattery()
                    if (battery != null) {
                        if (boardInfo == null) {
                            boardInfo = client.getBoardInfo()
                        }
                        if (firmwareVersion == 0) {
                            firmwareVersion = client.getRemoteVersion() ?: 0
                        }
                    }
                    battery
                }

                if (result != null) {
                    failCount = 0
                    isDeviceConnected = true
                    renderConnected(result)
                } else {
                    failCount++
                    if (failCount >= 3 || !isDeviceConnected) {
                        isDeviceConnected = false
                        boardInfo = null
                        firmwareVersion = 0
                        renderDisconnected()
                    }
                }
                delay(2000)
            }
        }
    }

    private fun renderConnected(battery: BatteryStatus) {
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.green_ok))
        binding.tvConnectionStatus.text = getString(R.string.status_connected)
        binding.tvConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.green_ok))
        binding.tvSubStatus.text = "Connected · Direct, ad-free mode"

        val ssid = connector.currentWifiSsid()
        val model = boardInfo?.model ?: boardInfo?.ssidHead ?: "AIR-look"
        binding.tvDeviceModel.text = if (ssid != null) "$model ($ssid)" else model

        binding.tvBatteryInfo.text = when {
            battery.isFull -> "Fully charged"
            battery.isCharging -> "Charging"
            battery.percent >= 0 -> {
                val mins = CameraProtocol.estimateBatteryMinutes(battery.percent, boardInfo?.model)
                "${battery.percent}% · about ${mins} min"
            }
            else -> "Online"
        }

        val verText = if (firmwareVersion > 0) " · Firmware $firmwareVersion" else ""
        binding.tvFirmwareInfo.text = "Target: ${currentTargetIp()}$verText"

        binding.btnStartPreview.isEnabled = true
        binding.btnStartPreview.alpha = 1.0f
    }

    private fun renderDisconnected() {
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.amber_warn))
        binding.tvConnectionStatus.text = getString(R.string.status_disconnected)
        binding.tvConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.amber_warn))
        if (connector.bleState.value is BleConnectState.Idle) {
            binding.tvSubStatus.text = "Turn on the device, then use Bluetooth quick connect or join the device hotspot in Wi-Fi settings."
        }
        binding.tvDeviceModel.text = connector.currentWifiSsid() ?: "— —"
        binding.tvBatteryInfo.text = "— —"
        updateTargetFooter()

        binding.btnStartPreview.isEnabled = true
        binding.btnStartPreview.alpha = 0.72f
    }

    private fun updateTargetFooter() {
        binding.tvFirmwareInfo.text =
            "Target: ${currentTargetIp()} · Protocol: UDP 50000 / 8032 / TCP 7060"
    }

    private fun currentTargetIp(): String {
        return prefs.getString("camera_ip", CameraProtocol.DEFAULT_IP) ?: CameraProtocol.DEFAULT_IP
    }

    private fun showIpSettingsDialog() {
        val input = EditText(this).apply {
            setText(currentTargetIp())
            hint = CameraProtocol.DEFAULT_IP
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Device IP & protocol diagnostics")
            .setMessage("The default device gateway is 192.168.0.10. Change it here if you use other compatible hardware:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val ip = input.text.toString().trim().ifEmpty { CameraProtocol.DEFAULT_IP }
                prefs.edit().putString("camera_ip", ip).apply()
                boardInfo = null
                firmwareVersion = 0
                updateTargetFooter()
            }
            .setNeutralButton("Reset to default") { _, _ ->
                prefs.edit().putString("camera_ip", CameraProtocol.DEFAULT_IP).apply()
                boardInfo = null
                firmwareVersion = 0
                updateTargetFooter()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchCameraActivity() {
        val intent = Intent(this, CameraActivity::class.java).apply {
            putExtra(CameraActivity.EXTRA_IP, currentTargetIp())
            putExtra(CameraActivity.EXTRA_FIRMWARE_VER, firmwareVersion)
        }
        startActivity(intent)
    }
}
