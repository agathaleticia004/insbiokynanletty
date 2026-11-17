package com.example.hrrateget

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Modul DSP murni (Langkah 4, 5, dan 6):
 * - Buffer deret waktu berkapasitas tetap (circular buffer)
 * - Filter IIR Butterworth orde-2 (HPF 0.5 Hz untuk Z, LPF 0.5 Hz untuk Y)
 * - Deteksi puncak lokal AO (BPM) & turunan pertama titik balik napas (RPM)
 */
class SignalProcessor(
    private val maxSamples: Int = 750 // Kapasitas ~15 detik pada laju sampling ~50 Hz
) {
    // Langkah 4: Buffer deret waktu untuk stempel waktu, sumbu Z (jantung), dan sumbu Y (napas)
    private val timeBuffer = ArrayDeque<Double>(maxSamples)
    private val zBuffer = ArrayDeque<Float>(maxSamples)
    private val yBuffer = ArrayDeque<Float>(maxSamples)

    data class VitalResult(
        val bpm: Int?,
        val rpm: Int?,
        val durationSec: Double
    )

    fun addSample(timeSec: Double, zValue: Float, yValue: Float) {
        if (timeBuffer.size >= maxSamples) {
            timeBuffer.removeFirst()
            zBuffer.removeFirst()
            yBuffer.removeFirst()
        }
        timeBuffer.addLast(timeSec)
        zBuffer.addLast(zValue)
        yBuffer.addLast(yValue)
    }

    fun clear() {
        timeBuffer.clear()
        zBuffer.clear()
        yBuffer.clear()
    }

    fun sampleCount(): Int = timeBuffer.size

    fun getWindowDuration(): Double {
        if (timeBuffer.size < 2) return 0.0
        return timeBuffer.last() - timeBuffer.first()
    }

    /**
     * Mengeksekusi seluruh pipeline filter dan kalkulasi BPM & RPM pada window data saat ini.
     * Minimal membutuhkan durasi window >= 4 detik agar analisis domain waktu bermakna.
     */
    fun processWindow(): VitalResult {
        val n = timeBuffer.size
        val duration = getWindowDuration()
        if (n < 50 || duration < 4.0) {
            return VitalResult(null, null, duration)
        }

        val t = timeBuffer.toDoubleArray()
        val zRaw = DoubleArray(n) { zBuffer[it].toDouble() }
        val yRaw = DoubleArray(n) { yBuffer[it].toDouble() }

        // Hitung frekuensi sampling aktual (fs) dari selisih waktu sampel
        val fs = (n - 1) / duration

        // Langkah 5: Transkripsi koefisien filter IIR Butterworth orde-2 (fc = 0.5 Hz)
        val zFiltered = applyButterworthHighPass(zRaw, fs, cutoffHz = 0.5)
        val yFiltered = applyButterworthLowPass(yRaw, fs, cutoffHz = 0.5)

        // Langkah 6: Deteksi puncak AO (sumbu Z) & turunan pertama titik balik napas (sumbu Y)
        val bpm = calculateHeartRateBpm(t, zFiltered)
        val rpm = calculateRespiratoryRateRpm(t, yFiltered)

        return VitalResult(bpm, rpm, duration)
    }

    /**
     * Langkah 5a: Filter IIR Butterworth High-Pass Orde-2 (fc = 0.5 Hz) untuk sumbu Z
     * Menghilangkan komponen gravitasi DC (~9.8 m/s²) dan pergeseran lambat akibat napas.
     */
    private fun applyButterworthHighPass(x: DoubleArray, fs: Double, cutoffHz: Double): DoubleArray {
        val k = tan(PI * cutoffHz / fs)
        val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)

        val b0 = 1.0 * norm
        val b1 = -2.0 * norm
        val b2 = 1.0 * norm
        val a1 = 2.0 * (k * k - 1.0) * norm
        val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm

        val y = DoubleArray(x.size)
        // Inisialisasi kondisi tunak (steady-state) agar tidak terjadi lonjakan transien di awal
        var x1 = x[0]
        var x2 = x[0]
        var y1 = 0.0
        var y2 = 0.0

        for (i in x.indices) {
            val x0 = x[i]
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            y[i] = y0

            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
        }
        return y
    }

    /**
     * Langkah 5b: Filter IIR Butterworth Low-Pass Orde-2 (fc = 0.5 Hz) untuk sumbu Y
     * Meredam getaran jantung frekuensi tinggi dan menyisakan gelombang kemiringan napas.
     */
    private fun applyButterworthLowPass(x: DoubleArray, fs: Double, cutoffHz: Double): DoubleArray {
        val k = tan(PI * cutoffHz / fs)
        val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)

        val b0 = k * k * norm
        val b1 = 2.0 * b0
        val b2 = b0
        val a1 = 2.0 * (k * k - 1.0) * norm
        val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm

        val y = DoubleArray(x.size)
        var x1 = x[0]
        var x2 = x[0]
        var y1 = x[0]
        var y2 = x[0]

        for (i in x.indices) {
            val x0 = x[i]
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            y[i] = y0

            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
        }
        return y
    }

    /**
     * Langkah 6a: Local Peak Detection pada data sumbu Z terfilter
     * Menemukan puncak Aortic Valve Opening (AO) dan menghitung interval antar-puncak.
     */
    private fun calculateHeartRateBpm(t: DoubleArray, zFilt: DoubleArray): Int? {
        // Abaikan 0.5 detik pertama untuk menghindari sisa transien filter
        val startIndex = zFilt.indices.firstOrNull { t[it] - t[0] >= 0.5 } ?: 0
        if (zFilt.size - startIndex < 20) return null

        // Hitung ambang adaptif berdasarkan standar deviasi sinyal di dalam window
        var sumSq = 0.0
        var count = 0
        for (i in startIndex until zFilt.size) {
            sumSq += zFilt[i] * zFilt[i]
            count++
        }
        val rms = sqrt(sumSq / count)
        val threshold = 0.75 * rms

        val peakTimes = mutableListOf<Double>()
        val minRefractorySec = 0.35 // Batas atas fisiologis ~171 BPM (mencegah double-counting)

        for (i in (startIndex + 1) until (zFilt.size - 1)) {
            val isLocalMax = zFilt[i] > zFilt[i - 1] && zFilt[i] >= zFilt[i + 1]
            if (isLocalMax && zFilt[i] > threshold) {
                if (peakTimes.isEmpty()) {
                    peakTimes.add(t[i])
                } else {
                    val dt = t[i] - peakTimes.last()
                    if (dt >= minRefractorySec) {
                        peakTimes.add(t[i])
                    } else if (zFilt[i] > getValueAtTime(t, zFilt, peakTimes.last())) {
                        // Ganti puncak sebelumnya jika ditemukan puncak AO yang lebih tinggi dalam jendela refrakter
                        peakTimes[peakTimes.lastIndex] = t[i]
                    }
                }
            }
        }

        if (peakTimes.size < 2) return null

        // Hitung rata-rata interval antar-puncak (IBI) yang valid (40 - 170 BPM)
        val intervals = mutableListOf<Double>()
        for (k in 1 until peakTimes.size) {
            val ibi = peakTimes[k] - peakTimes[k - 1]
            if (ibi in 0.35..1.50) {
                intervals.add(ibi)
            }
        }

        if (intervals.isEmpty()) return null
        val meanIbi = intervals.average()
        return (60.0 / meanIbi).roundToInt()
    }

    /**
     * Langkah 6b: Komputasi turunan pertama (first derivative) pada sumbu Y terfilter
     * Mendeteksi titik balik kemiringan (zero-crossing turunan dari + ke -) antara inhalasi & ekshalasi.
     */
    private fun calculateRespiratoryRateRpm(t: DoubleArray, yFilt: DoubleArray): Int? {
        val startIndex = yFilt.indices.firstOrNull { t[it] - t[0] >= 0.5 } ?: 0
        if (yFilt.size - startIndex < 30) return null

        // Hitung turunan pertama dy/dt
        val derivative = DoubleArray(yFilt.size)
        for (i in 1 until yFilt.size) {
            val dt = (t[i] - t[i - 1]).coerceAtLeast(1e-4)
            derivative[i] = (yFilt[i] - yFilt[i - 1]) / dt
        }

        // Deteksi titik balik puncak inspirasi (perubahan gradien dari positif ke negatif)
        val inhalePeakTimes = mutableListOf<Double>()
        val minBreathPeriodSec = 1.8 // Maksimal ~33 RPM

        for (i in (startIndex + 1) until derivative.size) {
            val isTurningPointPeak = derivative[i - 1] > 0.0 && derivative[i] <= 0.0
            if (isTurningPointPeak) {
                if (inhalePeakTimes.isEmpty() || (t[i] - inhalePeakTimes.last()) >= minBreathPeriodSec) {
                    inhalePeakTimes.add(t[i])
                }
            }
        }

        if (inhalePeakTimes.size < 2) return null

        // Hitung rata-rata periode 1 siklus napas penuh (6 - 33 RPM)
        val breathCycles = mutableListOf<Double>()
        for (k in 1 until inhalePeakTimes.size) {
            val period = inhalePeakTimes[k] - inhalePeakTimes[k - 1]
            if (period in 1.8..10.0) {
                breathCycles.add(period)
            }
        }

        if (breathCycles.isEmpty()) return null
        val meanPeriod = breathCycles.average()
        return (60.0 / meanPeriod).roundToInt()
    }

    private fun getValueAtTime(t: DoubleArray, values: DoubleArray, targetTime: Double): Double {
        val idx = t.indexOfFirst { it >= targetTime }
        return if (idx >= 0) values[idx] else 0.0
    }
}