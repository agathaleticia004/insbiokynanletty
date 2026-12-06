package com.example.hrrateget

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

class SignalProcessor(private val maxSamples: Int = 2500) {

    enum class SignalQuality {
        GOOD,
        INSUFFICIENT_DATA,
        LOW_SIGNAL_OR_NO_CONTACT,
        MOTION_ARTIFACT_OVERLOAD
    }

    enum class RateStatus {
        NORMAL,
        BELOW_RANGE,
        ABOVE_RANGE,
        INVALID
    }

    data class ProcessResult(
        val quality: SignalQuality,
        val durationSec: Double,
        val bpm: Int?,
        val bpmStatus: RateStatus,
        val rpm: Int?,
        val rpmStatus: RateStatus
    )

    companion object {
        // Batas penyimpanan buffer berbasis waktu (detik) agar konsisten di 50 Hz maupun 100+ Hz
        private const val MAX_BUFFER_DURATION_SEC = 25.0

        // Parameter kesesuaian ANSI/AAMI EC13:2002 & IEC 60601-2-27 (Klausul 4.2.7 & 4.2.8.4-4.2.8.6)
        private const val MIN_VALID_BPM = 30
        private const val MAX_VALID_BPM = 200
        private const val REFRACTORY_MAX_BPM = 215 // Periode refrakter ~0,279 detik untuk mencegah double-counting S1/S2
        private const val BPM_SUBWINDOW_SEC = 8.0   // Window evaluasi <= 10 detik untuk Time to Alarm

        // Parameter deteksi artefak gerakan & kualitas sinyal (Klausul 4.2 & 4.2.9.1)
        private const val MOTION_OVERLOAD_WINDOW_SEC = 4.0
        private const val MOTION_OVERLOAD_THRESHOLD = 2.5 // m/s^2
        private const val MIN_HEART_SIGNAL_RMS = 0.015
        private const val MIN_WINDOW_DURATION_SEC = 4.0

        // Parameter respirasi sumbu-Y (acuan rentang monitor dewasa IEC 60601-2-49)
        private const val RPM_SUBWINDOW_SEC = 15.0
        private const val MIN_RESP_DURATION_SEC = 6.0
        private const val MIN_VALID_RPM = 4
        private const val MAX_VALID_RPM = 60
        private const val MIN_RESP_SIGNAL_RMS = 0.008

        // Frekuensi cutoff filter IIR Butterworth (Hz)
        private const val HEART_HPF_CUTOFF_HZ = 0.5
        private const val HEART_LPF_CUTOFF_HZ = 15.0
        private const val HEART_ENVELOPE_LPF_HZ = 3.2 // LPF amplop energi SCG (~192 BPM)
        private const val RESP_HPF_CUTOFF_HZ = 0.08
        private const val RESP_LPF_CUTOFF_HZ = 1.1   // Mendukung laju napas hingga 60 RPM (1,0 Hz)
    }

    private data class RawSample(
        val timestampSec: Double,
        val rawZ: Double,
        val rawY: Double
    )

    private val samples = ArrayDeque<RawSample>()

    // Flag penguncian sinyal untuk mencegah false alarm sebelum pola vital valid terkunci
    private var hasLockedHeartSignal = false
    private var hasLockedRespSignal = false

    /**
     * Menghapus seluruh buffer sampel dan mereset status penguncian sinyal HR & RR.
     */
    fun clear() {
        samples.clear()
        hasLockedHeartSignal = false
        hasLockedRespSignal = false
    }

    /**
     * Menambahkan sampel akselerometer baru dengan timestamp dalam detik (elapsedSec).
     */
    fun addSample(timestampSec: Double, rawZ: Float, rawY: Float) {
        samples.addLast(
            RawSample(
                timestampSec = timestampSec,
                rawZ = rawZ.toDouble(),
                rawY = rawY.toDouble()
            )
        )
        while (samples.isNotEmpty() && (timestampSec - samples.first().timestampSec) > MAX_BUFFER_DURATION_SEC) {
            samples.removeFirst()
        }
        while (samples.size > maxSamples) {
            samples.removeFirst()
        }
    }

    /**
     * Mengembalikan durasi total sampel yang tersimpan dalam buffer (detik).
     */
    fun getWindowDuration(): Double {
        if (samples.size < 2) return 0.0
        return (samples.last().timestampSec - samples.first().timestampSec).coerceAtLeast(0.0)
    }

    /**
     * Memproses window sinyal aktif untuk menghasilkan kualitas sinyal, BPM, dan RPM.
     */
    fun processWindow(): ProcessResult {
        val durationSec = getWindowDuration()
        if (samples.size < 20 || durationSec < MIN_WINDOW_DURATION_SEC) {
            return ProcessResult(
                quality = SignalQuality.INSUFFICIENT_DATA,
                durationSec = durationSec,
                bpm = null,
                bpmStatus = RateStatus.INVALID,
                rpm = null,
                rpmStatus = RateStatus.INVALID
            )
        }

        val fs = ((samples.size - 1) / durationSec).coerceIn(10.0, 250.0)
        val times = DoubleArray(samples.size) { samples[it].timestampSec }
        val zRaw = DoubleArray(samples.size) { samples[it].rawZ }
        val yRaw = DoubleArray(samples.size) { samples[it].rawY }

        // Hilangkan komponen DC awal (gravitasi statis) sebelum pemfilteran
        val zMean = zRaw.average()
        val yMean = yRaw.average()
        val zCentered = DoubleArray(samples.size) { zRaw[it] - zMean }
        val yCentered = DoubleArray(samples.size) { yRaw[it] - yMean }

        // 1. Filter dinamis zero-phase untuk deteksi artefak gerakan (HPF 0.5 Hz pada sumbu-Z dan sumbu-Y)
        val dynZ = applyZeroPhaseButterworth2ndOrder(zCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true)
        val dynY = applyZeroPhaseButterworth2ndOrder(yCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true)

        val latestTime = times.last()
        val overloadStart = latestTime - MOTION_OVERLOAD_WINDOW_SEC
        for (i in times.indices.reversed()) {
            if (times[i] < overloadStart) break
            val mag = sqrt(dynZ[i] * dynZ[i] + dynY[i] * dynY[i])
            if (mag > MOTION_OVERLOAD_THRESHOLD) {
                hasLockedHeartSignal = false
                hasLockedRespSignal = false
                return ProcessResult(
                    quality = SignalQuality.MOTION_ARTIFACT_OVERLOAD,
                    durationSec = durationSec,
                    bpm = null,
                    bpmStatus = RateStatus.INVALID,
                    rpm = null,
                    rpmStatus = RateStatus.INVALID
                )
            }
        }

        // 2. Bandpass zero-phase (0.5 - 15 Hz) untuk kanal SCG sumbu-Z
        val scgFiltered = applyZeroPhaseButterworth2ndOrder(dynZ, fs, HEART_LPF_CUTOFF_HZ, highPass = false)

        val bpmStartTime = latestTime - BPM_SUBWINDOW_SEC
        var bpmStartIdx = 0
        while (bpmStartIdx < times.size && times[bpmStartIdx] < bpmStartTime) {
            bpmStartIdx++
        }
        val bpmWindowLen = times.size - bpmStartIdx
        if (bpmWindowLen < 10) {
            return ProcessResult(
                quality = SignalQuality.INSUFFICIENT_DATA,
                durationSec = durationSec,
                bpm = null,
                bpmStatus = RateStatus.INVALID,
                rpm = null,
                rpmStatus = RateStatus.INVALID
            )
        }

        val scgSub = scgFiltered.copyOfRange(bpmStartIdx, times.size)
        val timeSub = times.copyOfRange(bpmStartIdx, times.size)

        val meanSubZ = scgSub.average()
        var sumSqZ = 0.0
        for (v in scgSub) {
            val d = v - meanSubZ
            sumSqZ += d * d
        }
        val rmsZ = sqrt(sumSqZ / scgSub.size)

        // Jika RMS di bawah ambang kontak dada, reset lock dan tandai kontak lemah
        if (rmsZ < MIN_HEART_SIGNAL_RMS) {
            hasLockedHeartSignal = false
            hasLockedRespSignal = false
            return ProcessResult(
                quality = SignalQuality.LOW_SIGNAL_OR_NO_CONTACT,
                durationSec = durationSec,
                bpm = null,
                bpmStatus = RateStatus.INVALID,
                rpm = null,
                rpmStatus = RateStatus.INVALID
            )
        }

        val (bpm, bpmStatus) = computeHeartRate(scgSub, timeSub, fs)

        // 3. Bandpass zero-phase (0.08 - 1.1 Hz) untuk kanal respirasi sumbu-Y
        val respHp = applyZeroPhaseButterworth2ndOrder(yCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true)
        val respFiltered = applyZeroPhaseButterworth2ndOrder(respHp, fs, RESP_LPF_CUTOFF_HZ, highPass = false)

        val (rpm, rpmStatus) = computeRespirationRate(respFiltered, times, latestTime)

        return ProcessResult(
            quality = SignalQuality.GOOD,
            durationSec = durationSec,
            bpm = bpm,
            bpmStatus = bpmStatus,
            rpm = rpm,
            rpmStatus = rpmStatus
        )
    }

    private fun computeHeartRate(
        scgSub: DoubleArray,
        timeSub: DoubleArray,
        fs: Double
    ): Pair<Int?, RateStatus> {
        // Ekstraksi amplop energi SCG: kuadratkan sinyal lalu haluskan dengan LPF 3.2 Hz
        // agar kompleks sistolik (S1) menjadi satu puncak tunggal dan meredam sub-puncak diastolik (S2)
        val squaredEnergy = DoubleArray(scgSub.size) { scgSub[it] * scgSub[it] }
        val envelope = applyZeroPhaseButterworth2ndOrder(
            squaredEnergy,
            fs,
            HEART_ENVELOPE_LPF_HZ,
            highPass = false
        )

        val sortedEnv = envelope.sortedArray()
        val medianEnv = sortedEnv[sortedEnv.size / 2]
        val p85Env = sortedEnv[(sortedEnv.size * 0.85).toInt().coerceIn(0, sortedEnv.lastIndex)]
        val minEnergyFloor = (MIN_HEART_SIGNAL_RMS * MIN_HEART_SIGNAL_RMS) * 0.5
        val threshold = medianEnv + max(0.35 * (p85Env - medianEnv), minEnergyFloor)

        val minPeakDistanceSec = 60.0 / REFRACTORY_MAX_BPM
        val peakTimes = mutableListOf<Double>()

        for (i in 1 until envelope.size - 1) {
            val prev = envelope[i - 1]
            val curr = envelope[i]
            val next = envelope[i + 1]

            if (curr > threshold && curr >= prev && curr > next) {
                val t = timeSub[i]
                if (peakTimes.isEmpty() || (t - peakTimes.last()) >= minPeakDistanceSec) {
                    peakTimes.add(t)
                }
            }
        }

        if (peakTimes.size < 2) {
            return if (hasLockedHeartSignal) {
                Pair(0, RateStatus.BELOW_RANGE)
            } else {
                Pair(null, RateStatus.INVALID)
            }
        }

        val intervals = mutableListOf<Double>()
        for (i in 1 until peakTimes.size) {
            val dt = peakTimes[i] - peakTimes[i - 1]
            if (dt >= minPeakDistanceSec) {
                intervals.add(dt)
            }
        }

        if (intervals.isEmpty()) {
            return if (hasLockedHeartSignal) {
                Pair(0, RateStatus.BELOW_RANGE)
            } else {
                Pair(null, RateStatus.INVALID)
            }
        }

        val rawBpm = (60.0 / median(intervals)).roundToInt()
        return when {
            rawBpm < MIN_VALID_BPM -> {
                if (hasLockedHeartSignal) {
                    Pair(rawBpm, RateStatus.BELOW_RANGE)
                } else {
                    Pair(null, RateStatus.INVALID)
                }
            }
            rawBpm > MAX_VALID_BPM -> {
                hasLockedHeartSignal = true
                Pair(rawBpm, RateStatus.ABOVE_RANGE)
            }
            else -> {
                hasLockedHeartSignal = true
                Pair(rawBpm, RateStatus.NORMAL)
            }
        }
    }

    private fun computeRespirationRate(
        respFiltered: DoubleArray,
        times: DoubleArray,
        latestTime: Double
    ): Pair<Int?, RateStatus> {
        val rpmStartTime = latestTime - RPM_SUBWINDOW_SEC
        var startIdx = 0
        while (startIdx < times.size && times[startIdx] < rpmStartTime) {
            startIdx++
        }

        val subLen = times.size - startIdx
        if (subLen < 15) return Pair(null, RateStatus.INVALID)

        val respDuration = times.last() - times[startIdx]
        if (respDuration < MIN_RESP_DURATION_SEC) {
            return Pair(null, RateStatus.INVALID)
        }

        val respSub = respFiltered.copyOfRange(startIdx, times.size)
        val timeSub = times.copyOfRange(startIdx, times.size)

        val meanY = respSub.average()
        var sumSqY = 0.0
        for (v in respSub) {
            val d = v - meanY
            sumSqY += d * d
        }
        val rmsY = sqrt(sumSqY / respSub.size)

        if (rmsY < MIN_RESP_SIGNAL_RMS) {
            return if (hasLockedRespSignal) {
                // Sinyal napas sebelumnya sudah terkunci lalu menghilang -> indikasi bradipnea / apnea
                Pair(0, RateStatus.BELOW_RANGE)
            } else {
                Pair(null, RateStatus.INVALID)
            }
        }

        val sortedResp = respSub.sortedArray()
        val medianY = sortedResp[sortedResp.size / 2]
        val p85Y = sortedResp[(sortedResp.size * 0.85).toInt().coerceIn(0, sortedResp.lastIndex)]
        val threshold = medianY + max(0.40 * (p85Y - medianY), 0.45 * rmsY)

        val minBreathDistanceSec = 60.0 / MAX_VALID_RPM
        val breathTimes = mutableListOf<Double>()

        for (i in 1 until respSub.size - 1) {
            val prev = respSub[i - 1]
            val curr = respSub[i]
            val next = respSub[i + 1]

            if (curr > threshold && curr >= prev && curr > next) {
                val t = timeSub[i]
                if (breathTimes.isEmpty() || (t - breathTimes.last()) >= minBreathDistanceSec) {
                    breathTimes.add(t)
                }
            }
        }

        if (breathTimes.size < 2) {
            return if (hasLockedRespSignal) {
                Pair(0, RateStatus.BELOW_RANGE)
            } else {
                Pair(null, RateStatus.INVALID)
            }
        }

        val intervals = mutableListOf<Double>()
        for (i in 1 until breathTimes.size) {
            val dt = breathTimes[i] - breathTimes[i - 1]
            if (dt >= minBreathDistanceSec) {
                intervals.add(dt)
            }
        }

        if (intervals.isEmpty()) {
            return if (hasLockedRespSignal) {
                Pair(0, RateStatus.BELOW_RANGE)
            } else {
                Pair(null, RateStatus.INVALID)
            }
        }

        val rawRpm = (60.0 / median(intervals)).roundToInt()
        return when {
            rawRpm < MIN_VALID_RPM -> {
                if (hasLockedRespSignal) {
                    Pair(rawRpm, RateStatus.BELOW_RANGE)
                } else {
                    Pair(null, RateStatus.INVALID)
                }
            }
            rawRpm > MAX_VALID_RPM -> {
                hasLockedRespSignal = true
                Pair(rawRpm, RateStatus.ABOVE_RANGE)
            }
            else -> {
                hasLockedRespSignal = true
                Pair(rawRpm, RateStatus.NORMAL)
            }
        }
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[mid - 1] + sorted[mid]) / 2.0
        } else {
            sorted[mid]
        }
    }

    /**
     * Filter IIR Butterworth orde-2 Zero-Phase (forward-backward) dengan odd-reflective edge padding
     * untuk menghilangkan pergeseran fasa dan menekan transien awal filter.
     */
    private fun applyZeroPhaseButterworth2ndOrder(
        input: DoubleArray,
        fs: Double,
        cutoffHz: Double,
        highPass: Boolean
    ): DoubleArray {
        if (input.size < 4) return input.copyOf()

        val padLen = minOf(input.size - 1, (3.0 * fs).roundToInt().coerceAtLeast(4))
        val padded = DoubleArray(input.size + 2 * padLen)

        // Pencerminan tepi kiri (odd reflection)
        val firstVal = input[0]
        for (i in 0 until padLen) {
            padded[i] = 2.0 * firstVal - input[padLen - i]
        }

        // Sinyal utama
        for (i in input.indices) {
            padded[padLen + i] = input[i]
        }

        // Pencerminan tepi kanan (odd reflection)
        val lastVal = input.last()
        val lastIdx = input.lastIndex
        for (i in 0 until padLen) {
            padded[padLen + input.size + i] = 2.0 * lastVal - input[lastIdx - 1 - i]
        }

        val forward = runButterworth2ndOrder(padded, fs, cutoffHz, highPass)
        forward.reverse()
        val backward = runButterworth2ndOrder(forward, fs, cutoffHz, highPass)
        backward.reverse()

        return backward.copyOfRange(padLen, padLen + input.size)
    }

    /**
     * Filter IIR Butterworth orde-2 satu arah (Direct Form II Transposed)
     * dengan inisialisasi state steady-state pada sampel awal.
     */
    private fun runButterworth2ndOrder(
        input: DoubleArray,
        fs: Double,
        cutoffHz: Double,
        highPass: Boolean
    ): DoubleArray {
        val output = DoubleArray(input.size)
        if (input.isEmpty()) return output

        val safeCutoff = cutoffHz.coerceIn(0.05, 0.45 * fs)
        val k = tan(PI * safeCutoff / fs)
        val q = 0.7071067811865476 // 1 / sqrt(2)
        val k2 = k * k
        val norm = 1.0 / (1.0 + k / q + k2)

        val b0: Double
        val b1: Double
        val b2: Double
        if (highPass) {
            b0 = norm
            b1 = -2.0 * norm
            b2 = norm
        } else {
            b0 = k2 * norm
            b1 = 2.0 * b0
            b2 = b0
        }
        val a1 = 2.0 * (k2 - 1.0) * norm
        val a2 = (1.0 - k / q + k2) * norm

        // Inisialisasi state steady-state untuk nilai input[0] agar tidak terjadi lonjakan step
        val x0 = input[0]
        val y0 = if (highPass) 0.0 else x0
        var z2 = b2 * x0 - a2 * y0
        var z1 = b1 * x0 - a1 * y0 + z2

        for (i in input.indices) {
            val x = input[i]
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            output[i] = y
        }
        return output
    }
}