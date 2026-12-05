package com.example.hrrateget

import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class MeasurementActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var tvStatus: TextView
    private lateinit var tvHasilBpm: TextView
    private lateinit var tvHasilRpm: TextView
    private lateinit var btnRekam: Button
    private lateinit var btnStop: Button
    private lateinit var btnReset: Button
    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var isRecording = false

    private var startTimestampNs: Long = 0L
    private var latestHeartZ: Float = 0f
    private var latestRespY: Float = 0f

    private val signalProcessor = SignalProcessor(maxSamples = 750)
    private var lastUpdateSec: Double = 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_measurement)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        tvStatus = findViewById(R.id.tv_status)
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

        btnRekam.setOnClickListener {
            mulaiPerekamanSensor()
        }
        btnStop.setOnClickListener {
            hentikanPerekamanSensor(selesai = true)
        }
        btnReset.setOnClickListener {
            hentikanPerekamanSensor(selesai = false)
            signalProcessor.clear()
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            latestHeartZ = 0f
            latestRespY = 0f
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
            signalProcessor.clear()
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            isRecording = true
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)

            tvStatus.text = getString(R.string.status_merekam)
            tvStatus.setTextColor("#131199".toColorInt())
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilBpm.setTextColor("#131199".toColorInt())
            tvHasilRpm.text = getString(R.string.nilai_awal)

            btnRekam.isEnabled = false
            btnStop.isEnabled = true
            btnStop.backgroundTintList = ColorStateList.valueOf("#C7164B".toColorInt())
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

            aliranSinyalJantungZ(rawZ, elapsedSec)
            aliranSinyalNapasY(rawY, elapsedSec)

            signalProcessor.addSample(elapsedSec, rawZ, rawY)

            // Pembaruan display setiap 1.0 detik setelah window awal 5.0 detik terpenuhi
            if (elapsedSec >= 5.0 && (elapsedSec - lastUpdateSec) >= 1.0) {
                lastUpdateSec = elapsedSec
                perbaruiTampilanVital(isFinal = false)
            }
        }
    }

    private fun aliranSinyalJantungZ(az: Float, waktuDetik: Double) {
        latestHeartZ = az
        Log.d("STREAM_HEART_Z", "t=${"%.3f".format(waktuDetik)}s | Z=${"%.4f".format(az)}")
    }

    private fun aliranSinyalNapasY(ay: Float, waktuDetik: Double) {
        latestRespY = ay
        Log.d("STREAM_RESP_Y", "t=${"%.3f".format(waktuDetik)}s | Y=${"%.4f".format(ay)}")
    }

    private fun perbaruiTampilanVital(isFinal: Boolean) {
        val result = signalProcessor.processWindow()

        // Indikasi status sinyal sesuai EC13 Klausul 4.2 (overload / low-signal)
        if (!isFinal) {
            when (result.quality) {
                SignalProcessor.SignalQuality.MOTION_ARTIFACT_OVERLOAD -> {
                    tvStatus.text = getString(R.string.status_artefak)
                    tvStatus.setTextColor("#C7164B".toColorInt())
                }
                SignalProcessor.SignalQuality.LOW_SIGNAL_OR_NO_CONTACT -> {
                    tvStatus.text = getString(R.string.status_sinyal_lemah)
                    tvStatus.setTextColor("#B35C00".toColorInt())
                }
                else -> {
                    tvStatus.text = getString(R.string.status_merekam)
                    tvStatus.setTextColor("#131199".toColorInt())
                }
            }
        }

        // Format BPM sesuai EC13 Klausul 4.2.7 (30 - 200 BPM & clamping out-of-range)
        val bpmText = when (result.bpmStatus) {
            SignalProcessor.RateStatus.NORMAL -> result.bpm?.toString() ?: getString(R.string.nilai_awal)
            SignalProcessor.RateStatus.BELOW_RANGE -> "<30"
            SignalProcessor.RateStatus.ABOVE_RANGE -> ">200"
            SignalProcessor.RateStatus.INVALID -> getString(R.string.nilai_awal)
        }
        tvHasilBpm.text = bpmText

        // Penanda visual lembut untuk rentang istirahat (60 - 100 BPM)
        val bpmVal = result.bpm
        val isAlertBpm = result.bpmStatus == SignalProcessor.RateStatus.BELOW_RANGE ||
                result.bpmStatus == SignalProcessor.RateStatus.ABOVE_RANGE ||
                (bpmVal != null && (bpmVal < 60 || bpmVal > 100))

        tvHasilBpm.setTextColor(
            if (isAlertBpm) "#C7164B".toColorInt() else "#131199".toColorInt()
        )

        tvHasilRpm.text = result.rpm?.toString() ?: getString(R.string.nilai_awal)

        Log.d(
            "VITAL_CALC",
            "Final=$isFinal | Quality=${result.quality} | Durasi=${"%.1f".format(result.durationSec)}s | BPM=$bpmText | RPM=${result.rpm}"
        )

        if (isFinal && result.durationSec < 4.0) {
            Toast.makeText(
                this,
                "Rekam minimal 5–10 detik agar detak jantung & napas terbaca akurat",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) {
            hentikanPerekamanSensor(selesai = false)
            tvStatus.text = getString(R.string.status_siap)
            tvStatus.setTextColor("#131199".toColorInt())
        }
    }
}