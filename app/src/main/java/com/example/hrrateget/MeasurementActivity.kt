package com.example.hrrateget

import android.content.res.ColorStateList
import android.graphics.Color
import android.content.Context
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
            tvStatus.text = getString(R.string.status_siap)
            tvHasilBpm.text = getString(R.string.nilai_awal)
            tvHasilRpm.text = getString(R.string.nilai_awal)
        }
    }

    private fun mulaiPerekamanSensor() {
        accelerometer?.let { sensor ->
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
            val ax = event.values[0] // Sumbu X
            val ay = event.values[1] // Sumbu Y
            val az = event.values[2] // Sumbu Z
            val timestampNs = event.timestamp

            Log.d(
                "ACCEL_MEMS",
                "t=$timestampNs | X=${"%.3f".format(ax)}, Y=${"%.3f".format(ay)}, Z=${"%.3f".format(az)}"
            )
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