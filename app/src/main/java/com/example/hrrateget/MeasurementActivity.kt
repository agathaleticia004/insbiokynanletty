package com.example.hrrateget

import android.content.res.ColorStateList
import androidx.core.graphics.toColorInt
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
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

    // Variabel stempel waktu awal & isolasi nilai per sumbu
    private var startTimestampNs: Long = 0L
    private var latestHeartZ: Float = 0f
    private var latestRespY: Float = 0f

    // Modul DSP (Buffer deret waktu, Filter Butterworth 0.5 Hz, Deteksi Puncak AO & Turunan)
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
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilRpm.text = getString(R.string.nilai_awal)
        }
    }

    private fun mulaiPerekamanSensor() {
        accelerometer?.let { sensor ->
            signalProcessor.clear()
            startTimestampNs = 0L
            lastUpdateSec = 0.0
            isRecording = true
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)

            tvStatus.text = getString(R.string.status_merekam)
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilRpm.text = getString(R.string.nilai_awal)
            btnRekam.isEnabled = false
            btnStop.isEnabled = true
            btnStop.backgroundTintList = ColorStateList.valueOf("#C7164B".toColorInt())
            btnStop.setTextColor("#FBFCD2".toColorInt())
            btnStop.text = getString(R.string.btn_stop)
        }
    }

    private fun hentikanPerekamanSensor(selesai: Boolean) {
        if (isRecording) {
            sensorManager.unregisterListener(this)
            isRecording = false
        }

        if (selesai) {
            tvStatus.text = getString(R.string.status_selesai)
            perbaruiTampilanVital(isFinal = true)
        }
        btnRekam.isEnabled = true

        // Mengembalikan tampilan tombol Stop setelah dipencet
        btnStop.isEnabled = false
        btnStop.backgroundTintList = ColorStateList.valueOf("#8FA8CE".toColorInt())
        btnStop.setTextColor("#FFFFFF".toColorInt())
        btnStop.text = getString(R.string.btn_stop)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isRecording || event == null) return

        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            // Menghitung waktu relatif (detik) sejak sampel pertama masuk
            if (startTimestampNs == 0L) {
                startTimestampNs = event.timestamp
            }
            val elapsedSec = (event.timestamp - startTimestampNs) / 1_000_000_000.0

            // Pemisahan larik data sensor secara eksplisit (sumbu X diabaikan)
            val rawZ = event.values[2] // Sumbu Z: getaran dorso-ventral jantung
            val rawY = event.values[1] // Sumbu Y: perubahan sudut kemiringan rongga dada

            aliranSinyalJantungZ(rawZ, elapsedSec)
            aliranSinyalNapasY(rawY, elapsedSec)

            // Masukkan kedua sumbu ke buffer deret waktu
            signalProcessor.addSample(elapsedSec, rawZ, rawY)

            // Perbarui pembacaan BPM & RPM di layar setiap 2 detik setelah minimal 5 detik data terkumpul
            if (elapsedSec >= 5.0 && (elapsedSec - lastUpdateSec) >= 2.0) {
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

        tvHasilBpm.text = result.bpm?.toString() ?: getString(R.string.nilai_awal)
        tvHasilRpm.text = result.rpm?.toString() ?: getString(R.string.nilai_awal)

        Log.d(
            "VITAL_CALC",
            "Final=$isFinal | Durasi=${"%.1f".format(result.durationSec)}s | BPM=${result.bpm} | RPM=${result.rpm}"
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
        }
    }
}