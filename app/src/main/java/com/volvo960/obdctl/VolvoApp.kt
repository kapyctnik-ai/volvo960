package com.volvo960.obdctl

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.volvo960.obdctl.data.GearEstimator
import com.volvo960.obdctl.data.Maintenance
import com.volvo960.obdctl.data.VehicleDataPoller
import com.volvo960.obdctl.prefs.AppPrefs
import com.volvo960.obdctl.record.DriveRecorder
import com.volvo960.obdctl.service.NotificationHelper
import com.volvo960.obdctl.transport.CommandLogger
import com.volvo960.obdctl.transport.ConnectionState
import com.volvo960.obdctl.transport.Elm327Transport
import com.volvo960.obdctl.ui.overlay.SpeedOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Holds the app-wide singletons. The transport and the poller must outlive any
 * single Activity — the connection keeps running with no UI on screen at all —
 * so they live here rather than in a ViewModel.
 */
class VolvoApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var logger: CommandLogger
        private set
    lateinit var transport: Elm327Transport
        private set
    lateinit var prefs: AppPrefs
        private set
    lateinit var notificationHelper: NotificationHelper
        private set
    lateinit var vehicleData: VehicleDataPoller
        private set
    /** Sound plus readings on one timeline; see [DriveRecorder]. */
    lateinit var recorder: DriveRecorder
        private set

    /** Service reminders by distance; see [Maintenance]. */
    lateinit var maintenance: Maintenance
        private set

    /** Speed over other apps while the dashboard is in the background; see [SpeedOverlay]. */
    lateinit var overlay: SpeedOverlay
        private set

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var linkUp = false

    @Volatile private var uiVisible = false
    @Volatile private var screenOn = true

    /** The dashboard came to the front, or went away. */
    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        refreshOverlay()
    }

    /** The screen turned on, or off. */
    fun setScreenOn(on: Boolean) {
        screenOn = on
        applyPowerMode()
    }

    /**
     * Shows the floating speed window exactly when the dashboard is hidden and
     * the car is (or is about to be) talking; re-run after anything that
     * changes that, including the overlay permission being granted.
     */
    fun refreshOverlay() {
        main.post {
            if (::overlay.isInitialized) overlay.setShown(prefs.overlayEnabled && !uiVisible && linkUp)
            applyPowerMode()
        }
    }

    /**
     * Everything that costs power when nobody is looking, in one place: the
     * poll cadence and, on BLE, the connection interval.
     */
    private fun applyPowerMode() {
        if (!::transport.isInitialized || !::vehicleData.isInitialized) return
        // A recording needs readings as dense as the dashboard gets, screen or
        // no screen: a squeak is only placed against speed that was measured.
        val recording = ::recorder.isInitialized && recorder.isRecording
        // The overlay is a dashboard too: while it is on a lit screen it gets
        // the same fresh numbers.
        val overlayShown = ::overlay.isInitialized && overlay.isShown
        val lowPower = !((uiVisible || overlayShown) && screenOn) && !recording
        transport.uiVisible = uiVisible
        transport.setLowPower(lowPower)
        vehicleData.lowPower = lowPower
    }

    override fun onCreate() {
        super.onCreate()
        logger = CommandLogger(this)
        transport = Elm327Transport(this, logger)
        prefs = AppPrefs(this)
        notificationHelper = NotificationHelper(this)
        transport.transportPreference = prefs.transportPreference
        transport.protocol = prefs.obdProtocol
        transport.lastWorkingLink = prefs.lastWorkingLink
        transport.onLinkWorked = { prefs.lastWorkingLink = it }
        vehicleData = VehicleDataPoller(transport, appScope, prefs, logger, GearEstimator(prefs))
        vehicleData.start()
        recorder = DriveRecorder(this, appScope, vehicleData.state)
        appScope.launch { recorder.status.collect { applyPowerMode() } }
        maintenance = Maintenance(prefs) { vehicleData.state.value.totalKm }
        appScope.launch {
            // Whole kilometres are plenty for "change the oil".
            vehicleData.state.map { it.totalKm.toInt() }.distinctUntilChanged().collect {
                maintenance.takeNewlyDue().forEach { r ->
                    notificationHelper.postReminderDue(r.id, r.title, r.dueKm.toInt())
                }
            }
        }
        overlay = SpeedOverlay(this, prefs, vehicleData.state, appScope)
        appScope.launch {
            transport.connectionState.collect {
                linkUp = it is ConnectionState.Connected || it is ConnectionState.Connecting ||
                    it is ConnectionState.Failed
                refreshOverlay()
            }
        }
    }
}
