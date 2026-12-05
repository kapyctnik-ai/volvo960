package com.volvo960.obdctl.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import com.volvo960.obdctl.data.VehicleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Records what the car sounds like next to what the car says it is doing.
 *
 * A squeak on its own says little. A squeak whose pitch climbs with road speed
 * and ignores the engine is something turning with a wheel; one that follows
 * the revs in neutral is on the engine. Telling those apart needs the sound and
 * the readings on one clock, so both are timed against the microphone's own
 * frame counter rather than against when the code happened to get round to
 * writing them.
 *
 * One recording is a folder: `audio.wav` (16-bit mono PCM, as raw as the phone
 * will give it — no gain control, no noise suppression, which would eat exactly
 * the noises being looked for), `telemetry.csv` (every reading, with its time on
 * the audio's timeline), `sync.csv` (frame/clock pairs, for correcting drift
 * afterwards) and `meta.json`. On stop the folder is zipped for sending.
 */
class DriveRecorder(
    private val context: Context,
    private val scope: CoroutineScope,
    private val vehicle: StateFlow<VehicleState>,
) {

    sealed class Status {
        data object Idle : Status()
        data class Recording(val folder: File, val startedElapsedMs: Long, val markers: Int) : Status()
        data class Saved(val zip: File) : Status()
        data class Failed(val reason: String) : Status()
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    val isRecording: Boolean get() = _status.value is Status.Recording

    @Volatile private var audioJob: Job? = null
    @Volatile private var telemetryJob: Job? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var telemetryOut: java.io.Writer? = null
    @Volatile private var syncOut: java.io.Writer? = null

    /**
     * System.nanoTime() at which audio frame 0 was captured. Until the recorder
     * reports a timestamp it is the moment recording started, which is off by
     * the input latency only.
     */
    @Volatile private var frameZeroNanos: Long = 0L
    @Volatile private var markerCount = 0
    private val writeLock = Any()

    private var source = "?"

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (isRecording) return true
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings")
        val folder = File(root, stamp).apply { mkdirs() }

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            _status.value = Status.Failed("микрофон не даёт формат $SAMPLE_RATE Гц")
            return false
        }
        val bufBytes = maxOf(minBuf * 4, SAMPLE_RATE / 5 * 2)
        val rec = openRecord(bufBytes) ?: run {
            _status.value = Status.Failed("микрофон занят или нет разрешения")
            return false
        }
        record = rec

        val wav = File(folder, "audio.wav")
        val telemetry = File(folder, "telemetry.csv").bufferedWriter()
        val sync = File(folder, "sync.csv").bufferedWriter()
        telemetry.write(TELEMETRY_HEADER)
        telemetry.newLine()
        sync.write("frame,nanotime")
        sync.newLine()
        telemetryOut = telemetry
        syncOut = sync
        markerCount = 0

        try {
            rec.startRecording()
        } catch (e: Exception) {
            rec.release()
            record = null
            _status.value = Status.Failed("запись не началась: ${e.message}")
            return false
        }
        val startNanos = System.nanoTime()
        frameZeroNanos = startNanos
        writeMeta(folder, stamp, startNanos)
        _status.value = Status.Recording(folder, SystemClock.elapsedRealtime(), 0)

        audioJob = scope.launch(Dispatchers.IO) { pumpAudio(rec, wav, bufBytes) }
        telemetryJob = scope.launch(Dispatchers.Default) {
            vehicle.collect { state -> writeTelemetry(state, marker = null) }
        }
        return true
    }

    /** Puts a numbered mark on the timeline: "the noise is happening now". */
    fun mark(): Int {
        if (!isRecording) return 0
        markerCount += 1
        writeTelemetry(vehicle.value, marker = markerCount)
        (_status.value as? Status.Recording)?.let { _status.value = it.copy(markers = markerCount) }
        return markerCount
    }

    /** Stops, closes the files and zips the folder. Blocking: call off the main thread. */
    fun stop(): File? {
        val current = _status.value as? Status.Recording ?: return null
        telemetryJob?.cancel()
        telemetryJob = null
        try { record?.stop() } catch (_: Exception) { }
        kotlinx.coroutines.runBlocking { audioJob?.join() }
        audioJob = null
        record?.release()
        record = null
        synchronized(writeLock) {
            try { telemetryOut?.close() } catch (_: Exception) { }
            try { syncOut?.close() } catch (_: Exception) { }
            telemetryOut = null
            syncOut = null
        }
        return try {
            val zip = zipFolder(current.folder)
            _status.value = Status.Saved(zip)
            zip
        } catch (e: Exception) {
            _status.value = Status.Failed("не удалось упаковать: ${e.message}")
            null
        }
    }

    /** The newest finished recording, for sharing after a restart. */
    fun lastZip(): File? {
        (_status.value as? Status.Saved)?.let { if (it.zip.exists()) return it.zip }
        val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings")
        return root.listFiles { f -> f.isFile && f.name.endsWith(".zip") }?.maxByOrNull { it.lastModified() }
    }

    @SuppressLint("MissingPermission")
    private fun openRecord(bufBytes: Int): AudioRecord? {
        // UNPROCESSED is the honest microphone; VOICE_RECOGNITION is the next
        // best (no AGC by spec); plain MIC is whatever the phone does to calls.
        val candidates = buildList {
            if (unprocessedSupported()) add(MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED")
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION")
            add(MediaRecorder.AudioSource.MIC to "MIC")
        }
        for ((src, name) in candidates) {
            try {
                val rec = AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    source = name
                    return rec
                }
                rec.release()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun unprocessedSupported(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }

    private fun pumpAudio(rec: AudioRecord, wav: File, bufBytes: Int) {
        val buffer = ByteArray(bufBytes)
        var dataBytes = 0L
        var lastHeaderPatch = SystemClock.elapsedRealtime()
        var lastSync = 0L
        val ts = AudioTimestamp()
        FileOutputStream(wav).use { out ->
            out.write(wavHeader(0))
            while (scope.isActive) {
                val n = rec.read(buffer, 0, buffer.size)
                if (n <= 0) {
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) break
                    continue
                }
                out.write(buffer, 0, n)
                dataBytes += n

                // Tie frames to the monotonic clock: once early, then every few
                // seconds so a drifting sample clock can be corrected later.
                val now = SystemClock.elapsedRealtime()
                if (now - lastSync >= SYNC_EVERY_MS &&
                    rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                ) {
                    lastSync = now
                    frameZeroNanos = ts.nanoTime - ts.framePosition * 1_000_000_000L / SAMPLE_RATE
                    synchronized(writeLock) {
                        syncOut?.apply { write("${ts.framePosition},${ts.nanoTime}\n"); flush() }
                    }
                }
                // Keep the header roughly right, so a recording cut short by a
                // killed process still opens.
                if (now - lastHeaderPatch >= 10_000) {
                    out.flush()
                    patchHeader(wav, dataBytes)
                    lastHeaderPatch = now
                }
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) break
            }
        }
        patchHeader(wav, dataBytes)
    }

    private fun writeTelemetry(s: VehicleState, marker: Int?) {
        val nanos = System.nanoTime()
        val t = (nanos - frameZeroNanos) / 1e9
        val speedMs = s.speedKmh?.let { it / 3.6 }
        val wheelHz = speedMs?.let { it / WHEEL_CIRCUMFERENCE_M }
        val engineHz = s.rpm?.let { it / 60.0 }
        val row = listOf(
            String.format(Locale.US, "%.3f", t),
            System.currentTimeMillis().toString(),
            s.speedKmh?.toString().orEmpty(),
            s.rpm?.toString().orEmpty(),
            s.gear.orEmpty(),
            s.throttlePercent?.toString().orEmpty(),
            s.engineLoadPercent?.toString().orEmpty(),
            s.coolantTempC?.toString().orEmpty(),
            s.intakeTempC?.toString().orEmpty(),
            s.fuelRateLph?.let { String.format(Locale.US, "%.2f", it) }.orEmpty(),
            wheelHz?.let { String.format(Locale.US, "%.3f", it) }.orEmpty(),
            engineHz?.let { String.format(Locale.US, "%.2f", it) }.orEmpty(),
            marker?.toString().orEmpty(),
        ).joinToString(",")
        synchronized(writeLock) {
            telemetryOut?.apply { write(row); write("\n"); flush() }
        }
    }

    private fun writeMeta(folder: File, stamp: String, startNanos: Long) {
        val json = """
            {
              "app": "960-Dash",
              "started": "$stamp",
              "sample_rate": $SAMPLE_RATE,
              "channels": 1,
              "bits": 16,
              "audio_source": "$source",
              "start_nanotime": $startNanos,
              "wheel_circumference_m": $WHEEL_CIRCUMFERENCE_M,
              "tyre_assumed": "195/65 R15",
              "speed_correction": ${com.volvo960.obdctl.data.OBD_SPEED_CORRECTION},
              "device": "${Build.MANUFACTURER} ${Build.MODEL}",
              "android": ${Build.VERSION.SDK_INT},
              "time_base": "telemetry.csv t_s is seconds on the audio timeline (frame / sample_rate); sync.csv maps frames to System.nanoTime"
            }
        """.trimIndent()
        File(folder, "meta.json").writeText(json)
    }

    private fun zipFolder(folder: File): File {
        val zip = File(folder.parentFile, "${folder.name}.zip")
        ZipOutputStream(FileOutputStream(zip)).use { out ->
            folder.listFiles()?.sortedBy { it.name }?.forEach { f ->
                out.putNextEntry(ZipEntry("${folder.name}/${f.name}"))
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }

    private fun wavHeader(dataBytes: Long): ByteArray {
        val byteRate = SAMPLE_RATE * 2
        val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + dataBytes).toInt())
        b.put("WAVE".toByteArray()); b.put("fmt ".toByteArray())
        b.putInt(16); b.putShort(1); b.putShort(1)
        b.putInt(SAMPLE_RATE); b.putInt(byteRate); b.putShort(2); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(dataBytes.toInt())
        return b.array()
    }

    private fun patchHeader(wav: File, dataBytes: Long) {
        try {
            RandomAccessFile(wav, "rw").use { it.seek(0); it.write(wavHeader(dataBytes)) }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val SAMPLE_RATE = 44_100
        private const val SYNC_EVERY_MS = 2_000L

        /**
         * 195/65 R15, the 960's usual size: 381 mm rim + 2 × 126.75 mm wall =
         * 634.5 mm, so 1.993 m round. Only used to put wheel turns per second
         * next to the sound; the analysis script can be told another tyre.
         */
        const val WHEEL_CIRCUMFERENCE_M = 1.993

        const val TELEMETRY_HEADER =
            "t_s,wall_ms,speed_kmh,rpm,gear,throttle_pct,load_pct,coolant_c,intake_c,fuel_lph,wheel_hz,engine_hz,marker"
    }
}
