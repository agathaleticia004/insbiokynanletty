package com.example.hrrateget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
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
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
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
            startTimestampNs = 0L
            latestHeartZ = 0f
            latestRespY = 0f
            tvStatus.text = getString(R.string.status_siap)
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilRpm.text = getString(R.string.nilai_awal)
        }
    }

    private fun mulaiPerekamanSensor() {
        accelerometer?.let { sensor ->
            startTimestampNs = 0L
            isRecording = true
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)

            tvStatus.text = getString(R.string.status_merekam)
            btnRekam.isEnabled = false
            btnStop.isEnabled = true
            btnStop.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#C7164B"))
            btnStop.setTextColor(Color.parseColor("#FBFCD2"))
            btnStop.text = "Stop"
        }
    }

    private fun hentikanPerekamanSensor(selesai: Boolean) {
        if (isRecording) {
            sensorManager.unregisterListener(this)
            isRecording = false
        }

        if (selesai) {
            tvStatus.text = getString(R.string.status_selesai)
        }
        btnRekam.isEnabled = true

        // Mengembalikan tampilan tombol Stop setelah dipencet
        btnStop.isEnabled = false
        btnStop.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#8FA8CE"))
        btnStop.setTextColor(Color.parseColor("#FFFFFF"))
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
        }
    }

    private fun aliranSinyalJantungZ(az: Float, waktuDetik: Double) {
        latestHeartZ = az
        Log.d("STREAM_HEART_Z", "t=${"%.3f".format(waktuDetik)}s | Z=${"%.4f".format(az)}")
        // Langkah 4: Data Z akan dimasukkan ke buffer deret waktu jantung di sini
    }

    private fun aliranSinyalNapasY(ay: Float, waktuDetik: Double) {
        latestRespY = ay
        Log.d("STREAM_RESP_Y", "t=${"%.3f".format(waktuDetik)}s | Y=${"%.4f".format(ay)}")
        // Langkah 4: Data Y akan dimasukkan ke buffer deret waktu respirasi di sini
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