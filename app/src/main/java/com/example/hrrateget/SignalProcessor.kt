package com.example.hrrateget

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

class SignalProcessor(private val maxSamples: Int = 3000) {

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
        // Frekuensi cuplik seragam hasil interpolasi linear (50 Hz sesuai Nayak & Bolic 2024)
        private const val TARGET_SAMPLE_RATE_HZ = 50.0

        // Batas penyimpanan buffer optimal 25 detik (Romano et al., Biosensors 2022)
        private const val MAX_BUFFER_DURATION_SEC = 25.0

        // Parameter kesesuaian ANSI/AAMI EC13:2002 & IEC 60601-2-27 (Klausul 4.2.7 & 4.2.8.4-4.2.8.6)
        private const val MIN_VALID_BPM = 30
        private const val MAX_VALID_BPM = 200
        private const val REFRACTORY_MAX_BPM = 215 // Periode refrakter ~0,279 detik untuk mencegah double-counting S1/S2
        private const val BPM_SUBWINDOW_SEC = 8.0 // Window evaluasi <= 10 detik untuk Time to Alarm

        // Parameter deteksi artefak gerakan, posisi telentang, & kualitas sinyal (SQI Nayak & Bolic 2024)
        private const val MOTION_OVERLOAD_WINDOW_SEC = 4.0
        private const val MOTION_OVERLOAD_THRESHOLD = 2.5 // m/s^2
        private const val MOTION_HPF_CUTOFF_HZ = 0.5
        private const val MIN_SUPINE_Z_GRAVITY = 7.0 // m/s^2 (~cos 45 deg, memastikan ponsel mendatar di dada)
        private const val MIN_HEART_SIGNAL_RMS = 0.015 // m/s^2 (SCG)
        private const val MIN_GCG_SIGNAL_RMS = 0.0025 // rad/s (GCG)
        private const val MIN_CARDIAC_POWER_RATIO = 0.06
        private const val MAX_VALID_IBI_CV = 0.35 // Batas koefisien variasi IBI agar derau tidak terbaca sebagai detak
        private const val MIN_WINDOW_DURATION_SEC = 4.0

        // Parameter respirasi sumbu-Y (acuan monitor dewasa IEC 60601-2-49 / IEC 80601-2-49)
        private const val RPM_SUBWINDOW_SEC = 25.0
        private const val MIN_RESP_DURATION_SEC = 15.0
        private const val MIN_VALID_RPM = 4
        private const val MAX_VALID_RPM = 60
        private const val MIN_RESP_SIGNAL_RMS = 0.008 // m/s^2 (ARG)
        private const val MIN_GRG_SIGNAL_RMS = 0.0015 // rad/s (GRG)
        private const val MAX_VALID_IBRI_CV = 0.40

        // Frekuensi cutoff filter IIR Butterworth (Hz)
        private const val HEART_HPF_CUTOFF_HZ = 2.0 // Meredam kontaminasi harmonik pernapasan pada SCG/GCG
        private const val HEART_LPF_CUTOFF_HZ = 20.0
        private const val HEART_ENVELOPE_LPF_HZ = 3.2 // LPF amplop energi (~192 BPM)
        private const val RESP_HPF_CUTOFF_HZ = 0.08
        private const val RESP_LPF_CUTOFF_HZ = 1.1 // Mendukung laju napas hingga 60 RPM (1,0 Hz)
    }

    private data class RawSample(
        val timestampSec: Double,
        val rawZ: Double,
        val rawY: Double,
        val gyroY: Double
    )

    private data class RateEstimate(
        val rate: Int?,
        val status: RateStatus,
        val cv: Double
    )

    private val samples = ArrayDeque<RawSample>()

    // Flag penguncian sinyal untuk mencegah false alarm sebelum pola vital valid terkunci
    private var hasLockedHeartSignal = false
    private var hasLockedRespSignal = false

    fun clear() {
        samples.clear()
        hasLockedHeartSignal = false
        hasLockedRespSignal = false
    }

    fun addSample(timestampSec: Double, rawZ: Float, rawY: Float, gyroY: Float = 0f) {
        samples.addLast(
            RawSample(
                timestampSec = timestampSec,
                rawZ = rawZ.toDouble(),
                rawY = rawY.toDouble(),
                gyroY = gyroY.toDouble()
            )
        )
        while (samples.isNotEmpty() && (timestampSec - samples.first().timestampSec) > MAX_BUFFER_DURATION_SEC) {
            samples.removeFirst()
        }
        while (samples.size > maxSamples) {
            samples.removeFirst()
        }
    }

    fun getWindowDuration(): Double {
        if (samples.size < 2) return 0.0
        return (samples.last().timestampSec - samples.first().timestampSec).coerceAtLeast(0.0)
    }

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

        val rawTimes = DoubleArray(samples.size) { samples[it].timestampSec }
        val rawZ = DoubleArray(samples.size) { samples[it].rawZ }
        val rawY = DoubleArray(samples.size) { samples[it].rawY }
        val rawGyroY = DoubleArray(samples.size) { samples[it].gyroY }

        // Resampling linear ke 50 Hz seragam agar koefisien filter Butterworth stabil terhadap jitter sensor
        val fs = TARGET_SAMPLE_RATE_HZ
        val uniformLen = floor(durationSec * fs).toInt() + 1
        if (uniformLen < 20) {
            return ProcessResult(
                quality = SignalQuality.INSUFFICIENT_DATA,
                durationSec = durationSec,
                bpm = null,
                bpmStatus = RateStatus.INVALID,
                rpm = null,
                rpmStatus = RateStatus.INVALID
            )
        }

        val t0 = rawTimes.first()
        val times = DoubleArray(uniformLen) { idx -> t0 + idx / fs }
        val zUniform = resampleUniform(rawTimes, rawZ, times)
        val yUniform = resampleUniform(rawTimes, rawY, times)
        val gyroYUniform = resampleUniform(rawTimes, rawGyroY, times)

        // Cek orientasi mendatar di dada (supine position)
        val zMean = zUniform.average()
        if (abs(zMean) < MIN_SUPINE_Z_GRAVITY) {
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

        // Hilangkan komponen DC awal (gravitasi statis & offset bias giroskop)
        val yMean = yUniform.average()
        val gyroYMean = gyroYUniform.average()
        val zCentered = DoubleArray(uniformLen) { zUniform[it] - zMean }
        val yCentered = DoubleArray(uniformLen) { yUniform[it] - yMean }
        val gyroYCentered = DoubleArray(uniformLen) { gyroYUniform[it] - gyroYMean }

        // 1. Deteksi artefak gerakan kasar pada 4 detik terakhir (HPF 0.5 Hz pada sumbu-Z & sumbu-Y)
        val dynMotionZ = applyZeroPhaseButterworth2ndOrder(zCentered, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val dynMotionY = applyZeroPhaseButterworth2ndOrder(yCentered, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val motionSamples = min(uniformLen, (MOTION_OVERLOAD_WINDOW_SEC * fs).roundToInt())
        val motionStartIdx = (uniformLen - motionSamples).coerceAtLeast(0)

        for (i in motionStartIdx until uniformLen) {
            val mag = sqrt(dynMotionZ[i] * dynMotionZ[i] + dynMotionY[i] * dynMotionY[i])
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

        // 2. Kanal Jantung: SCG (akselerometer Z) + GCG (giroskop Y, Cinotti et al. 2025)
        val bpmSamples = min(uniformLen, (BPM_SUBWINDOW_SEC * fs).roundToInt())
        val bpmStartIdx = (uniformLen - bpmSamples).coerceAtLeast(0)
        val timeSubBpm = times.copyOfRange(bpmStartIdx, uniformLen)

        val scgHp = applyZeroPhaseButterworth2ndOrder(zCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true)
        val scgFiltered = applyZeroPhaseButterworth2ndOrder(scgHp, fs, HEART_LPF_CUTOFF_HZ, highPass = false)
        val scgSub = scgFiltered.copyOfRange(bpmStartIdx, uniformLen)
        val zBroadSub = zCentered.copyOfRange(bpmStartIdx, uniformLen)

        val rmsScg = computeRms(scgSub)
        val rmsZBroad = computeRms(zBroadSub)
        val scgPowerRatio = if (rmsZBroad > 1e-9) (rmsScg / rmsZBroad) else 0.0
        val scgValid = rmsScg >= MIN_HEART_SIGNAL_RMS && scgPowerRatio >= MIN_CARDIAC_POWER_RATIO

        val scgEst = if (scgValid) {
            computeHeartRate(scgSub, timeSubBpm, fs, MIN_HEART_SIGNAL_RMS)
        } else {
            RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
        }

        // Evaluasi kanal Giroskop Y (GCG) jika sensor giroskop aktif
        val gyroBroadSub = gyroYCentered.copyOfRange(bpmStartIdx, uniformLen)
        val rmsGyroBroad = computeRms(gyroBroadSub)
        var gcgValid = false
        var gcgEst = RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)

        if (rmsGyroBroad > 1e-4) {
            val gcgHp = applyZeroPhaseButterworth2ndOrder(gyroYCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true)
            val gcgFiltered = applyZeroPhaseButterworth2ndOrder(gcgHp, fs, HEART_LPF_CUTOFF_HZ, highPass = false)
            val gcgSub = gcgFiltered.copyOfRange(bpmStartIdx, uniformLen)
            val rmsGcg = computeRms(gcgSub)
            val gcgPowerRatio = rmsGcg / rmsGyroBroad
            if (rmsGcg >= MIN_GCG_SIGNAL_RMS && gcgPowerRatio >= MIN_CARDIAC_POWER_RATIO) {
                gcgValid = true
                gcgEst = computeHeartRate(gcgSub, timeSubBpm, fs, MIN_GCG_SIGNAL_RMS)
            }
        }

        val hrContactOk = scgValid || gcgValid
        val bpm: Int?
        val bpmStatus: RateStatus

        if (!hrContactOk) {
            hasLockedHeartSignal = false
            bpm = null
            bpmStatus = RateStatus.INVALID
        } else {
            // Pilih kanal dengan konsistensi IBI terbaik (CV terendah), prioritas GCG bila setara/lebih stabil
            val selectedHr = when {
                gcgEst.rate != null && scgEst.rate != null -> {
                    if (gcgEst.cv <= scgEst.cv * 1.15) gcgEst else scgEst
                }
                gcgEst.rate != null -> gcgEst
                scgEst.rate != null -> scgEst
                else -> RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
            }

            if (selectedHr.rate != null && selectedHr.status != RateStatus.INVALID) {
                hasLockedHeartSignal = true
                bpm = selectedHr.rate
                bpmStatus = selectedHr.status
            } else if (hasLockedHeartSignal) {
                bpm = 0
                bpmStatus = RateStatus.BELOW_RANGE
            } else {
                bpm = null
                bpmStatus = RateStatus.INVALID
            }
        }

        // 3. Kanal Respirasi: ARG (akselerometer Y) dengan validasi silang GRG (giroskop Y)
        val rpmSamples = min(uniformLen, (RPM_SUBWINDOW_SEC * fs).roundToInt())
        val rpmStartIdx = (uniformLen - rpmSamples).coerceAtLeast(0)
        val timeSubRpm = times.copyOfRange(rpmStartIdx, uniformLen)
        val respDuration = timeSubRpm.last() - timeSubRpm.first()

        val rrContactOk: Boolean
        val rpm: Int?
        val rpmStatus: RateStatus

        if (respDuration < MIN_RESP_DURATION_SEC) {
            // Durasi 4-14 detik: kanal RR menunggu akumulasi siklus napas yang stabil (Romano et al. 2022)
            rrContactOk = true
            rpm = null
            rpmStatus = RateStatus.INVALID
        } else {
            val respHp = applyZeroPhaseButterworth2ndOrder(yCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true)
            val respFiltered = applyZeroPhaseButterworth2ndOrder(respHp, fs, RESP_LPF_CUTOFF_HZ, highPass = false)
            val respSub = respFiltered.copyOfRange(rpmStartIdx, uniformLen)
            val rmsY = computeRms(respSub)

            var grgSub: DoubleArray? = null
            var rmsGrg = 0.0
            if (rmsGyroBroad > 1e-4) {
                val grgHp = applyZeroPhaseButterworth2ndOrder(gyroYCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true)
                val grgFiltered = applyZeroPhaseButterworth2ndOrder(grgHp, fs, RESP_LPF_CUTOFF_HZ, highPass = false)
                grgSub = grgFiltered.copyOfRange(rpmStartIdx, uniformLen)
                rmsGrg = computeRms(grgSub)
            }

            val argSignalOk = rmsY >= MIN_RESP_SIGNAL_RMS
            val grgSignalOk = grgSub != null && rmsGrg >= MIN_GRG_SIGNAL_RMS

            if (!argSignalOk && !grgSignalOk) {
                if (hasLockedRespSignal) {
                    // Pola napas sebelumnya terkunci lalu menghilang -> indikasi apnea / bradipnea berat
                    rrContactOk = true
                    rpm = 0
                    rpmStatus = RateStatus.BELOW_RANGE
                } else {
                    rrContactOk = false
                    rpm = null
                    rpmStatus = RateStatus.INVALID
                }
            } else {
                rrContactOk = true
                val argEst = if (argSignalOk) {
                    computeRespirationRate(respSub, timeSubRpm, rmsY)
                } else {
                    RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
                }

                val grgEst = if (grgSignalOk && grgSub != null) {
                    computeRespirationRate(grgSub, timeSubRpm, rmsGrg)
                } else {
                    RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
                }

                // ARG diutamakan (PPV 94,7% pada Cinotti et al. 2025), beralih ke GRG jika ARG tidak reguler
                val selectedRr = when {
                    argEst.rate != null && argEst.cv <= MAX_VALID_IBRI_CV -> argEst
                    grgEst.rate != null && grgEst.cv <= MAX_VALID_IBRI_CV -> grgEst
                    argEst.rate != null -> argEst
                    else -> grgEst
                }

                if (selectedRr.rate != null && selectedRr.status != RateStatus.INVALID) {
                    hasLockedRespSignal = true
                    rpm = selectedRr.rate
                    rpmStatus = selectedRr.status
                } else if (hasLockedRespSignal) {
                    rpm = 0
                    rpmStatus = RateStatus.BELOW_RANGE
                } else {
                    rpm = null
                    rpmStatus = RateStatus.INVALID
                }
            }
        }

        // Jika kedua kanal sama-sama kehilangan sinyal kontak dada
        if (!hrContactOk && !rrContactOk) {
            return ProcessResult(
                quality = SignalQuality.LOW_SIGNAL_OR_NO_CONTACT,
                durationSec = durationSec,
                bpm = null,
                bpmStatus = RateStatus.INVALID,
                rpm = null,
                rpmStatus = RateStatus.INVALID
            )
        }

        return ProcessResult(
            quality = SignalQuality.GOOD,
            durationSec = durationSec,
            bpm = bpm,
            bpmStatus = bpmStatus,
            rpm = rpm,
            rpmStatus = rpmStatus
        )
    }

    private fun resampleUniform(
        rawTimes: DoubleArray,
        rawValues: DoubleArray,
        targetTimes: DoubleArray
    ): DoubleArray {
        val result = DoubleArray(targetTimes.size)
        var srcIdx = 0
        val maxSrcIdx = rawTimes.lastIndex

        for (i in targetTimes.indices) {
            val t = targetTimes[i]
            while (srcIdx < maxSrcIdx - 1 && rawTimes[srcIdx + 1] < t) {
                srcIdx++
            }
            val t0 = rawTimes[srcIdx]
            val t1 = rawTimes[srcIdx + 1]
            val dt = t1 - t0
            result[i] = if (dt <= 1e-9) {
                rawValues[srcIdx]
            } else {
                val alpha = ((t - t0) / dt).coerceIn(0.0, 1.0)
                rawValues[srcIdx] + alpha * (rawValues[srcIdx + 1] - rawValues[srcIdx])
            }
        }
        return result
    }

    private fun computeRms(signal: DoubleArray): Double {
        if (signal.isEmpty()) return 0.0
        val mean = signal.average()
        var sumSq = 0.0
        for (v in signal) {
            val d = v - mean
            sumSq += d * d
        }
        return sqrt(sumSq / signal.size)
    }

    private fun computeCoefficientOfVariation(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val mean = values.average()
        if (mean <= 1e-9) return Double.POSITIVE_INFINITY
        var sumSq = 0.0
        for (v in values) {
            val d = v - mean
            sumSq += d * d
        }
        val sd = sqrt(sumSq / values.size)
        return sd / mean
    }

    private fun computeHeartRate(
        cardiacSub: DoubleArray,
        timeSub: DoubleArray,
        fs: Double,
        minSignalRms: Double
    ): RateEstimate {
        // Ekstraksi amplop energi: kuadratkan sinyal lalu haluskan dengan LPF 3.2 Hz
        // agar kompleks sistolik (S1/AO) menjadi satu puncak tunggal dan meredam sub-puncak diastolik (S2)
        val squaredEnergy = DoubleArray(cardiacSub.size) { cardiacSub[it] * cardiacSub[it] }
        val envelope = applyZeroPhaseButterworth2ndOrder(
            squaredEnergy,
            fs,
            HEART_ENVELOPE_LPF_HZ,
            highPass = false
        )

        val sortedEnv = envelope.sortedArray()
        val medianEnv = sortedEnv[sortedEnv.size / 2]
        val p85Env = sortedEnv[(sortedEnv.size * 0.85).toInt().coerceIn(0, sortedEnv.lastIndex)]
        val minEnergyFloor = (minSignalRms * minSignalRms) * 0.5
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
            return RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
        }

        val intervals = mutableListOf<Double>()
        for (i in 1 until peakTimes.size) {
            val dt = peakTimes[i] - peakTimes[i - 1]
            if (dt >= minPeakDistanceSec) {
                intervals.add(dt)
            }
        }

        if (intervals.isEmpty()) {
            return RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
        }

        val ibiCv = computeCoefficientOfVariation(intervals)
        if (ibiCv > MAX_VALID_IBI_CV) {
            // Variasi interval detak terlalu acak (artefak/derau non-fisiologis)
            return RateEstimate(null, RateStatus.INVALID, ibiCv)
        }

        val rawBpm = (60.0 / median(intervals)).roundToInt()
        return when {
            rawBpm < MIN_VALID_BPM -> RateEstimate(rawBpm, RateStatus.BELOW_RANGE, ibiCv)
            rawBpm > MAX_VALID_BPM -> RateEstimate(rawBpm, RateStatus.ABOVE_RANGE, ibiCv)
            else -> RateEstimate(rawBpm, RateStatus.NORMAL, ibiCv)
        }
    }

    private fun computeRespirationRate(
        respSub: DoubleArray,
        timeSub: DoubleArray,
        rmsResp: Double
    ): RateEstimate {
        val sortedResp = respSub.sortedArray()
        val medianY = sortedResp[sortedResp.size / 2]
        val p85Y = sortedResp[(sortedResp.size * 0.85).toInt().coerceIn(0, sortedResp.lastIndex)]
        val threshold = medianY + max(0.35 * (p85Y - medianY), 0.40 * rmsResp)
        val minProminence = 0.35 * rmsResp
        val minBreathDistanceSec = 60.0 / MAX_VALID_RPM

        val breathTimes = mutableListOf<Double>()
        var lastPeakIdx = 0

        for (i in 1 until respSub.size - 1) {
            val prev = respSub[i - 1]
            val curr = respSub[i]
            val next = respSub[i + 1]

            if (curr > threshold && curr >= prev && curr > next) {
                // Validasi prominence puncak terhadap lembah sebelumnya agar riak jantung tidak terhitung
                var valleyMin = curr
                for (j in lastPeakIdx until i) {
                    if (respSub[j] < valleyMin) valleyMin = respSub[j]
                }
                if ((curr - valleyMin) >= minProminence) {
                    val t = timeSub[i]
                    if (breathTimes.isEmpty() || (t - breathTimes.last()) >= minBreathDistanceSec) {
                        breathTimes.add(t)
                        lastPeakIdx = i
                    }
                }
            }
        }

        if (breathTimes.size < 2) {
            return RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
        }

        val intervals = mutableListOf<Double>()
        for (i in 1 until breathTimes.size) {
            val dt = breathTimes[i] - breathTimes[i - 1]
            if (dt >= minBreathDistanceSec) {
                intervals.add(dt)
            }
        }

        if (intervals.isEmpty()) {
            return RateEstimate(null, RateStatus.INVALID, Double.POSITIVE_INFINITY)
        }

        val ibriCv = computeCoefficientOfVariation(intervals)
        val rawRpm = (60.0 / median(intervals)).roundToInt()

        return when {
            rawRpm < MIN_VALID_RPM -> RateEstimate(rawRpm, RateStatus.BELOW_RANGE, ibriCv)
            rawRpm > MAX_VALID_RPM -> RateEstimate(rawRpm, RateStatus.ABOVE_RANGE, ibriCv)
            else -> RateEstimate(rawRpm, RateStatus.NORMAL, ibriCv)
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