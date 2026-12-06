package com.volvo960.obdctl.ui.dash

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Toast
import android.view.WindowManager
import android.widget.EditText
import android.widget.GridLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.volvo960.obdctl.R
import com.volvo960.obdctl.VolvoApp
import com.volvo960.obdctl.data.FuelSource
import com.volvo960.obdctl.data.SelfTest
import com.volvo960.obdctl.data.TANK_CAPACITY_L
import com.volvo960.obdctl.data.VehicleState
import com.volvo960.obdctl.databinding.ActivityDashBinding
import com.volvo960.obdctl.prefs.AppPrefs
import com.volvo960.obdctl.record.DriveRecorder
import com.volvo960.obdctl.service.ObdService
import com.volvo960.obdctl.transport.ConnectionState
import com.volvo960.obdctl.ui.console.ConsoleActivity
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The dashboard: three pieces of the real cluster up top, a grid of readings
 * under them, the hand-managed tank at the bottom. Portrait only — this is a
 * phone clipped to the windscreen, not a screen replacing the cluster.
 *
 * Controls stay off the tiles: the status line picks the dongle (long-press for
 * the raw console), and the trip tile resets on a long press.
 */
class DashActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDashBinding
    private val app: VolvoApp get() = application as VolvoApp
    private val maintenanceUi by lazy { MaintenanceUi(this, app.maintenance) }

    companion object {
        /** Set by the reminder notification: open the ТО list on arrival. */
        const val EXTRA_OPEN_MAINTENANCE = "open_maintenance"
    }

    private lateinit var tileCoolant: TileView
    private lateinit var tileRpm: TileView
    private lateinit var tileConsumption: TileView
    private lateinit var tileAverage: TileView
    private lateinit var tileAverageAll: TileView
    private lateinit var tileThrottle: TileView
    private lateinit var tileTrip: TileView
    private lateinit var tileTotal: TileView
    private lateinit var tileLoad: TileView
    private lateinit var tileIntake: TileView

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            // First launch: the connect attempt that ran before the prompt had
            // no permission to work with. Now it does.
            if (granted.values.any { it }) autoConnect()
        }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) ObdService.startRecording(this)
            else Toast.makeText(this, R.string.rec_need_mic, Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // A dashboard that blanks while driving is useless.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.dialSpeedo.mode = DialView.Mode.SPEEDO
        binding.dialTacho.mode = DialView.Mode.TACHO
        // The gear sits inside the tachometer, where a gear indicator belongs.
        binding.dialTacho.captionScale = 0.24f
        binding.dialTacho.setOnLongClickListener {
            AlertDialog.Builder(this)
                .setMessage(R.string.gears_reset_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ -> app.vehicleData.resetGears() }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            true
        }
        binding.dialClock.mode = DialView.Mode.CLOCK
        binding.dialSpeedo.setOnLongClickListener {
            val prefs = app.prefs
            prefs.overlayEnabled = !prefs.overlayEnabled
            if (prefs.overlayEnabled && !app.overlay.canShow()) {
                prefs.overlayAsked = false
                offerOverlay()
            } else {
                Toast.makeText(
                    this,
                    if (prefs.overlayEnabled) R.string.overlay_on else R.string.overlay_off,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            true
        }

        buildTiles()
        requestRuntimePermissions()

        binding.textStatus.setOnClickListener { onStatusTapped() }
        binding.textStatus.setOnLongClickListener {
            startActivity(Intent(this, ConsoleActivity::class.java))
            true
        }

        binding.buttonPlus10.setOnClickListener { app.vehicleData.addTankLiters(10.0) }
        binding.buttonPlus20.setOnClickListener { app.vehicleData.addTankLiters(20.0) }
        binding.buttonMinus5.setOnClickListener { app.vehicleData.addTankLiters(-5.0) }
        binding.buttonSetTank.setOnClickListener { askTankLiters() }

        binding.panelMaintenance.setOnClickListener { maintenanceUi.open() }
        binding.buttonRecord.setOnClickListener { toggleRecording() }
        binding.buttonMark.setOnClickListener {
            val n = app.recorder.mark()
            if (n > 0) Toast.makeText(this, getString(R.string.rec_marked, n), Toast.LENGTH_SHORT).show()
        }
        binding.buttonShareRecording.setOnClickListener { shareRecording() }

        observe()
        if (intent?.getBooleanExtra(EXTRA_OPEN_MAINTENANCE, false) == true) maintenanceUi.open()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_MAINTENANCE, false)) maintenanceUi.open()
    }

    private fun renderMaintenance() {
        binding.textMaintenanceTitle.text = maintenanceUi.title()
        binding.textMaintenance.text = maintenanceUi.summary()
        binding.textMaintenance.setTextColor(
            if (maintenanceUi.isOverdue()) Color.rgb(0xFF, 0x8A, 0x3D)
            else ContextCompat.getColor(this, R.color.text_primary),
        )
    }

    override fun onStart() {
        super.onStart()
        app.setUiVisible(true)
        offerOverlay()
        // Opening the app is the whole instruction: connect to the dongle it
        // used last. Nothing here should need a tap.
        autoConnect()
    }

    override fun onStop() {
        super.onStop()
        // Backgrounded: the link stays up, but at a fraction of the cost.
        app.setUiVisible(false)
    }

    /**
     * The floating speed window needs a permission only the settings screen can
     * grant. Explain it once; after that the driver can find it in settings.
     */
    private fun offerOverlay() {
        val prefs = app.prefs
        if (!prefs.overlayEnabled || app.overlay.canShow() || prefs.overlayAsked) return
        prefs.overlayAsked = true
        AlertDialog.Builder(this)
            .setTitle(R.string.overlay_title)
            .setMessage(R.string.overlay_explain)
            .setPositiveButton(R.string.overlay_allow) { _, _ ->
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName"),
                    ),
                )
            }
            .setNegativeButton(R.string.overlay_no) { _, _ -> prefs.overlayEnabled = false }
            .show()
    }

    private fun buildTiles() {
        val grid = binding.gridTiles
        fun tile(labelRes: Int, unit: String): TileView {
            val view = TileView(this).apply {
                label = getString(labelRes)
                this.unit = unit
            }
            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = resources.getDimensionPixelSize(R.dimen.tile_height)
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(view, params)
            return view
        }
        // Order matters: the grid fills two to a row, and the instant
        // consumption is meant to sit directly above the throttle it is
        // computed from.
        tileCoolant = tile(R.string.tile_coolant, "°C")
        tileRpm = tile(R.string.tile_rpm, getString(R.string.unit_rpm))
        tileAverage = tile(R.string.tile_average_trip, getString(R.string.unit_l100))
        tileConsumption = tile(R.string.tile_consumption, getString(R.string.unit_l100))
        tileAverageAll = tile(R.string.tile_average_all, getString(R.string.unit_l100))
        tileThrottle = tile(R.string.tile_throttle, "%")
        tileLoad = tile(R.string.tile_load, "%")
        tileIntake = tile(R.string.tile_intake, "°C")
        tileTrip = tile(R.string.tile_trip, getString(R.string.unit_km))
        tileTotal = tile(R.string.tile_total, getString(R.string.unit_km))

        tileTrip.setOnLongClickListener {
            AlertDialog.Builder(this)
                .setMessage(R.string.trip_reset_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ -> app.vehicleData.resetTrip() }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            true
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hasScanPermission(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_SCAN
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(this, needed) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        } else {
            // A LE scan below Android 12 is gated on location, not Bluetooth.
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    /**
     * Reconnects to the last dongle. Any state that is not already connected or
     * connecting counts as a reason to try — including having given up, which
     * used to leave the app sitting there doing nothing until it was told.
     */
    private fun autoConnect(force: Boolean = false) {
        val address = app.prefs.lastDeviceAddress ?: return
        val state = app.transport.connectionState.value
        // "Connecting" only counts when a loop is really running it; a state
        // left behind by a loop that died is not a reason to wait.
        val busy = state is ConnectionState.Connected ||
            (state is ConnectionState.Connecting && app.transport.isAttempting)
        if (!force && busy) return
        // Every connection this app makes that is not already running starts
        // from a clean slate. There is no state worth preserving from a link
        // that is not working, and preserving it is what left the app sitting
        // on "gave up" with a live adapter in front of it.
        ObdService.start(this, address, force = true)
        if (force) Toast.makeText(this, R.string.reconnecting, Toast.LENGTH_SHORT).show()
    }

    private fun onStatusTapped() {
        val state = app.transport.connectionState.value
        // "Disconnect" is only offered while there is something to stop: a
        // link, or a loop still trying to make one. Offering it next to "no
        // connection" was a button that could not do anything.
        val stoppable = state is ConnectionState.Connected ||
            state is ConnectionState.Connecting || state is ConnectionState.Failed
        val entries = ArrayList<Pair<String, () -> Unit>>()
        fun entry(labelRes: Int, action: () -> Unit) { entries += getString(labelRes) to action }
        entry(R.string.action_connect_now) { autoConnect(force = true) }
        entry(R.string.action_self_test) { runSelfTest() }
        entry(R.string.action_choose_device) { pickDevice() }
        entry(R.string.action_transport) { chooseTransport() }
        if (stoppable) {
            entry(R.string.action_disconnect) {
                ObdService.stop(this)
                Toast.makeText(this, R.string.disconnected_toast, Toast.LENGTH_LONG).show()
            }
        }
        entry(R.string.action_show_gears) { showLearntGears() }
        entry(R.string.action_open_console) { startActivity(Intent(this, ConsoleActivity::class.java)) }
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_title)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /**
     * Lets the radio be forced. A dual-mode dongle advertises Classic and LE
     * both, and "auto" takes Classic first because it costs less battery — but
     * on some dongles only the LE side is really wired to the ELM327.
     */
    private fun chooseTransport() {
        val values = listOf(AppPrefs.TRANSPORT_AUTO, AppPrefs.TRANSPORT_SPP, AppPrefs.TRANSPORT_BLE)
        val labels = arrayOf(
            getString(R.string.transport_auto),
            getString(R.string.transport_spp),
            getString(R.string.transport_ble),
        )
        val current = values.indexOf(app.prefs.transportPreference).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.action_transport)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                app.prefs.transportPreference = values[which]
                app.transport.transportPreference = values[which]
                dialog.dismiss()
                // The choice only takes effect on a fresh attempt.
                val address = app.prefs.lastDeviceAddress
                if (address != null) {
                    ObdService.stop(this)
                    ObdService.start(this, address)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /**
     * Ignition on, engine off — that is all this needs, and it says which half
     * is at fault instead of leaving a screen full of dashes to interpret.
     */
    private fun runSelfTest() {
        if (app.transport.connectionState.value !is ConnectionState.Connected) {
            Toast.makeText(this, R.string.console_not_connected, Toast.LENGTH_LONG).show()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.selftest_title)
            .setMessage(getString(R.string.selftest_running))
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.show()
        lifecycleScope.launch {
            val result = SelfTest(app.transport).run(app.prefs.obdProtocol)
            if (result.workingProtocol != null && result.workingProtocol != app.prefs.obdProtocol) {
                app.prefs.obdProtocol = result.workingProtocol
                app.transport.protocol = result.workingProtocol
            }
            dialog.setMessage(selfTestReport(result))
        }
    }

    private fun selfTestReport(result: SelfTest.Result): String {
        val lines = mutableListOf<String>()
        lines += if (result.adapterId != null) {
            getString(R.string.selftest_adapter_ok, result.adapterId.replace("\n", " "))
        } else {
            getString(R.string.selftest_adapter_bad)
        }
        result.voltage?.let { lines += getString(R.string.selftest_voltage, it) }
        result.protocolName?.let { lines += getString(R.string.selftest_protocol, it) }
        lines += if (result.ecuAnswered) {
            getString(R.string.selftest_ecu_ok, result.workingProtocol.orEmpty())
        } else {
            getString(R.string.selftest_ecu_bad)
        }
        result.coolantC?.let { lines += getString(R.string.selftest_coolant, it) }
        result.supportedPids?.let { lines += getString(R.string.selftest_raw, it.replace("\n", " ")) }
        return lines.joinToString("\n\n")
    }

    private fun pickDevice() {
        // Without the scan permission the picker can only ever show paired
        // devices, and a LE dongle is never among them — so ask first and say
        // why, instead of opening a dialog that cannot find anything.
        if (!hasScanPermission()) {
            requestRuntimePermissions()
            Toast.makeText(this, R.string.picker_no_scan_permission, Toast.LENGTH_LONG).show()
        }
        DevicePicker(this).show { device ->
            app.prefs.lastDeviceAddress = device.address
            ObdService.start(this, device.address)
        }
    }

    /**
     * Shows the ratios the estimator has collected and what it calls each one.
     * A wrong gear on the tachometer says nothing about why; this says which
     * ratio was measured and which gearbox ratio it was matched to.
     */
    private fun showLearntGears() {
        val lines = app.vehicleData.describeGears()
        AlertDialog.Builder(this)
            .setTitle(R.string.gears_title)
            .setMessage(if (lines.isEmpty()) getString(R.string.gears_empty) else lines.joinToString("\n"))
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.gears_forget) { _, _ -> app.vehicleData.resetGears() }
            .show()
    }

    private fun askTankLiters() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(format1(app.vehicleData.state.value.tankLiters))
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.tank_dialog_title, TANK_CAPACITY_L.toInt()))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val liters = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (liters != null) app.vehicleData.setTankLiters(liters)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun toggleRecording() {
        if (app.recorder.isRecording) {
            ObdService.stopRecording(this)
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) ObdService.startRecording(this) else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun shareRecording() {
        val zip = app.recorder.lastZip()
        if (zip == null) {
            Toast.makeText(this, R.string.rec_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", zip)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.rec_share_title))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, getString(R.string.rec_share_title)))
    }

    private fun renderRecorder(status: DriveRecorder.Status) {
        val recording = status is DriveRecorder.Status.Recording
        binding.buttonRecord.setText(if (recording) R.string.rec_stop else R.string.rec_start)
        binding.buttonMark.isEnabled = recording
        binding.textRecord.text = when (status) {
            is DriveRecorder.Status.Recording -> {
                val secs = (android.os.SystemClock.elapsedRealtime() - status.startedElapsedMs) / 1000
                getString(R.string.rec_title_running, String.format(Locale.US, "%d:%02d", secs / 60, secs % 60), status.markers)
            }
            is DriveRecorder.Status.Saved -> getString(
                R.string.rec_title_saved,
                status.zip.nameWithoutExtension,
                String.format(Locale.US, "%.1f МБ", status.zip.length() / 1_048_576.0),
            )
            is DriveRecorder.Status.Failed -> getString(R.string.rec_title_failed, status.reason)
            DriveRecorder.Status.Idle -> getString(R.string.rec_title_idle)
        }
        binding.textRecord.setTextColor(
            if (recording) Color.parseColor("#E5482F") else ContextCompat.getColor(this, R.color.text_secondary)
        )
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.recorder.status.collect { renderRecorder(it) }
                }
                launch {
                    // The running clock on the recording line.
                    while (isActive) {
                        delay(1_000)
                        val s = app.recorder.status.value
                        if (s is DriveRecorder.Status.Recording) renderRecorder(s)
                    }
                }
                launch {
                    app.vehicleData.state.collect { render(it) }
                }
                launch {
                    // Odometer moves by whole km; the list changes on edits.
                    combine(
                        app.vehicleData.state.map { it.totalKm.toInt() }.distinctUntilChanged(),
                        app.maintenance.version,
                    ) { _, _ -> }.collect { renderMaintenance() }
                }
                launch {
                    combine(
                        app.transport.connectionState,
                        app.vehicleData.state,
                        app.vehicleData.lastError,
                    ) { state, vehicle, error -> Triple(state, vehicle, error) }
                        .collect { (state, vehicle, error) -> renderStatus(state, vehicle, error) }
                }
                launch {
                    // Traffic goes on screen until a tile actually has a value,
                    // then gets out of the way.
                    combine(app.logger.recent, app.vehicleData.state) { lines, vehicle ->
                        val haveReading = vehicle.coolantTempC != null || vehicle.rpm != null ||
                            vehicle.speedKmh != null
                        if (haveReading) emptyList() else lines.takeLast(14)
                    }.collect { lines ->
                        binding.textDebugLog.text = lines.joinToString("\n")
                        binding.textDebugLog.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
                    }
                }
            }
        }
    }

    private fun render(state: VehicleState) {
        binding.dialSpeedo.setValue(state.speedKmh?.toFloat())
        binding.dialSpeedo.caption = state.speedKmh?.toString()
        binding.dialTacho.setValue(state.rpm?.toFloat())
        binding.dialTacho.caption = state.gear

        tileCoolant.value = state.coolantTempC?.toString()
        // 105 °C is where this engine stops being merely warm.
        tileCoolant.valueColor = state.coolantTempC?.let {
            if (it >= 105) Color.parseColor("#E5482F") else null
        }
        tileRpm.value = state.rpm?.toString()
        // The method is part of the reading: MAP-based figures are an estimate
        // and the status line is often busy with something else.
        val source = when (state.fuelSource) {
            FuelSource.ECU_FUEL_RATE -> getString(R.string.fuel_short_ecu)
            FuelSource.MAF -> getString(R.string.fuel_short_maf)
            FuelSource.SPEED_DENSITY -> getString(R.string.fuel_short_map)
            null -> null
        }
        tileConsumption.value = state.consumptionL100?.let { format1(it) }
        tileConsumption.unit = listOfNotNull(getString(R.string.unit_l100), source).joinToString(" · ")
        tileAverage.value = state.averageL100?.let { format1(it) }
        tileAverageAll.value = state.averageAllL100?.let { format1(it) }
        tileThrottle.value = state.throttlePercent?.toString()
        tileTrip.value = format1(state.tripKm)
        tileTotal.value = format1(state.totalKm)
        tileLoad.value = state.engineLoadPercent?.toString()
        tileIntake.value = state.intakeTempC?.toString()

        binding.textTank.text = getString(R.string.tank_value, format1(state.tankLiters), TANK_CAPACITY_L.toInt())
        binding.progressTank.progress = (state.tankLiters * 10).toInt().coerceIn(0, 800)
        binding.textRange.text = state.rangeKm?.let { getString(R.string.tank_range, it) }.orEmpty()
    }

    private fun renderStatus(state: ConnectionState, vehicle: VehicleState, error: String?) {
        val base = when (state) {
            is ConnectionState.Connected -> getString(R.string.dash_status_connected, state.deviceName)
            ConnectionState.Connecting -> getString(R.string.dash_status_connecting)
            is ConnectionState.Failed -> getString(R.string.dash_status_failed, state.reason)
            is ConnectionState.GaveUp -> getString(R.string.dash_status_gave_up, state.reason)
            ConnectionState.Disconnected -> getString(R.string.dash_status_disconnected)
        }
        // Where the fuel figure comes from decides how much to trust it, so it
        // is stated rather than hidden.
        val source = when (vehicle.fuelSource) {
            FuelSource.ECU_FUEL_RATE -> getString(R.string.fuel_source_ecu)
            FuelSource.MAF -> getString(R.string.fuel_source_maf)
            FuelSource.SPEED_DENSITY -> getString(R.string.fuel_source_map)
            null -> null
        }
        // A zero this app decided on, rather than measured, says so — with the
        // calibrated idle position, because a wrong one is the only way this
        // can fire while the pedal is down.
        val cutOff = if (vehicle.fuelCutOff) {
            getString(R.string.fuel_cut_off, vehicle.closedThrottlePercent ?: 0)
        } else {
            null
        }
        val complaint = error?.takeIf { state !is ConnectionState.Connected || vehicle.coolantTempC == null }
        binding.textStatus.text = listOfNotNull(base, source, cutOff, complaint).joinToString(" · ")
    }

    private fun format1(value: Double): String = String.format(Locale.US, "%.1f", value)
}
