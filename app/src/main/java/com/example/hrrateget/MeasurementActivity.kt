package com.example.hrrateget

import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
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
import java.util.Locale

class MeasurementActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        // Batas penuh rentang dewasa ANSI/AAMI EC13:2002 (30 - 200 BPM)
        private const val LOW_HR_ALARM_LIMIT = 30
        private const val HIGH_HR_ALARM_LIMIT = 200

        // Durasi pembungkaman sementara (Audio Pause/Silence <= 120 detik sesuai Klausul 4.2.8.3)
        private const val ALARM_SILENCE_DURATION_MS = 60_000L
        private const val VISUAL_BLINK_INTERVAL_MS = 500L
        private const val ALARM_VOLUME = 0.26f

        // Posisi vertikal tv_status (digeser naik saat alarm 2 baris aktif agar tidak mepet judul HR)
        private const val STATUS_BIAS_NORMAL = 0.271f
        private const val STATUS_BIAS_ALARM = 0.20f
    }

    private lateinit var tvInstruksi: TextView
    private lateinit var tvStatus: TextView
    private lateinit var layoutHasilVital: View
    private lateinit var tvHasilBpm: TextView
    private lateinit var tvHasilRpm: TextView
    private lateinit var btnRekam: Button
    private lateinit var btnStop: Button
    private lateinit var btnReset: Button
    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var isRecording = false

    private var startTimestampNs: Long = 0L
    private val signalProcessor = SignalProcessor(maxSamples = 750)
    private var lastUpdateSec: Double = 0.0

    // Komponen Sistem Alarm (ANSI/AAMI EC13:2002 Klausul 4.2.8)
    private var mediaPlayer: MediaPlayer? = null
    private var isAlarmActive = false
    private var isAlarmSilenced = false
    private var silenceEndTimeMs = 0L
    private var activeAlarmLabel = ""
    private var blinkState = false
    private val uiHandler = Handler(Looper.getMainLooper())

    private val visualBlinkRunnable = object : Runnable {
        override fun run() {
            if (!isAlarmActive) {
                tvHasilBpm.alpha = 1.0f
                return
            }
            blinkState = !blinkState
            tvHasilBpm.alpha = if (blinkState) 1.0f else 0.35f

            if (isAlarmSilenced && System.currentTimeMillis() >= silenceEndTimeMs) {
                isAlarmSilenced = false
                mulaiAudioAlarm()
                perbaruiTeksStatusAlarm()
            }

            uiHandler.postDelayed(this, VISUAL_BLINK_INTERVAL_MS)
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
        btnRekam = findViewById(R.id.btn_rekam)
        btnStop = findViewById(R.id.btn_stop)
        btnReset = findViewById(R.id.btn_reset)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (accelerometer == null) {
            Toast.makeText(
                this,
                "Sensor akselerometer tidak ditemukan pada perangkat ini",
                Toast.LENGTH_LONG
            ).show()
            btnRekam.isEnabled = false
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
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            tvInstruksi.visibility = View.VISIBLE
            setVitalVisibility(true)
            tvStatus.text = getString(R.string.status_siap)
            tvStatus.setTextColor("#131199".toColorInt())
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilBpm.setTextColor("#131199".toColorInt())
            tvHasilRpm.text = getString(R.string.nilai_awal)
        }
    }

    private fun mulaiPerekamanSensor() {
        accelerometer?.let { sensor ->
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            hentikanAlarm()
            signalProcessor.clear()
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            isRecording = true
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)

            tvInstruksi.visibility = View.VISIBLE
            setVitalVisibility(true)
            tvStatus.text = getString(R.string.status_merekam)
            tvStatus.setTextColor("#131199".toColorInt())
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilBpm.setTextColor("#131199".toColorInt())
            tvHasilRpm.text = getString(R.string.nilai_awal)

            btnRekam.isEnabled = false
            btnStop.isEnabled = true
            btnStop.backgroundTintList = ColorStateList.valueOf("#8053A3".toColorInt())
            btnStop.setTextColor("#FBFCD2".toColorInt())
            btnStop.text = getString(R.string.btn_stop)
        }
    }

    private fun hentikanPerekamanSensor(selesai: Boolean) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isRecording) {
            sensorManager.unregisterListener(this)
            isRecording = false
        }

        if (selesai) {
            tvStatus.text = getString(R.string.status_selesai)
            tvStatus.setTextColor("#131199".toColorInt())
            perbaruiTampilanVital(isFinal = true)
        } else {
            hentikanAlarm()
        }
        btnRekam.isEnabled = true

        btnStop.isEnabled = false
        btnStop.backgroundTintList = ColorStateList.valueOf("#8FA8CE".toColorInt())
        btnStop.setTextColor("#FFFFFF".toColorInt())
        btnStop.text = getString(R.string.btn_stop)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isRecording || event == null) return

        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            if (startTimestampNs == 0L) {
                startTimestampNs = event.timestamp
            }
            val elapsedSec = (event.timestamp - startTimestampNs) / 1_000_000_000.0

            val rawZ = event.values[2]
            val rawY = event.values[1]

            signalProcessor.addSample(elapsedSec, rawZ, rawY)

            if (elapsedSec >= 5.0 && (elapsedSec - lastUpdateSec) >= 1.0) {
                lastUpdateSec = elapsedSec
                perbaruiTampilanVital(isFinal = false)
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

        // 1. Kondisi Overload / Artefak Gerakan: sembunyikan instruksi & HR/RR
        if (result.quality == SignalProcessor.SignalQuality.MOTION_ARTIFACT_OVERLOAD) {
            hentikanAlarm()
            tvInstruksi.visibility = View.INVISIBLE
            tvStatus.text = getString(R.string.status_artefak)
            tvStatus.setTextColor("#CC005D".toColorInt())
            setVitalVisibility(false)
            return
        }

        // 2. Kondisi Sinyal Lemah / Belum Kontak Dada: sembunyikan instruksi & HR/RR
        if (result.quality == SignalProcessor.SignalQuality.LOW_SIGNAL_OR_NO_CONTACT) {
            hentikanAlarm()
            tvInstruksi.visibility = View.INVISIBLE
            tvStatus.text = getString(R.string.status_sinyal_lemah)
            tvStatus.setTextColor("#CC005D".toColorInt())
            setVitalVisibility(false)
            return
        }

        setVitalVisibility(true)

        // 3. Format BPM sesuai EC13 Klausul 4.2.7 (30 - 200 BPM & clamping out-of-range)
        val bpmText = when (result.bpmStatus) {
            SignalProcessor.RateStatus.NORMAL -> result.bpm?.toString() ?: getString(R.string.nilai_awal)
            SignalProcessor.RateStatus.BELOW_RANGE -> "<30"
            SignalProcessor.RateStatus.ABOVE_RANGE -> ">200"
            SignalProcessor.RateStatus.INVALID -> getString(R.string.nilai_awal)
        }
        tvHasilBpm.text = bpmText
        tvHasilRpm.text = result.rpm?.toString() ?: getString(R.string.nilai_awal)

        // 4. Evaluasi Batas Alarm Fisiologis (EC13 Klausul 4.2.8.1)
        val bpmVal = result.bpm
        val isLowAlarm = result.bpmStatus == SignalProcessor.RateStatus.BELOW_RANGE ||
                (bpmVal != null && bpmVal < LOW_HR_ALARM_LIMIT)
        val isHighAlarm = result.bpmStatus == SignalProcessor.RateStatus.ABOVE_RANGE ||
                (bpmVal != null && bpmVal > HIGH_HR_ALARM_LIMIT)

        if (isLowAlarm || isHighAlarm) {
            val label = if (isHighAlarm) {
                "HR TERLALU TINGGI!"
            } else {
                "HR TERLALU RENDAH!"
            }
            aktifkanAlarm(label)
        } else {
            hentikanAlarm()
            tvInstruksi.visibility = View.VISIBLE
            tvHasilBpm.setTextColor("#131199".toColorInt())
            if (!isFinal) {
                tvStatus.text = getString(R.string.status_merekam)
                tvStatus.setTextColor("#131199".toColorInt())
            }
        }

        Log.d(
            "VITAL_CALC",
            String.format(
                Locale.US,
                "Final=%b | Quality=%s | Durasi=%.1fs | BPM=%s | RPM=%s | Alarm=%b",
                isFinal,
                result.quality,
                result.durationSec,
                bpmText,
                result.rpm?.toString() ?: "null",
                isAlarmActive
            )
        )

        if (isFinal && result.durationSec < 4.0) {
            Toast.makeText(
                this,
                "Rekam minimal 5–10 detik agar detak jantung & napas terbaca akurat",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun aktifkanAlarm(label: String) {
        activeAlarmLabel = label
        tvInstruksi.visibility = View.INVISIBLE
        setStatusVerticalBias(STATUS_BIAS_ALARM)
        tvHasilBpm.setTextColor("#CC005D".toColorInt())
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
        tvStatus.setTextColor("#CC005D".toColorInt())
        tvStatus.text = if (isAlarmSilenced) {
            "$activeAlarmLabel\n(Audio Mute - Visual Aktif)"
        } else {
            "$activeAlarmLabel\nTekan \"Stop\" untuk Mute (60s)"
        }
    }

    private fun bungkamAudioAlarmSementara() {
        isAlarmSilenced = true
        silenceEndTimeMs = System.currentTimeMillis() + ALARM_SILENCE_DURATION_MS
        hentikanAudioAlarm()
        perbaruiTeksStatusAlarm()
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
        isAlarmSilenced = false
        activeAlarmLabel = ""
        uiHandler.removeCallbacks(visualBlinkRunnable)
        tvHasilBpm.alpha = 1.0f
        setStatusVerticalBias(STATUS_BIAS_NORMAL)
        hentikanAudioAlarm()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) {
            hentikanPerekamanSensor(selesai = false)
            tvInstruksi.visibility = View.VISIBLE
            setVitalVisibility(true)
            tvStatus.text = getString(R.string.status_siap)
            tvStatus.setTextColor("#131199".toColorInt())
        } else {
            hentikanAlarm()
        }
    }

    override fun onDestroy() {
        hentikanAlarm()
        super.onDestroy()
    }
}

