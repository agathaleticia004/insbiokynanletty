package com.example.hrrateget

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Modul DSP (Diselaraskan dengan kriteria Heart Rate Meter ANSI/AAMI EC13):
 * - Circular buffer 15 detik (~750 sampel @ 50 Hz)
 * - Filter IIR Butterworth orde-2:
 *   * Sumbu Z (SCG): Bandpass 0.5 - 15 Hz (HPF 0.5 Hz + LPF 15 Hz)
 *   * Sumbu Y (Respirasi): LPF 0.5 Hz
 * - Rentang ukur 30 - 200 BPM (dengan deteksi anti-aliasing hingga 300 BPM)
 * - Deteksi cardiac standstill (80 -> 0 BPM), penolakan noise floor awal, & artefak gerakan
 */
class SignalProcessor(
    private val maxSamples: Int = 750 // Kapasitas ~15 detik pada laju sampling ~50 Hz
) {
    companion object {
        // Batas standar ANSI/AAMI EC13 Klausul 4.2.7
        const val MIN_VALID_BPM = 30
        const val MAX_VALID_BPM = 200
        const val ANTI_ALIAS_MAX_BPM = 300

        // Ambang noise floor absolut untuk mencegah false-trigger saat ponsel diam di meja (Klausul 4.2.6.1)
        private const val MIN_SCG_RMS_THRESHOLD = 0.015  // m/s^2 (getaran mikro SCG dada)
        private const val MIN_RESP_RMS_THRESHOLD = 0.008 // m/s^2 (kemiringan napas)

        // Batas saturasi / artefak gerakan berlebih (Klausul 4.2 & 4.2.9.1)
        private const val MAX_SCG_PEAK_OVERLOAD = 2.5    // m/s^2

        // Sub-window 8 detik untuk BPM agar step-response <= 10 detik (Klausul 4.2.8.4 - 4.2.8.6)
        private const val BPM_SUBWINDOW_SEC = 8.0
    }

    enum class SignalQuality {
        OK,
        INSUFFICIENT_DATA,
        LOW_SIGNAL_OR_NO_CONTACT,
        MOTION_ARTIFACT_OVERLOAD
    }

    enum class RateStatus {
        NORMAL,
        BELOW_RANGE, // < 30 BPM (termasuk standstill 0 BPM setelah sinyal terkunci)
        ABOVE_RANGE, // > 200 BPM (terdeteksi 201 - 300 BPM)
        INVALID
    }

    data class VitalResult(
        val bpm: Int?,
        val rpm: Int?,
        val durationSec: Double,
        val quality: SignalQuality,
        val bpmStatus: RateStatus
    )

    private val timeBuffer = ArrayDeque<Double>(maxSamples)
    private val zBuffer = ArrayDeque<Float>(maxSamples)
    private val yBuffer = ArrayDeque<Float>(maxSamples)
    private var hasLockedHeartSignal = false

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
        hasLockedHeartSignal = false
    }

    fun sampleCount(): Int = timeBuffer.size

    fun getWindowDuration(): Double {
        if (timeBuffer.size < 2) return 0.0
        return timeBuffer.last() - timeBuffer.first()
    }

    fun processWindow(): VitalResult {
        val n = timeBuffer.size
        val duration = getWindowDuration()

        if (n < 50 || duration < 4.0) {
            return VitalResult(
                bpm = null,
                rpm = null,
                durationSec = duration,
                quality = SignalQuality.INSUFFICIENT_DATA,
                bpmStatus = RateStatus.INVALID
            )
        }

        val t = timeBuffer.toDoubleArray()
        val zRaw = DoubleArray(n) { zBuffer[it].toDouble() }
        val yRaw = DoubleArray(n) { yBuffer[it].toDouble() }
        val fs = (n - 1) / duration

        // Bandpass Butterworth orde-2 (0.5 - 15 Hz) untuk Z agar meredam puncak ganda S2 & derau tinggi
        val zHighPassed = applyButterworthHighPass(zRaw, fs, cutoffHz = 0.5)
        val zFiltered = if (fs > 32.0) {
            applyButterworthLowPass(zHighPassed, fs, cutoffHz = 15.0)
        } else {
            zHighPassed
        }

        // Low-pass Butterworth orde-2 (0.5 Hz) untuk Y (respirasi)
        val yFiltered = applyButterworthLowPass(yRaw, fs, cutoffHz = 0.5)

        // Cek artefak gerakan / saturasi pada 4 detik terakhir
        if (isMotionOverload(t, zFiltered)) {
            return VitalResult(
                bpm = null,
                rpm = null,
                durationSec = duration,
                quality = SignalQuality.MOTION_ARTIFACT_OVERLOAD,
                bpmStatus = RateStatus.INVALID
            )
        }

        val (bpm, bpmStatus, hasValidHeartSignal) = calculateHeartRateBpm(t, zFiltered)
        val rpm = calculateRespiratoryRateRpm(t, yFiltered)

        val quality = if (!hasValidHeartSignal && rpm == null) {
            SignalQuality.LOW_SIGNAL_OR_NO_CONTACT
        } else {
            SignalQuality.OK
        }

        return VitalResult(
            bpm = bpm,
            rpm = rpm,
            durationSec = duration,
            quality = quality,
            bpmStatus = bpmStatus
        )
    }

    private fun isMotionOverload(t: DoubleArray, zFilt: DoubleArray): Boolean {
        val tEnd = t.last()
        val checkStart = zFilt.indices.firstOrNull { (tEnd - t[it]) <= 4.0 } ?: 0
        for (i in checkStart until zFilt.size) {
            if (abs(zFilt[i]) > MAX_SCG_PEAK_OVERLOAD) {
                return true
            }
        }
        return false
    }

    private fun applyButterworthHighPass(x: DoubleArray, fs: Double, cutoffHz: Double): DoubleArray {
        val k = tan(PI * cutoffHz / fs)
        val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)

        val b0 = 1.0 * norm
        val b1 = -2.0 * norm
        val b2 = 1.0 * norm
        val a1 = 2.0 * (k * k - 1.0) * norm
        val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm

        val y = DoubleArray(x.size)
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
     * Kalkulasi BPM pada sub-window 8 detik terakhir:
     * - Mendeteksi puncak hingga 300 BPM (IBI >= 0.20 s) untuk mencegah aliasing.
     * - Membedakan kontak awal (INVALID) vs kehilangan detak / standstill (BELOW_RANGE, 0 BPM).
     */
    private fun calculateHeartRateBpm(
        t: DoubleArray,
        zFilt: DoubleArray
    ): Triple<Int?, RateStatus, Boolean> {
        val transientCutIndex = zFilt.indices.firstOrNull { t[it] - t[0] >= 0.5 } ?: 0
        val subWindowStartTime = (t.last() - BPM_SUBWINDOW_SEC).coerceAtLeast(t[transientCutIndex])
        val startIndex = zFilt.indices.firstOrNull { t[it] >= subWindowStartTime } ?: transientCutIndex

        if (zFilt.size - startIndex < 20) {
            return Triple(null, RateStatus.INVALID, false)
        }

        var sumSq = 0.0
        var count = 0
        for (i in startIndex until zFilt.size) {
            sumSq += zFilt[i] * zFilt[i]
            count++
        }
        val rms = sqrt(sumSq / count)

        // Jika sinyal turun di bawah noise floor:
        // - Sudah pernah terkunci -> indikasi standstill / bradikardia ekstrem (< 30 BPM)
        // - Belum pernah terkunci -> ponsel belum menempel di dada
        if (rms < MIN_SCG_RMS_THRESHOLD) {
            return if (hasLockedHeartSignal) {
                Triple(0, RateStatus.BELOW_RANGE, true)
            } else {
                Triple(null, RateStatus.INVALID, false)
            }
        }

        val threshold = maxOf(0.75 * rms, MIN_SCG_RMS_THRESHOLD)
        val peakIndices = mutableListOf<Int>()
        val minRefractorySec = 60.0 / ANTI_ALIAS_MAX_BPM // 0.20 detik = 300 BPM

        for (i in (startIndex + 1) until (zFilt.size - 1)) {
            val isLocalMax = zFilt[i] > zFilt[i - 1] && zFilt[i] >= zFilt[i + 1]
            if (isLocalMax && zFilt[i] > threshold) {
                if (peakIndices.isEmpty()) {
                    peakIndices.add(i)
                } else {
                    val lastIdx = peakIndices.last()
                    val dt = t[i] - t[lastIdx]
                    if (dt >= minRefractorySec) {
                        peakIndices.add(i)
                    } else if (zFilt[i] > zFilt[lastIdx]) {
                        peakIndices[peakIndices.lastIndex] = i
                    }
                }
            }
        }

        if (peakIndices.size < 2) {
            return Triple(if (hasLockedHeartSignal) 0 else null, RateStatus.BELOW_RANGE, true)
        }

        // Rentang IBI valid: 0.20 s (300 BPM) hingga 2.00 s (30 BPM)
        val intervals = mutableListOf<Double>()
        for (k in 1 until peakIndices.size) {
            val ibi = t[peakIndices[k]] - t[peakIndices[k - 1]]
            if (ibi in 0.20..2.00) {
                intervals.add(ibi)
            }
        }

        if (intervals.isEmpty()) {
            return Triple(if (hasLockedHeartSignal) 0 else null, RateStatus.BELOW_RANGE, true)
        }

        hasLockedHeartSignal = true
        val rawBpm = (60.0 / intervals.average()).roundToInt()

        return when {
            rawBpm < MIN_VALID_BPM -> Triple(MIN_VALID_BPM, RateStatus.BELOW_RANGE, true)
            rawBpm > MAX_VALID_BPM -> Triple(MAX_VALID_BPM, RateStatus.ABOVE_RANGE, true)
            else -> Triple(rawBpm, RateStatus.NORMAL, true)
        }
    }

    /**
     * Kalkulasi RPM pada seluruh window (hingga 15 detik) dengan filter noise floor & ambang puncak.
     */
    private fun calculateRespiratoryRateRpm(t: DoubleArray, yFilt: DoubleArray): Int? {
        val startIndex = yFilt.indices.firstOrNull { t[it] - t[0] >= 0.5 } ?: 0
        if (yFilt.size - startIndex < 30) return null

        var sum = 0.0
        var count = 0
        for (i in startIndex until yFilt.size) {
            sum += yFilt[i]
            count++
        }
        val meanY = sum / count

        var sumSqAc = 0.0
        for (i in startIndex until yFilt.size) {
            val diff = yFilt[i] - meanY
            sumSqAc += diff * diff
        }
        val acRms = sqrt(sumSqAc / count)
        if (acRms < MIN_RESP_RMS_THRESHOLD) return null

        val derivative = DoubleArray(yFilt.size)
        for (i in 1 until yFilt.size) {
            val dt = (t[i] - t[i - 1]).coerceAtLeast(1e-4)
            derivative[i] = (yFilt[i] - yFilt[i - 1]) / dt
        }

        val inhalePeakTimes = mutableListOf<Double>()
        val minBreathPeriodSec = 1.8 // Maksimal ~33 RPM
        val minPeakProminence = 0.5 * acRms

        for (i in (startIndex + 1) until derivative.size) {
            val isTurningPointPeak = derivative[i - 1] > 0.0 && derivative[i] <= 0.0
            val peakAmplitude = max(yFilt[i - 1], yFilt[i]) - meanY
            if (isTurningPointPeak && peakAmplitude > minPeakProminence) {
                if (inhalePeakTimes.isEmpty() || (t[i] - inhalePeakTimes.last()) >= minBreathPeriodSec) {
                    inhalePeakTimes.add(t[i])
                }
            }
        }

        if (inhalePeakTimes.size < 2) return null

        val breathCycles = mutableListOf<Double>()
        for (k in 1 until inhalePeakTimes.size) {
            val period = inhalePeakTimes[k] - inhalePeakTimes[k - 1]
            if (period in 1.8..10.0) { // Rentang fisiologis 6 - 33 RPM
                breathCycles.add(period)
            }
        }

        if (breathCycles.isEmpty()) return null
        return (60.0 / breathCycles.average()).roundToInt()
    }
}