package com.volvo960.obdctl.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.volvo960.obdctl.R
import com.volvo960.obdctl.VolvoApp
import com.volvo960.obdctl.transport.ConnectionState
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

/**
 * Owns the connection for as long as it is worth owning.
 *
 * The whole point of running as a foreground service is that switching away
 * from the app — or locking the screen — doesn't interrupt the link. The whole
 * point of [Elm327Transport.onGaveUp] is the opposite: once the adapter is
 * plainly not there any more, the service and the process both go away rather
 * than sit on the radio draining the battery in a parked car.
 */
@SuppressLint("MissingPermission")
@OptIn(FlowPreview::class)
class ObdService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.volvo960.obdctl.action.START"
        const val ACTION_STOP = "com.volvo960.obdctl.action.STOP"
        const val ACTION_RECORD_START = "com.volvo960.obdctl.action.RECORD_START"
        const val ACTION_RECORD_STOP = "com.volvo960.obdctl.action.RECORD_STOP"
        const val EXTRA_ADDRESS = "device_address"
        const val EXTRA_FORCE = "force"

        /**
         * @param force a user asking for a connection, which overrides
         *   everything: whatever the transport is doing is abandoned and a new
         *   attempt starts at once.
         */
        fun start(context: Context, address: String, force: Boolean = false) {
            val intent = Intent(context, ObdService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ADDRESS, address)
                putExtra(EXTRA_FORCE, force)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ObdService::class.java).apply { action = ACTION_STOP })
        }

        /**
         * Recording runs under this service, so that it survives the screen
         * going off; the microphone has to be declared as a foreground-service
         * type for that. Must be called with the dashboard in front.
         */
        fun startRecording(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ObdService::class.java).apply { action = ACTION_RECORD_START },
            )
        }

        fun stopRecording(context: Context) {
            context.startService(Intent(context, ObdService::class.java).apply { action = ACTION_RECORD_STOP })
        }
    }

    private val app: VolvoApp get() = application as VolvoApp
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false
    private var recording = false
    private var lastTitle = ""
    private var lastText = ""

    /**
     * A dark screen means nobody is reading the dashboard, whether or not the
     * activity is still technically in front — worth knowing, because it is
     * the cue to slow everything down.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> app.setScreenOn(true)
                Intent.ACTION_SCREEN_OFF -> app.setScreenOn(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        app.setScreenOn(pm?.isInteractive ?: true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown(kill = false, reason = null)
                return START_NOT_STICKY
            }
            ACTION_RECORD_START -> {
                recording = true
                goForeground(getString(R.string.notif_title_recording), getString(R.string.notif_text_recording))
                if (!app.recorder.start()) {
                    recording = false
                    refreshForeground()
                    if (!started) stopSelfIfIdle()
                }
                return START_NOT_STICKY
            }
            ACTION_RECORD_STOP -> {
                finishRecording()
                return START_NOT_STICKY
            }
            else -> {
                val address = intent?.getStringExtra(EXTRA_ADDRESS) ?: app.prefs.lastDeviceAddress
                if (address == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startConnection(address, force = intent?.getBooleanExtra(EXTRA_FORCE, false) == true)
            }
        }
        // Not sticky: a process the system killed should stay dead until the
        // user opens the app again. Restarting it behind their back is exactly
        // the battery drain this design is trying to avoid.
        return START_NOT_STICKY
    }

    private fun startConnection(address: String, force: Boolean = false) {
        goForeground(getString(R.string.notif_title_connecting), address)
        // Registered on every start, not only the first. Cleared once by a
        // manual stop, it stayed cleared, and then giving up did nothing at
        // all: the app sat on screen saying it had given up, with the service
        // still running and nothing left to run it.
        armGiveUp()
        if (started) {
            val state = app.transport.connectionState.value
            when {
                // A forced start ignores the state entirely — including
                // "connecting", which is exactly the state a stalled handshake
                // sits in, and the one that used to make the button do nothing.
                force -> {
                    app.vehicleData.hardReset()
                    resolveDevice(address)?.let { app.transport.forceReconnect(it) }
                }
                state !is ConnectionState.Connected && state !is ConnectionState.Connecting ->
                    resolveDevice(address)?.let { app.transport.connect(it) }
            }
            return
        }
        started = true

        val device = resolveDevice(address)
        if (device == null) {
            shutdown(kill = false, reason = getString(R.string.status_no_device))
            return
        }
        app.prefs.lastDeviceAddress = address
        if (force) {
            app.vehicleData.hardReset()
            app.transport.forceReconnect(device)
        } else {
            app.transport.connect(device)
        }

        lifecycleScope.launch {
            // The poller publishes several times a second; re-posting the
            // foreground notification at that rate is pure churn, and the
            // system starts dropping updates. Sample it, then only repost when
            // the words actually change.
            combine(app.transport.connectionState, app.vehicleData.state) { state, vehicle ->
                state to vehicle
            }.sample(1_500).distinctUntilChanged { old, new ->
                old.first == new.first &&
                    old.second.speedKmh == new.second.speedKmh &&
                    old.second.coolantTempC == new.second.coolantTempC
            }.collect { (state, vehicle) ->
                // The wake lock is held only while there is traffic to keep
                // alive. Holding it for the life of the service kept the CPU
                // awake through every reconnect wait and every dead link —
                // which is what flattened the battery with nothing to show.
                if (state is ConnectionState.Connected) acquireWakeLock() else releaseWakeLock()

                val title = when (state) {
                    is ConnectionState.Connected -> getString(R.string.notif_title_connected)
                    ConnectionState.Connecting -> getString(R.string.notif_title_connecting)
                    is ConnectionState.Failed -> getString(R.string.notif_title_retrying)
                    is ConnectionState.GaveUp -> getString(R.string.notif_title_giving_up)
                    ConnectionState.Disconnected -> getString(R.string.notif_title_idle)
                }
                val text = when (state) {
                    is ConnectionState.Connected -> {
                        val speed = vehicle.speedKmh
                        val coolant = vehicle.coolantTempC
                        // Blanked readings mean nothing has arrived recently;
                        // saying so beats showing a number from ten minutes ago.
                        if (speed == null && coolant == null) {
                            getString(R.string.notif_text_no_data)
                        } else {
                            getString(R.string.notif_text_live, speed ?: 0, coolant ?: 0)
                        }
                    }
                    is ConnectionState.Failed -> state.reason
                    is ConnectionState.GaveUp -> state.reason
                    else -> address
                }
                goForeground(title, text)
            }
        }
    }

    private fun armGiveUp() {
        app.transport.onGaveUp = {
            val reason = (app.transport.connectionState.value as? ConnectionState.GaveUp)?.reason
                ?: getString(R.string.status_disconnected)
            shutdown(kill = true, reason = reason)
        }
    }

    private fun resolveDevice(address: String) = try {
        (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.getRemoteDevice(address)
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun goForeground(title: String, text: String) {
        lastTitle = title
        lastText = text
        // The microphone type is only claimed while a recording runs: holding
        // it otherwise shows the mic indicator for nothing.
        var type = 0
        if (started) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (recording) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val shown = if (recording && !title.startsWith("● ")) "● $title" else title
        ServiceCompat.startForeground(
            this,
            NotificationHelper.FOREGROUND_NOTIFICATION_ID,
            app.notificationHelper.buildForegroundNotification(shown, text),
            type,
        )
    }

    private fun refreshForeground() {
        if (lastTitle.isNotEmpty()) goForeground(lastTitle.removePrefix("● "), lastText)
    }

    /** Stops the recorder (files closed and zipped off the main thread) and drops the mic type. */
    private fun finishRecording() {
        if (!recording && !app.recorder.isRecording) return
        lifecycleScope.launch(Dispatchers.IO) {
            app.recorder.stop()
            launch(Dispatchers.Main) {
                recording = false
                if (started) refreshForeground() else stopSelfIfIdle()
            }
        }
    }

    private fun stopSelfIfIdle() {
        if (started || recording) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * A partial wake lock is what keeps polling alive with the screen off; the
     * foreground service on its own does not stop the CPU from sleeping.
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "volvo960:obd").also {
            it.setReferenceCounted(false)
            wakeLock = it
        }
        lock.acquire()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    /**
     * [kill] is the user's own rule: when the adapter is gone for good, take
     * the process with it. Stopping the service alone leaves the app resident,
     * and that is what was flattening the phone overnight.
     */
    private fun shutdown(kill: Boolean, reason: String?) {
        // A recording must never be lost to a dropped adapter: if the link
        // gives up, the sound keeps going and only the readings stop.
        if (kill && app.recorder.isRecording) {
            app.notificationHelper.postShutdownAlert(reason ?: getString(R.string.status_disconnected))
            app.transport.onGaveUp = null
            app.transport.disconnect()
            started = false
            releaseWakeLock()
            refreshForeground()
            return
        }
        if (app.recorder.isRecording) {
            // A manual stop of the link leaves the recording running.
            app.transport.onGaveUp = null
            app.transport.disconnect()
            started = false
            releaseWakeLock()
            refreshForeground()
            return
        }
        if (reason != null && kill) app.notificationHelper.postShutdownAlert(reason)
        app.transport.onGaveUp = null
        app.transport.disconnect()
        // Only a shutdown for good releases the transport: release() cancels
        // its scope permanently, and a plain stop has to leave it reusable.
        if (kill) app.transport.release()
        releaseWakeLock()
        wakeLock = null
        started = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (kill) {
            // Give the notification a moment to land, then take the process
            // down — Activities included. Not on lifecycleScope: stopSelf()
            // above destroys the service, that scope dies with it, and the
            // exit never came. The process then lived on with a transport it
            // had already torn down, and no button could revive it.
            Handler(Looper.getMainLooper()).postDelayed({ exitProcess(0) }, 600)
        }
    }

    override fun onDestroy() {
        if (app.recorder.isRecording) app.recorder.stop()
        try { unregisterReceiver(screenReceiver) } catch (_: IllegalArgumentException) { }
        releaseWakeLock()
        wakeLock = null
        super.onDestroy()
    }
}
