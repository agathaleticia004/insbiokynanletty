package com.example.hrrateget

import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.toColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

class MeasurementActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        // Rentang penyesuaian batas alarm HR dewasa (ANSI/AAMI EC13:2002 Klausul 4.2.8.1 & 4.2.8.2)
        private const val MIN_ALLOWED_LOW_LIMIT = 30
        private const val MAX_ALLOWED_LOW_LIMIT = 100
        private const val MIN_ALLOWED_HIGH_LIMIT = 100
        private const val MAX_ALLOWED_HIGH_LIMIT = 200
        private const val ALARM_LIMIT_STEP = 5

        // Rentang penyesuaian batas alarm RR dewasa (acuan monitor pasien IEC 60601-2-49 / IEC 80601-2-49)
        private const val MIN_ALLOWED_RR_LOW_LIMIT = 4
        private const val MAX_ALLOWED_RR_LOW_LIMIT = 30
        private const val MIN_ALLOWED_RR_HIGH_LIMIT = 10
        private const val MAX_ALLOWED_RR_HIGH_LIMIT = 60
        private const val RR_ALARM_LIMIT_STEP = 1

        // Durasi pembungkaman sementara (Audio Pause/Silence <= 120 detik sesuai EC13 & IEC 60601-1-8)
        private const val ALARM_SILENCE_DURATION_MS = 60_000L

        // Interval kedip visual IEC 60601-1-8 (Prioritas Tinggi vs Menengah)
        private const val HIGH_PRIORITY_BLINK_MS = 250L
        private const val MEDIUM_PRIORITY_BLINK_MS = 850L
        private const val ALARM_VOLUME = 0.65f

        // Laju cuplik target 100 Hz (10.000 us) dengan fallback otomatis sesuai kemampuan hardware HP Android
        private const val SENSOR_SAMPLING_PERIOD_US = 10_000

        // Buffer median temporal & batas lonjakan fisiologis per detik
        private const val DISPLAY_SMOOTHING_WINDOW = 5
        private const val MAX_BPM_STEP_PER_SEC = 18
        private const val MAX_RPM_STEP_PER_SEC = 6

        // Posisi vertikal tv_status
        private const val STATUS_BIAS_NORMAL = 0.16f
        private const val STATUS_BIAS_ALARM = 0.14f

        // Kode warna UI valid (#RRGGBB)
        private const val COLOR_PRIMARY_NAVY = "#131199"
        private const val COLOR_BTN_ACTIVE_BG = "#5679BA"
        private const val COLOR_BTN_ACTIVE_TEXT = "#FBFCD2"
        private const val COLOR_BTN_DISABLED_BG = "#8FA8CE"
        private const val COLOR_BTN_STOP_ACTIVE = "#8053A3"
        private const val COLOR_ALERT_CRIMSON = "#CC005D"
        private const val COLOR_WHITE = "#FFFFFF"
    }

    private lateinit var tvInstruksi: TextView
    private lateinit var tvStatus: TextView
    private lateinit var layoutHasilVital: View
    private lateinit var tvHasilBpm: TextView
    private lateinit var tvHasilRpm: TextView

    // Kontrol batas alarm HR
    private lateinit var tvLowLimit: TextView
    private lateinit var btnLowMinus: Button
    private lateinit var btnLowPlus: Button
    private lateinit var tvHighLimit: TextView
    private lateinit var btnHighMinus: Button
    private lateinit var btnHighPlus: Button

    // Kontrol batas alarm RR
    private lateinit var tvRrLowLimit: TextView
    private lateinit var btnRrLowMinus: Button
    private lateinit var btnRrLowPlus: Button
    private lateinit var tvRrHighLimit: TextView
    private lateinit var btnRrHighMinus: Button
    private lateinit var btnRrHighPlus: Button

    private lateinit var btnRekam: Button
    private lateinit var btnStop: Button
    private lateinit var btnReset: Button

    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var gyroscope: Sensor? = null

    private var isRecording = false
    private var startTimestampNs: Long = 0L
    private var latestGyroX: Float = 0f
    private var latestGyroY: Float = 0f
    private var latestGyroZ: Float = 0f
    private val signalProcessor = SignalProcessor(maxSamples = 20000)
    private var lastUpdateSec: Double = 0.0

    // Perekam data mentah (CSV) untuk validasi/penyetelan algoritma dengan alat acuan
    private val rawLog = StringBuilder()
    private var rawLogRows = 0
    private val maxRawLogRows = 100 * 60 * 15            // ~15 menit @100 Hz

    // Pelacak median & anti-glitch untuk stabilitas pembacaan seperti oksimeter
    private val recentBpmHistory = ArrayDeque<Int>()
    private val recentRpmHistory = ArrayDeque<Int>()
    private var bpmOutlierStreak = 0
    private var rpmOutlierStreak = 0

    // Batas alarm HR aktif (default 50 - 120 BPM)
    private var lowHrAlarmLimit = 50
    private var highHrAlarmLimit = 120

    // Batas alarm RR aktif (default 10 - 25 BrPM)
    private var lowRrAlarmLimit = 10
    private var highRrAlarmLimit = 25

    // Komponen Sistem Alarm (EC13 Klausul 4.2.8 & IEC 60601-1-8)
    private var mediaPlayer: MediaPlayer? = null
    private var isAlarmActive = false
    private var isHrAlarmActive = false
    private var isRrAlarmActive = false
    private var isHighPriorityAlarm = false
    private var isAlarmSilenced = false
    private var muteCountDownTimer: CountDownTimer? = null
    private var muteSecondsRemaining = 0
    private var activeAlarmLabel = ""
    private var blinkState = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val visualBlinkRunnable = object : Runnable {
        override fun run() {
            if (!isAlarmActive) {
                tvHasilBpm.alpha = 1.0f
                tvHasilRpm.alpha = 1.0f
                return
            }
            blinkState = !blinkState
            val alphaVal = if (blinkState) 1.0f else 0.35f
            tvHasilBpm.alpha = if (isHrAlarmActive) alphaVal else 1.0f
            tvHasilRpm.alpha = if (isRrAlarmActive) alphaVal else 1.0f
            val interval = if (isHighPriorityAlarm) {
                HIGH_PRIORITY_BLINK_MS
            } else {
                MEDIUM_PRIORITY_BLINK_MS
            }
            uiHandler.postDelayed(this, interval)
        }
    }

    private fun setBtnRekamEnabled(enabled: Boolean) {
        btnRekam.isEnabled = enabled
        if (enabled) {
            btnRekam.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_ACTIVE_BG.toColorInt())
            btnRekam.setTextColor(COLOR_BTN_ACTIVE_TEXT.toColorInt())
        } else {
            btnRekam.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_DISABLED_BG.toColorInt())
            btnRekam.setTextColor(COLOR_WHITE.toColorInt())
        }
    }

    private fun clearVitalHistory() {
        recentBpmHistory.clear()
        recentRpmHistory.clear()
        bpmOutlierStreak = 0
        rpmOutlierStreak = 0
    }

    private fun updateAndGetSmoothedRate(
        history: ArrayDeque<Int>,
        newVal: Int?,
        maxStep: Int,
        isBpm: Boolean
    ): Int? {
        if (newVal == null) {
            return if (history.isNotEmpty()) medianInt(history) else null
        }
        if (history.isNotEmpty()) {
            val currentMedian = medianInt(history)
            if (abs(newVal - currentMedian) > maxStep) {
                val streak = if (isBpm) ++bpmOutlierStreak else ++rpmOutlierStreak
                if (streak < 2) {
                    return currentMedian
                }
                // Jika perubahan bertahan 2 detik berturut-turut, reset riwayat agar alarm cepat merespons
                history.clear()
            }
        }
        if (isBpm) bpmOutlierStreak = 0 else rpmOutlierStreak = 0

        history.addLast(newVal)
        while (history.size > DISPLAY_SMOOTHING_WINDOW) {
            history.removeFirst()
        }
        return medianInt(history)
    }

    private fun medianInt(values: ArrayDeque<Int>): Int {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            ((sorted[mid - 1] + sorted[mid]) / 2.0).roundToInt()
        } else {
            sorted[mid]
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_measurement)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        tvInstruksi = findViewById(R.id.tv_instruksi)
        tvStatus = findViewById(R.id.tv_status)
        layoutHasilVital = findViewById(R.id.layout_hasil_vital)
        tvHasilBpm = findViewById(R.id.tv_hasil_bpm)
        tvHasilRpm = findViewById(R.id.tv_hasil_rpm)

        tvLowLimit = findViewById(R.id.tv_low_limit)
        btnLowMinus = findViewById(R.id.btn_low_minus)
        btnLowPlus = findViewById(R.id.btn_low_plus)
        tvHighLimit = findViewById(R.id.tv_high_limit)
        btnHighMinus = findViewById(R.id.btn_high_minus)
        btnHighPlus = findViewById(R.id.btn_high_plus)

        tvRrLowLimit = findViewById(R.id.tv_rr_low_limit)
        btnRrLowMinus = findViewById(R.id.btn_rr_low_minus)
        btnRrLowPlus = findViewById(R.id.btn_rr_low_plus)
        tvRrHighLimit = findViewById(R.id.tv_rr_high_limit)
        btnRrHighMinus = findViewById(R.id.btn_rr_high_minus)
        btnRrHighPlus = findViewById(R.id.btn_rr_high_plus)

        btnRekam = findViewById(R.id.btn_rekam)
        btnStop = findViewById(R.id.btn_stop)
        btnReset = findViewById(R.id.btn_reset)

        perbaruiTampilanBatasAlarm()

        // Listener kontrol batas HR
        btnLowMinus.setOnClickListener {
            ubahBatasHrAlarm(deltaLow = -ALARM_LIMIT_STEP, deltaHigh = 0)
        }
        btnLowPlus.setOnClickListener {
            ubahBatasHrAlarm(deltaLow = ALARM_LIMIT_STEP, deltaHigh = 0)
        }
        btnHighMinus.setOnClickListener {
            ubahBatasHrAlarm(deltaLow = 0, deltaHigh = -ALARM_LIMIT_STEP)
        }
        btnHighPlus.setOnClickListener {
            ubahBatasHrAlarm(deltaLow = 0, deltaHigh = ALARM_LIMIT_STEP)
        }

        // Listener kontrol batas RR
        btnRrLowMinus.setOnClickListener {
            ubahBatasRrAlarm(deltaLow = -RR_ALARM_LIMIT_STEP, deltaHigh = 0)
        }
        btnRrLowPlus.setOnClickListener {
            ubahBatasRrAlarm(deltaLow = RR_ALARM_LIMIT_STEP, deltaHigh = 0)
        }
        btnRrHighMinus.setOnClickListener {
            ubahBatasRrAlarm(deltaLow = 0, deltaHigh = -RR_ALARM_LIMIT_STEP)
        }
        btnRrHighPlus.setOnClickListener {
            ubahBatasRrAlarm(deltaLow = 0, deltaHigh = RR_ALARM_LIMIT_STEP)
        }

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        if (accelerometer == null) {
            Toast.makeText(
                this,
                "Sensor akselerometer tidak ditemukan pada perangkat ini",
                Toast.LENGTH_LONG
            ).show()
            setBtnRekamEnabled(false)
        } else {
            setBtnRekamEnabled(true)
        }

        tvStatus.setOnClickListener {
            if (isAlarmActive && !isAlarmSilenced) {
                bungkamAudioAlarmSementara()
            }
        }

        btnRekam.setOnClickListener {
            mulaiPerekamanSensor()
        }

        btnStop.setOnClickListener {
            if (isAlarmActive && !isAlarmSilenced) {
                bungkamAudioAlarmSementara()
            } else {
                hentikanPerekamanSensor(selesai = true)
            }
        }

        btnReset.setOnClickListener {
            hentikanPerekamanSensor(selesai = false)
            hentikanAlarm()
            signalProcessor.clear()
            clearVitalHistory()
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            latestGyroX = 0f
            latestGyroY = 0f
            latestGyroZ = 0f

            tvInstruksi.visibility = View.VISIBLE
            setVitalVisibility(true)
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvStatus.text = getString(R.string.status_siap)
            tvStatus.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilBpm.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            tvHasilRpm.text = getString(R.string.nilai_awal)
            tvHasilRpm.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
        }
    }

    private fun ubahBatasHrAlarm(deltaLow: Int, deltaHigh: Int) {
        if (deltaLow != 0) {
            lowHrAlarmLimit = (lowHrAlarmLimit + deltaLow)
                .coerceIn(MIN_ALLOWED_LOW_LIMIT, minOf(MAX_ALLOWED_LOW_LIMIT, highHrAlarmLimit))
        }
        if (deltaHigh != 0) {
            highHrAlarmLimit = (highHrAlarmLimit + deltaHigh)
                .coerceIn(maxOf(MIN_ALLOWED_HIGH_LIMIT, lowHrAlarmLimit), MAX_ALLOWED_HIGH_LIMIT)
        }
        perbaruiTampilanBatasAlarm()

        if (signalProcessor.getWindowDuration() >= 4.0) {
            perbaruiTampilanVital(isFinal = !isRecording)
        }
    }

    private fun ubahBatasRrAlarm(deltaLow: Int, deltaHigh: Int) {
        if (deltaLow != 0) {
            lowRrAlarmLimit = (lowRrAlarmLimit + deltaLow)
                .coerceIn(MIN_ALLOWED_RR_LOW_LIMIT, minOf(MAX_ALLOWED_RR_LOW_LIMIT, highRrAlarmLimit))
        }
        if (deltaHigh != 0) {
            highRrAlarmLimit = (highRrAlarmLimit + deltaHigh)
                .coerceIn(maxOf(MIN_ALLOWED_RR_HIGH_LIMIT, lowRrAlarmLimit), MAX_ALLOWED_RR_HIGH_LIMIT)
        }
        perbaruiTampilanBatasAlarm()

        if (signalProcessor.getWindowDuration() >= 4.0) {
            perbaruiTampilanVital(isFinal = !isRecording)
        }
    }

    private fun perbaruiTampilanBatasAlarm() {
        tvLowLimit.text = String.format(Locale.US, "HR LOW: %d", lowHrAlarmLimit)
        tvHighLimit.text = String.format(Locale.US, "HR HIGH: %d", highHrAlarmLimit)
        tvRrLowLimit.text = String.format(Locale.US, "RR LOW: %d", lowRrAlarmLimit)
        tvRrHighLimit.text = String.format(Locale.US, "RR HIGH: %d", highRrAlarmLimit)
    }

    private fun mulaiPerekamanSensor() {
        accelerometer?.let { accSensor ->
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            hentikanAlarm()
            signalProcessor.clear()
            clearVitalHistory()
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            latestGyroX = 0f
            latestGyroY = 0f
            latestGyroZ = 0f
            isRecording = true
            rawLog.setLength(0)
            rawLogRows = 0
            rawLog.append("# device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
            rawLog.append("t_s,ax,ay,az,gx,gy,gz,hr_app,rr_app\n")

            sensorManager.registerListener(this, accSensor, SENSOR_SAMPLING_PERIOD_US)
            gyroscope?.let { gyroSensor ->
                sensorManager.registerListener(this, gyroSensor, SENSOR_SAMPLING_PERIOD_US)
            }

            tvInstruksi.visibility = View.VISIBLE
            setVitalVisibility(true)
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvStatus.text = getString(R.string.status_merekam)
            tvStatus.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilBpm.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            tvHasilRpm.text = getString(R.string.nilai_awal)
            tvHasilRpm.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())

            setBtnRekamEnabled(false)
            btnStop.isEnabled = true
            btnStop.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_STOP_ACTIVE.toColorInt())
            btnStop.setTextColor(COLOR_BTN_ACTIVE_TEXT.toColorInt())
            btnStop.text = getString(R.string.btn_stop)
        }
    }

    private fun hentikanPerekamanSensor(selesai: Boolean) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isRecording) {
            sensorManager.unregisterListener(this)
            isRecording = false
            simpanRekamanMentah()
        }

        if (selesai) {
            tvStatus.text = getString(R.string.status_selesai)
            tvStatus.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            perbaruiTampilanVital(isFinal = true)
        } else {
            hentikanAlarm()
        }

        setBtnRekamEnabled(accelerometer != null)
        btnStop.isEnabled = false
        btnStop.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_DISABLED_BG.toColorInt())
        btnStop.setTextColor(COLOR_WHITE.toColorInt())
        btnStop.text = getString(R.string.btn_stop)
    }

    /** Simpan rekaman ke Android/data/<paket>/files/rekaman/ (tanpa izin penyimpanan tambahan). */
    private fun simpanRekamanMentah() {
        if (rawLogRows < 100) return
        try {
            val dir = File(getExternalFilesDir(null), "rekaman").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "rekaman_$stamp.csv")
            file.writeText(rawLog.toString())
            Toast.makeText(this, "Data mentah disimpan: ${file.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.e("MeasurementActivity", "Gagal menyimpan rekaman", e)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isRecording || event == null) return

        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                latestGyroX = event.values[0]
                latestGyroY = event.values[1]
                latestGyroZ = event.values[2]
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (startTimestampNs == 0L) {
                    startTimestampNs = event.timestamp
                }

                val elapsedSec = (event.timestamp - startTimestampNs) / 1_000_000_000.0
                val rawX = event.values[0]
                val rawY = event.values[1]
                val rawZ = event.values[2]

                if (rawLogRows < maxRawLogRows) {
                    rawLog.append(
                        String.format(
                            Locale.US, "%.4f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,,\n",
                            elapsedSec, rawX, rawY, rawZ, latestGyroX, latestGyroY, latestGyroZ
                        )
                    )
                    rawLogRows++
                }

                signalProcessor.addSample(
                    timestampSec = elapsedSec,
                    rawX = rawX,
                    rawY = rawY,
                    rawZ = rawZ,
                    gyroX = latestGyroX,
                    gyroY = latestGyroY,
                    gyroZ = latestGyroZ
                )

                if (elapsedSec >= 4.0 && (elapsedSec - lastUpdateSec) >= 1.0) {
                    lastUpdateSec = elapsedSec
                    perbaruiTampilanVital(isFinal = false)
                }
            }
        }
    }

    private fun setVitalVisibility(visible: Boolean) {
        layoutHasilVital.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    private fun setStatusVerticalBias(bias: Float) {
        val params = tvStatus.layoutParams as? ConstraintLayout.LayoutParams ?: return
        if (params.verticalBias != bias) {
            params.verticalBias = bias
            tvStatus.layoutParams = params
        }
    }

    private fun perbaruiTampilanVital(isFinal: Boolean) {
        val result = signalProcessor.processWindow()
        if (isRecording && rawLogRows < maxRawLogRows) {
            // baris hasil algoritma (kolom sensor dikosongkan) agar bisa dibandingkan dengan alat acuan
            rawLog.append(
                String.format(
                    Locale.US, "%.4f,,,,,,,%s,%s\n",
                    lastUpdateSec,
                    result.bpm?.toString() ?: "", result.rpm?.toString() ?: ""
                )
            )
        }

        val isSinyalBermasalah =
            result.quality == SignalProcessor.SignalQuality.MOTION_ARTIFACT_OVERLOAD ||
                    result.quality == SignalProcessor.SignalQuality.LOW_SIGNAL_OR_NO_CONTACT ||
                    result.quality == SignalProcessor.SignalQuality.INSUFFICIENT_DATA

        if (isFinal && isSinyalBermasalah) {
            hentikanAlarm()
            clearVitalHistory()
            tvInstruksi.visibility = View.INVISIBLE
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvStatus.text = getString(R.string.status_data_belum_diperoleh)
            tvStatus.setTextColor(COLOR_ALERT_CRIMSON.toColorInt())
            setVitalVisibility(false)
            if (result.durationSec < 8.0) {
                Toast.makeText(
                    this,
                    "Rekam selama minimal 8-15 detik agar detak jantung dan napas terbaca dengan akurat.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        if (result.quality == SignalProcessor.SignalQuality.MOTION_ARTIFACT_OVERLOAD) {
            hentikanAlarm()
            clearVitalHistory()
            tvInstruksi.visibility = View.INVISIBLE
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvStatus.text = getString(R.string.status_artefak)
            tvStatus.setTextColor(COLOR_ALERT_CRIMSON.toColorInt())
            setVitalVisibility(false)
            return
        }

        if (result.quality == SignalProcessor.SignalQuality.LOW_SIGNAL_OR_NO_CONTACT) {
            hentikanAlarm()
            clearVitalHistory()
            tvInstruksi.visibility = View.INVISIBLE
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvStatus.text = getString(R.string.status_sinyal_lemah)
            tvStatus.setTextColor(COLOR_ALERT_CRIMSON.toColorInt())
            setVitalVisibility(false)
            return
        }

        setVitalVisibility(true)

        val smoothedBpm = when (result.bpmStatus) {
            SignalProcessor.RateStatus.NORMAL -> updateAndGetSmoothedRate(
                history = recentBpmHistory,
                newVal = result.bpm,
                maxStep = MAX_BPM_STEP_PER_SEC,
                isBpm = true
            )
            else -> {
                recentBpmHistory.clear()
                bpmOutlierStreak = 0
                result.bpm
            }
        }

        val smoothedRpm = when (result.rpmStatus) {
            SignalProcessor.RateStatus.NORMAL -> updateAndGetSmoothedRate(
                history = recentRpmHistory,
                newVal = result.rpm,
                maxStep = MAX_RPM_STEP_PER_SEC,
                isBpm = false
            )
            else -> {
                recentRpmHistory.clear()
                rpmOutlierStreak = 0
                result.rpm
            }
        }

        // Format BPM sesuai EC13 Klausul 4.2.7 (30 - 200 BPM & clamping out-of-range)
        val bpmText = when (result.bpmStatus) {
            SignalProcessor.RateStatus.NORMAL -> smoothedBpm?.toString() ?: getString(R.string.nilai_awal)
            SignalProcessor.RateStatus.BELOW_RANGE -> "<30"
            SignalProcessor.RateStatus.ABOVE_RANGE -> ">200"
            SignalProcessor.RateStatus.INVALID -> getString(R.string.nilai_awal)
        }
        tvHasilBpm.text = bpmText

        // Format BrPM sesuai monitor dewasa (4 - 60 BrPM & clamping out-of-range)
        val rpmText = when (result.rpmStatus) {
            SignalProcessor.RateStatus.NORMAL -> smoothedRpm?.toString() ?: getString(R.string.nilai_awal)
            SignalProcessor.RateStatus.BELOW_RANGE -> "<4"
            SignalProcessor.RateStatus.ABOVE_RANGE -> ">60"
            SignalProcessor.RateStatus.INVALID -> getString(R.string.nilai_awal)
        }
        tvHasilRpm.text = rpmText

        // Evaluasi Batas Alarm HR
        val isHrOutOfRange = result.bpmStatus == SignalProcessor.RateStatus.BELOW_RANGE ||
                result.bpmStatus == SignalProcessor.RateStatus.ABOVE_RANGE
        val isHrLowAlarm = result.bpmStatus == SignalProcessor.RateStatus.BELOW_RANGE ||
                (smoothedBpm != null && smoothedBpm < lowHrAlarmLimit)
        val isHrHighAlarm = result.bpmStatus == SignalProcessor.RateStatus.ABOVE_RANGE ||
                (smoothedBpm != null && smoothedBpm > highHrAlarmLimit)
        val hrAlarm = isHrLowAlarm || isHrHighAlarm

        // Evaluasi Batas Alarm RR
        val isRrOutOfRange = result.rpmStatus == SignalProcessor.RateStatus.BELOW_RANGE ||
                result.rpmStatus == SignalProcessor.RateStatus.ABOVE_RANGE
        val isRrLowAlarm = result.rpmStatus == SignalProcessor.RateStatus.BELOW_RANGE ||
                (smoothedRpm != null && smoothedRpm < lowRrAlarmLimit)
        val isRrHighAlarm = result.rpmStatus == SignalProcessor.RateStatus.ABOVE_RANGE ||
                (smoothedRpm != null && smoothedRpm > highRrAlarmLimit)
        val rrAlarm = isRrLowAlarm || isRrHighAlarm

        if (hrAlarm || rrAlarm) {
            val label = when {
                hrAlarm && rrAlarm -> "HR DAN RR DI LUAR BATAS!"
                isHrHighAlarm -> "HR TERLALU TINGGI!"
                isHrLowAlarm -> "HR TERLALU RENDAH!"
                isRrHighAlarm -> "RR TERLALU TINGGI!"
                else -> "RR TERLALU RENDAH!"
            }
            val highPriority = isHrOutOfRange || isRrOutOfRange || (hrAlarm && rrAlarm)
            aktifkanAlarm(
                label = label,
                hrTriggered = hrAlarm,
                rrTriggered = rrAlarm,
                highPriority = highPriority
            )
        } else {
            hentikanAlarm()
            tvInstruksi.visibility = View.VISIBLE
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvHasilBpm.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            tvHasilRpm.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
            tvStatus.text = if (!isFinal) {
                getString(R.string.status_merekam)
            } else {
                getString(R.string.status_selesai)
            }
            tvStatus.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
        }

        Log.d(
            "VITAL_CALC",
            String.format(
                Locale.US,
                "Final=%b | Quality=%s | Durasi=%.1fs | BPM=%s (%d-%d) | BrPM=%s (%d-%d) | Alarm=%b",
                isFinal,
                result.quality,
                result.durationSec,
                bpmText,
                lowHrAlarmLimit,
                highHrAlarmLimit,
                rpmText,
                lowRrAlarmLimit,
                highRrAlarmLimit,
                isAlarmActive
            )
        )
    }

    private fun aktifkanAlarm(
        label: String,
        hrTriggered: Boolean,
        rrTriggered: Boolean,
        highPriority: Boolean
    ) {
        activeAlarmLabel = label
        isHrAlarmActive = hrTriggered
        isRrAlarmActive = rrTriggered
        isHighPriorityAlarm = highPriority

        tvInstruksi.visibility = View.INVISIBLE
        setStatusVerticalBias(STATUS_BIAS_ALARM)

        tvHasilBpm.setTextColor(
            if (hrTriggered) COLOR_ALERT_CRIMSON.toColorInt()
            else COLOR_PRIMARY_NAVY.toColorInt()
        )
        tvHasilRpm.setTextColor(
            if (rrTriggered) COLOR_ALERT_CRIMSON.toColorInt()
            else COLOR_PRIMARY_NAVY.toColorInt()
        )
        if (!hrTriggered) tvHasilBpm.alpha = 1.0f
        if (!rrTriggered) tvHasilRpm.alpha = 1.0f

        perbaruiTeksStatusAlarm()

        if (!isAlarmActive) {
            isAlarmActive = true
            isAlarmSilenced = false
            mulaiAudioAlarm()
            uiHandler.removeCallbacks(visualBlinkRunnable)
            uiHandler.post(visualBlinkRunnable)
        }
    }

    private fun perbaruiTeksStatusAlarm() {
        tvStatus.setTextColor(COLOR_ALERT_CRIMSON.toColorInt())
        if (isAlarmSilenced) {
            tvStatus.text = String.format(
                Locale.US,
                "%s\n[ALARM DI-MUTE]\nAlarm berbunyi kembali dalam %ds",
                activeAlarmLabel,
                muteSecondsRemaining
            )
            if (isRecording) {
                btnStop.text = getString(R.string.btn_stop)
            }
        } else {
            tvStatus.text = if (isRecording) {
                "$activeAlarmLabel\nTekan \"Mute Alarm\" untuk\nmematikan alarm."
            } else {
                "$activeAlarmLabel\nKetuk teks ini untuk mematikan alarm."
            }
            if (isRecording) {
                btnStop.text = "Mute Alarm"
            }
        }
    }

    private fun bungkamAudioAlarmSementara() {
        isAlarmSilenced = true
        hentikanAudioAlarm()
        muteCountDownTimer?.cancel()

        muteSecondsRemaining = (ALARM_SILENCE_DURATION_MS / 1000L).toInt()
        perbaruiTeksStatusAlarm()

        muteCountDownTimer = object : CountDownTimer(ALARM_SILENCE_DURATION_MS, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                if (!isAlarmActive || !isAlarmSilenced) {
                    cancel()
                    return
                }
                muteSecondsRemaining = ceil(millisUntilFinished / 1000.0).toInt()
                perbaruiTeksStatusAlarm()
            }

            override fun onFinish() {
                if (!isAlarmActive) return
                isAlarmSilenced = false
                muteSecondsRemaining = 0
                mulaiAudioAlarm()
                perbaruiTeksStatusAlarm()
            }
        }.start()
    }

    private fun mulaiAudioAlarm() {
        if (mediaPlayer?.isPlaying == true) return
        hentikanAudioAlarm()

        runCatching {
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            resources.openRawResourceFd(R.raw.alarmnyahr).use { afd ->
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(audioAttributes)
                    setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    isLooping = true
                    prepare()
                    setVolume(ALARM_VOLUME, ALARM_VOLUME)
                    start()
                }
            }
        }.onFailure { err ->
            Log.e("ALARM_AUDIO", "Gagal memutar R.raw.alarmnyahr: ${err.message}")
        }
    }

    private fun hentikanAudioAlarm() {
        runCatching {
            mediaPlayer?.let { player ->
                if (player.isPlaying) {
                    player.stop()
                }
                player.release()
            }
        }
        mediaPlayer = null
    }

    private fun hentikanAlarm() {
        isAlarmActive = false
        isHrAlarmActive = false
        isRrAlarmActive = false
        isHighPriorityAlarm = false
        isAlarmSilenced = false
        muteSecondsRemaining = 0
        muteCountDownTimer?.cancel()
        muteCountDownTimer = null
        activeAlarmLabel = ""
        uiHandler.removeCallbacks(visualBlinkRunnable)
        tvHasilBpm.alpha = 1.0f
        tvHasilRpm.alpha = 1.0f
        setStatusVerticalBias(STATUS_BIAS_NORMAL)
        if (isRecording) {
            btnStop.text = getString(R.string.btn_stop)
        }
        hentikanAudioAlarm()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Tidak diperlukan untuk akselerometer dan giroskop
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) {
            hentikanPerekamanSensor(selesai = false)
            tvInstruksi.visibility = View.VISIBLE
            setVitalVisibility(true)
            setStatusVerticalBias(STATUS_BIAS_NORMAL)
            tvStatus.text = getString(R.string.status_siap)
            tvStatus.setTextColor(COLOR_PRIMARY_NAVY.toColorInt())
        } else {
            hentikanAlarm()
        }
    }

    override fun onDestroy() {
        hentikanAlarm()
        super.onDestroy()
    }
}