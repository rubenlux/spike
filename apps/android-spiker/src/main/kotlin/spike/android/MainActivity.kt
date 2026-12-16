package spike.android

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import spike.transports.ble.BleDiscoveredPeer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var coordinator: SpikerHostCoordinator
    private var discoveryDialog: AlertDialog? = null
    private val discoveryJobs = mutableListOf<Job>()

    private lateinit var tvStatusPermissions: TextView
    private lateinit var tvStatusBle: TextView
    private lateinit var tvStatusWifiDirect: TextView
    private lateinit var tvStatusBinding: TextView
    private lateinit var tvStatusTrust: TextView
    private lateinit var tvStatusDataPlane: TextView
    private lateinit var tvLogOutput: TextView
    private lateinit var scrollLog: ScrollView

    private lateinit var layoutSasVerification: LinearLayout
    private lateinit var tvSasNumericCode: TextView
    private lateinit var tvSasWords: TextView
    private lateinit var btnConfirmSas: Button
    private lateinit var btnRejectSas: Button

    private lateinit var btnNodeA: Button
    private lateinit var btnNodeB: Button
    private lateinit var btnSendTest: Button
    private lateinit var btnTeardown: Button

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        coordinator.updatePermissionsState(allGranted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        initCoordinator()
        observeState()
        checkAndRequestPermissions()
    }

    private fun initViews() {
        tvStatusPermissions = findViewById(R.id.tvStatusPermissions)
        tvStatusBle = findViewById(R.id.tvStatusBle)
        tvStatusWifiDirect = findViewById(R.id.tvStatusWifiDirect)
        tvStatusBinding = findViewById(R.id.tvStatusBinding)
        tvStatusTrust = findViewById(R.id.tvStatusTrust)
        tvStatusDataPlane = findViewById(R.id.tvStatusDataPlane)
        tvLogOutput = findViewById(R.id.tvLogOutput)
        scrollLog = findViewById(R.id.scrollLog)

        layoutSasVerification = findViewById(R.id.layoutSasVerification)
        tvSasNumericCode = findViewById(R.id.tvSasNumericCode)
        tvSasWords = findViewById(R.id.tvSasWords)
        btnConfirmSas = findViewById(R.id.btnConfirmSas)
        btnRejectSas = findViewById(R.id.btnRejectSas)

        btnNodeA = findViewById(R.id.btnNodeA)
        btnNodeB = findViewById(R.id.btnNodeB)
        btnSendTest = findViewById(R.id.btnSendTest)
        btnTeardown = findViewById(R.id.btnTeardown)

        btnNodeA.setOnClickListener {
            coordinator.startNodeA()
        }

        // Long press Node A to execute in-app Self-Test (local loopback validation)
        btnNodeA.setOnLongClickListener {
            coordinator.startSelfTest()
            true
        }

        btnNodeB.setOnClickListener {
            showPeerDiscoveryDialog()
        }

        btnConfirmSas.setOnClickListener {
            coordinator.confirmSas()
        }

        btnRejectSas.setOnClickListener {
            coordinator.rejectSas()
        }

        btnSendTest.setOnClickListener {
            coordinator.sendTestMessage(1024)
        }

        btnTeardown.setOnClickListener {
            coordinator.teardown()
        }
    }

    private fun initCoordinator() {
        coordinator = SpikerHostCoordinator(applicationContext) { logLine ->
            runOnUiThread {
                val timestamp = timeFormat.format(Date())
                tvLogOutput.append("\n[$timestamp] $logLine")
                scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            coordinator.dashboardState.collectLatest { state ->
                tvStatusPermissions.text = if (state.permissionsGranted) {
                    "Permissions: GRANTED (API ${Build.VERSION.SDK_INT})"
                } else {
                    "Permissions: MISSING / REQUESTING..."
                }

                tvStatusBle.text = "BLE: ${state.bleState} (MTU: ${state.bleMtu})"
                tvStatusWifiDirect.text = "Wi-Fi Direct: ${state.wifiDirectState}"
                tvStatusBinding.text = "Cryptographic Binding: ${state.bindingState}"
                tvStatusTrust.text = "Peer Trust: ${state.peerTrustState}"

                when {
                    state.peerTrustState.startsWith("TRUSTED") -> {
                        tvStatusTrust.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.state_green))
                        layoutSasVerification.visibility = View.GONE
                    }
                    state.peerTrustState.startsWith("PENDING_VERIFICATION") -> {
                        tvStatusTrust.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.state_amber))
                        layoutSasVerification.visibility = View.VISIBLE
                        state.currentSas?.let { sas ->
                            tvSasNumericCode.text = "${sas.numericCode.take(3)} ${sas.numericCode.takeLast(3)}"
                            tvSasWords.text = sas.words.joinToString("   ")
                        }
                        btnConfirmSas.isEnabled = state.canConfirmSas
                        btnRejectSas.isEnabled = state.canConfirmSas
                    }
                    state.peerTrustState.startsWith("REJECTED") || state.peerTrustState.startsWith("BLOCKED") -> {
                        tvStatusTrust.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.state_red))
                        layoutSasVerification.visibility = View.GONE
                    }
                    else -> {
                        tvStatusTrust.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        layoutSasVerification.visibility = View.GONE
                    }
                }

                tvStatusDataPlane.text = if (state.dataPlaneActive) {
                    "Data Plane: ACTIVE | Hash: ${state.lastVerifiedHash.take(16)}... | ${state.lastThroughputInfo}"
                } else {
                    "Data Plane: INACTIVE"
                }

                btnSendTest.isEnabled = state.dataPlaneActive
                btnTeardown.isEnabled = state.activeRole != "IDLE"
            }
        }
    }

    private fun checkAndRequestPermissions() {
        val perms = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add("android.permission.NEARBY_WIFI_DEVICES")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add("android.permission.BLUETOOTH_SCAN")
            perms.add("android.permission.BLUETOOTH_CONNECT")
            perms.add("android.permission.BLUETOOTH_ADVERTISE")
        } else {
            perms.add("android.permission.BLUETOOTH")
            perms.add("android.permission.BLUETOOTH_ADMIN")
            perms.add("android.permission.ACCESS_FINE_LOCATION")
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            coordinator.updatePermissionsState(true)
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun showPeerDiscoveryDialog() {
        discoveryDialog?.dismiss()
        discoveryJobs.forEach { it.cancel() }
        discoveryJobs.clear()

        val dialogView = layoutInflater.inflate(R.layout.dialog_peer_discovery, null)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvDiscoveryStatus)
        val pbProgress = dialogView.findViewById<ProgressBar>(R.id.pbDiscoveryProgress)
        val lvPeers = dialogView.findViewById<ListView>(R.id.lvDiscoveredPeers)
        val tvEmpty = dialogView.findViewById<TextView>(R.id.tvEmptyPeers)
        val btnRescan = dialogView.findViewById<Button>(R.id.btnRescan)
        val btnManualMac = dialogView.findViewById<Button>(R.id.btnManualMac)
        val btnCancel = dialogView.findViewById<Button>(R.id.btnCancelDiscovery)

        val peerList = mutableListOf<BleDiscoveredPeer>()
        val adapter = object : ArrayAdapter<BleDiscoveredPeer>(
            this,
            R.layout.item_peer_discovery,
            peerList
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: layoutInflater.inflate(R.layout.item_peer_discovery, parent, false)
                val item = getItem(position)
                val tvName = view.findViewById<TextView>(R.id.tvPeerName)
                val tvAddress = view.findViewById<TextView>(R.id.tvPeerAddress)
                val tvRssi = view.findViewById<TextView>(R.id.tvPeerRssi)

                tvName.text = item?.name ?: "Spiker Node A"
                tvAddress.text = item?.address ?: ""
                tvRssi.text = "${item?.rssi ?: 0} dBm"
                return view
            }
        }
        lvPeers.adapter = adapter

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(true)
            .create()

        discoveryDialog = dialog

        dialog.setOnDismissListener {
            discoveryJobs.forEach { it.cancel() }
            discoveryJobs.clear()
            coordinator.stopPeerDiscovery()
        }

        // Selection guard: prevent double-clicks
        var peerSelected = false
        lvPeers.setOnItemClickListener { _, _, position, _ ->
            if (peerSelected) return@setOnItemClickListener
            peerSelected = true
            val peer = adapter.getItem(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            coordinator.selectPeerAndConnect(peer)
        }

        btnRescan.setOnClickListener {
            coordinator.startPeerDiscovery(15_000L)
        }

        btnManualMac.setOnClickListener {
            dialog.dismiss()
            showManualMacDialog()
        }

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        // Collect discovered peers
        val jobPeers = lifecycleScope.launch {
            coordinator.discoveredPeers.collectLatest { peers ->
                peerList.clear()
                peerList.addAll(peers)
                adapter.notifyDataSetChanged()
                tvEmpty.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
            }
        }
        discoveryJobs.add(jobPeers)

        // Collect discovery state
        val jobState = lifecycleScope.launch {
            coordinator.discoveryState.collectLatest { state ->
                when (state) {
                    is PeerDiscoveryState.Idle -> {
                        pbProgress.visibility = View.GONE
                        tvStatus.text = "Idle"
                    }
                    is PeerDiscoveryState.Scanning -> {
                        pbProgress.visibility = View.VISIBLE
                        tvStatus.text = "Scanning for nearby Node A..."
                    }
                    is PeerDiscoveryState.PeersFound -> {
                        pbProgress.visibility = View.VISIBLE
                        tvStatus.text = "Found ${state.peers.size} peer(s). Tap to connect:"
                    }
                    is PeerDiscoveryState.NoPeersFound -> {
                        pbProgress.visibility = View.GONE
                        tvStatus.text = "No devices found within timeout."
                    }
                    is PeerDiscoveryState.Timeout -> {
                        pbProgress.visibility = View.GONE
                        tvStatus.text = state.message
                    }
                    is PeerDiscoveryState.Error -> {
                        pbProgress.visibility = View.GONE
                        tvStatus.text = "Error: ${state.message}"
                    }
                }
            }
        }
        discoveryJobs.add(jobState)

        coordinator.startPeerDiscovery(15_000L)
        dialog.show()
    }

    private fun showManualMacDialog() {
        val input = EditText(this).apply {
            hint = "e.g. AA:BB:CC:DD:EE:FF"
            setText("AA:BB:CC:DD:EE:FF")
        }

        AlertDialog.Builder(this)
            .setTitle("Manual MAC (Debug Mode)")
            .setMessage("Directly connect to target Bluetooth MAC address:")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val address = input.text.toString().trim()
                if (address.isNotEmpty()) {
                    coordinator.startNodeB(address)
                }
            }
            .setNeutralButton("Run Local Self-Test") { _, _ ->
                coordinator.startSelfTest()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        discoveryDialog?.dismiss()
        discoveryJobs.forEach { it.cancel() }
        discoveryJobs.clear()
        coordinator.release()
    }
}
