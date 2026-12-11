package com.example.hrrateget

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

class SignalProcessor(private val maxSamples: Int = 6000) {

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
        // Frekuensi cuplik seragam hasil interpolasi linear (50 Hz)
        private const val TARGET_SAMPLE_RATE_HZ = 50.0
        private const val MAX_BUFFER_DURATION_SEC = 25.0

        // Parameter kesesuaian ANSI/AAMI EC13:2002 & IEC 60601-2-27
        private const val MIN_VALID_BPM = 30
        private const val MAX_VALID_BPM = 200
        private const val REFRACTORY_MAX_BPM = 185          // Periode refrakter ~0,324 detik (mencegah double-counting S1/S2)
        private const val BPM_SUBWINDOW_SEC = 8.0           // Window evaluasi <= 10 detik untuk Time to Alarm

        // Parameter deteksi artefak gerakan, posisi telentang, & kualitas sinyal
        private const val MOTION_OVERLOAD_WINDOW_SEC = 2.5
        private const val MOTION_OVERLOAD_THRESHOLD = 0.75  // m/s^2 (sensitif terhadap mikro-gerakan tangan/tubuh)
        private const val MOTION_HPF_CUTOFF_HZ = 0.5
        private const val MIN_SUPINE_Z_GRAVITY = 7.0        // m/s^2 (~cos 45 deg, ponsel mendatar di dada)
        private const val MIN_HEART_SIGNAL_RMS = 0.012      // m/s^2 (SCG)
        private const val MIN_GCG_SIGNAL_RMS = 0.0020       // rad/s (GCG)
        private const val MIN_CARDIAC_POWER_RATIO = 0.05
        private const val MAX_VALID_IBI_CV = 0.30
        private const val MIN_WINDOW_DURATION_SEC = 4.0

        // Parameter respirasi sumbu-Y (acuan monitor dewasa IEC 60601-2-49 / IEC 80601-2-49)
        private const val RPM_SUBWINDOW_SEC = 16.0
        private const val MIN_RESP_DURATION_SEC = 8.0
        private const val MIN_VALID_RPM = 4
        private const val MAX_VALID_RPM = 60
        private const val REFRACTORY_MAX_RPM = 42           // Jarak napas min ~1,43 detik agar detak jantung (>=1 Hz) tidak terhitung
        private const val MIN_RESP_SIGNAL_RMS = 0.007       // m/s^2 (ARG)
        private const val MIN_GRG_SIGNAL_RMS = 0.0012       // rad/s (GRG)
        private const val MAX_VALID_IBRI_CV = 0.35

        // Frekuensi cutoff filter IIR Butterworth (Hz)
        private const val HEART_HPF_CUTOFF_HZ = 4.0         // Menekan harmonik respirasi & goyangan dada pada SCG/GCG
        private const val HEART_LPF_CUTOFF_HZ = 20.0
        private const val HEART_ENVELOPE_LPF_HZ = 2.2       // Menggabungkan kompleks S1-S2 menjadi satu puncak tunggal per detak
        private const val RESP_HPF_CUTOFF_HZ = 0.10         // Menghilangkan drift baseline lambat (< 6 BrPM)
        private const val RESP_LPF_CUTOFF_HZ = 0.72         // Meredam komponen detak jantung (>= 1,0 Hz)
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
        val confidence: Double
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

        // 1. Deteksi artefak gerakan kasar pada 2,5 detik terakhir (HPF 0.5 Hz pada sumbu-Z & sumbu-Y)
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

        // 2. Kanal Jantung: SCG (akselerometer Z) + GCG (giroskop Y)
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
            RateEstimate(null, RateStatus.INVALID, 0.0)
        }

        // Evaluasi kanal Giroskop Y (GCG) jika sensor giroskop aktif
        val gyroBroadSub = gyroYCentered.copyOfRange(bpmStartIdx, uniformLen)
        val rmsGyroBroad = computeRms(gyroBroadSub)
        var gcgValid = false
        var gcgEst = RateEstimate(null, RateStatus.INVALID, 0.0)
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
            val selectedHr = when {
                gcgEst.rate != null && scgEst.rate != null -> {
                    // Jika kedua kanal selaras (selisih <= 12%), gabungkan; jika tidak, pilih kanal dengan periodisitas ACF tertinggi
                    if (abs(gcgEst.rate - scgEst.rate) <= 10) {
                        val avgRate = ((gcgEst.rate + scgEst.rate) / 2.0).roundToInt()
                        RateEstimate(avgRate, classifyBpm(avgRate), max(gcgEst.confidence, scgEst.confidence))
                    } else if (gcgEst.confidence >= scgEst.confidence) {
                        gcgEst
                    } else {
                        scgEst
                    }
                }
                gcgEst.rate != null -> gcgEst
                scgEst.rate != null -> scgEst
                else -> RateEstimate(null, RateStatus.INVALID, 0.0)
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
                    computeRespirationRate(respSub, timeSubRpm, fs, rmsY)
                } else {
                    RateEstimate(null, RateStatus.INVALID, 0.0)
                }
                val grgEst = if (grgSignalOk && grgSub != null) {
                    computeRespirationRate(grgSub, timeSubRpm, fs, rmsGrg)
                } else {
                    RateEstimate(null, RateStatus.INVALID, 0.0)
                }

                val selectedRr = when {
                    argEst.rate != null && grgEst.rate != null -> {
                        if (abs(argEst.rate - grgEst.rate) <= 3) {
                            val avgRpm = ((argEst.rate + grgEst.rate) / 2.0).roundToInt()
                            RateEstimate(avgRpm, classifyRpm(avgRpm), max(argEst.confidence, grgEst.confidence))
                        } else if (argEst.confidence >= grgEst.confidence) {
                            argEst
                        } else {
                            grgEst
                        }
                    }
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

    private fun classifyBpm(rawBpm: Int): RateStatus = when {
        rawBpm < MIN_VALID_BPM -> RateStatus.BELOW_RANGE
        rawBpm > MAX_VALID_BPM -> RateStatus.ABOVE_RANGE
        else -> RateStatus.NORMAL
    }

    private fun classifyRpm(rawRpm: Int): RateStatus = when {
        rawRpm < MIN_VALID_RPM -> RateStatus.BELOW_RANGE
        rawRpm > MAX_VALID_RPM -> RateStatus.ABOVE_RANGE
        else -> RateStatus.NORMAL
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

    /**
     * Estimasi periode fundamental menggunakan Normalized Autocorrelation (ACF).
     * Memilih puncak lokal paling awal yang mencapai >= 85% puncak ACF maksimum
     * agar tidak terkunci pada harmonik setengah-periode (S1-S2) maupun kelipatan ganda (2T).
     */
    private fun estimateRateViaAutocorrelation(
        signal: DoubleArray,
        fs: Double,
        minRate: Double,
        maxRate: Double,
        minCorrelation: Double
    ): Pair<Double?, Double> {
        val n = signal.size
        if (n < 20) return Pair(null, 0.0)

        val minLag = floor(fs * 60.0 / maxRate).toInt().coerceAtLeast(2)
        val maxLag = min((n * 0.65).toInt(), ceil(fs * 60.0 / minRate).toInt())
        if (maxLag <= minLag + 2) return Pair(null, 0.0)

        val mean = signal.average()
        val centered = DoubleArray(n) { signal[it] - mean }
        val acf = DoubleArray(maxLag + 1)

        var globalMaxR = -1.0
        for (lag in minLag..maxLag) {
            val count = n - lag
            var dot = 0.0
            var energyA = 0.0
            var energyB = 0.0
            for (i in 0 until count) {
                val a = centered[i]
                val b = centered[i + lag]
                dot += a * b
                energyA += a * a
                energyB += b * b
            }
            val denom = sqrt(energyA * energyB)
            val r = if (denom > 1e-12) (dot / denom) else 0.0
            acf[lag] = r
            if (r > globalMaxR) globalMaxR = r
        }

        if (globalMaxR < minCorrelation) return Pair(null, globalMaxR.coerceAtLeast(0.0))

        val targetThreshold = max(minCorrelation, 0.85 * globalMaxR)
        var bestLag = -1
        for (lag in (minLag + 1) until maxLag) {
            if (acf[lag] >= targetThreshold && acf[lag] >= acf[lag - 1] && acf[lag] >= acf[lag + 1]) {
                bestLag = lag
                break
            }
        }

        if (bestLag <= 0) return Pair(null, globalMaxR)

        // Interpolasi parabolik pada puncak ACF untuk resolusi sub-sampel
        val prev = acf[bestLag - 1]
        val curr = acf[bestLag]
        val next = acf[bestLag + 1]
        val denom = prev - 2.0 * curr + next
        val delta = if (abs(denom) > 1e-9) (0.5 * (prev - next) / denom).coerceIn(-0.5, 0.5) else 0.0
        val refinedLag = bestLag + delta

        val rate = 60.0 * fs / refinedLag
        return Pair(rate, acf[bestLag])
    }

    private fun computeHeartRate(
        cardiacSub: DoubleArray,
        timeSub: DoubleArray,
        fs: Double,
        minSignalRms: Double
    ): RateEstimate {
        // Ekstraksi amplop energi halus (LPF 2.2 Hz) agar kompleks sistolik menjadi satu puncak tunggal
        val squaredEnergy = DoubleArray(cardiacSub.size) { cardiacSub[it] * cardiacSub[it] }
        val envelope = applyZeroPhaseButterworth2ndOrder(
            squaredEnergy,
            fs,
            HEART_ENVELOPE_LPF_HZ,
            highPass = false
        )

        // 1. Estimasi utama via Normalized Autocorrelation
        val (acfBpmRaw, acfConf) = estimateRateViaAutocorrelation(
            signal = envelope,
            fs = fs,
            minRate = MIN_VALID_BPM.toDouble(),
            maxRate = REFRACTORY_MAX_BPM.toDouble(),
            minCorrelation = 0.25
        )

        // 2. Estimasi pembanding via Peak-Prominence IBI
        val meanEnv = envelope.average()
        val stdEnv = computeRms(envelope)
        val minEnergyFloor = minSignalRms * minSignalRms * 0.5
        val threshold = meanEnv + max(0.60 * stdEnv, minEnergyFloor)
        val minProminence = 0.45 * stdEnv
        val minPeakDistanceSec = 60.0 / REFRACTORY_MAX_BPM

        val peakTimes = mutableListOf<Double>()
        var lastPeakIdx = 0
        for (i in 1 until envelope.size - 1) {
            val prev = envelope[i - 1]
            val curr = envelope[i]
            val next = envelope[i + 1]

            if (curr > threshold && curr >= prev && curr > next) {
                var valleyMin = curr
                for (j in lastPeakIdx until i) {
                    if (envelope[j] < valleyMin) valleyMin = envelope[j]
                }
                if ((curr - valleyMin) >= minProminence) {
                    val t = timeSub[i]
                    if (peakTimes.isEmpty() || (t - peakTimes.last()) >= minPeakDistanceSec) {
                        peakTimes.add(t)
                    }
                }
                lastPeakIdx = i
            }
        }

        val intervals = mutableListOf<Double>()
        for (i in 1 until peakTimes.size) {
            val dt = peakTimes[i] - peakTimes[i - 1]
            if (dt >= minPeakDistanceSec) {
                intervals.add(dt)
            }
        }

        val peakCv = if (intervals.size >= 2) computeCoefficientOfVariation(intervals) else Double.POSITIVE_INFINITY
        val peakBpmRaw = if (intervals.size >= 2 && peakCv <= MAX_VALID_IBI_CV) {
            60.0 / median(intervals)
        } else {
            null
        }

        val finalBpm = when {
            acfBpmRaw != null && peakBpmRaw != null -> {
                if (abs(acfBpmRaw - peakBpmRaw) <= 12.0) {
                    (0.6 * acfBpmRaw + 0.4 * peakBpmRaw).roundToInt()
                } else {
                    acfBpmRaw.roundToInt()
                }
            }
            acfBpmRaw != null -> acfBpmRaw.roundToInt()
            peakBpmRaw != null -> peakBpmRaw.roundToInt()
            else -> return RateEstimate(null, RateStatus.INVALID, 0.0)
        }

        val confidence = if (acfConf > 0.0) acfConf else (1.0 - peakCv).coerceIn(0.1, 0.8)
        return RateEstimate(finalBpm, classifyBpm(finalBpm), confidence)
    }

    private fun computeRespirationRate(
        respSub: DoubleArray,
        timeSub: DoubleArray,
        fs: Double,
        rmsResp: Double
    ): RateEstimate {
        // 1. Estimasi utama via Normalized Autocorrelation pada band respirasi 0.10 - 0.72 Hz
        val (acfRpmRaw, acfConf) = estimateRateViaAutocorrelation(
            signal = respSub,
            fs = fs,
            minRate = MIN_VALID_RPM.toDouble(),
            maxRate = REFRACTORY_MAX_RPM.toDouble(),
            minCorrelation = 0.28
        )

        // 2. Estimasi pembanding via Peak-Prominence IBRI
        val meanY = respSub.average()
        val threshold = meanY + 0.45 * rmsResp
        val minProminence = 0.45 * rmsResp
        val minBreathDistanceSec = 60.0 / REFRACTORY_MAX_RPM
        val breathTimes = mutableListOf<Double>()

        var lastPeakIdx = 0
        for (i in 1 until respSub.size - 1) {
            val prev = respSub[i - 1]
            val curr = respSub[i]
            val next = respSub[i + 1]

            if (curr > threshold && curr >= prev && curr > next) {
                var valleyMin = curr
                for (j in lastPeakIdx until i) {
                    if (respSub[j] < valleyMin) valleyMin = respSub[j]
                }
                if ((curr - valleyMin) >= minProminence) {
                    val t = timeSub[i]
                    if (breathTimes.isEmpty() || (t - breathTimes.last()) >= minBreathDistanceSec) {
                        breathTimes.add(t)
                    }
                }
                lastPeakIdx = i
            }
        }

        val intervals = mutableListOf<Double>()
        for (i in 1 until breathTimes.size) {
            val dt = breathTimes[i] - breathTimes[i - 1]
            if (dt >= minBreathDistanceSec) {
                intervals.add(dt)
            }
        }

        val ibriCv = if (intervals.size >= 2) computeCoefficientOfVariation(intervals) else Double.POSITIVE_INFINITY
        val peakRpmRaw = if (intervals.size >= 2 && ibriCv <= MAX_VALID_IBRI_CV) {
            60.0 / median(intervals)
        } else {
            null
        }

        val finalRpm = when {
            acfRpmRaw != null && peakRpmRaw != null -> {
                if (abs(acfRpmRaw - peakRpmRaw) <= 4.0) {
                    (0.6 * acfRpmRaw + 0.4 * peakRpmRaw).roundToInt()
                } else {
                    acfRpmRaw.roundToInt()
                }
            }
            acfRpmRaw != null -> acfRpmRaw.roundToInt()
            peakRpmRaw != null -> peakRpmRaw.roundToInt()
            else -> return RateEstimate(null, RateStatus.INVALID, 0.0)
        }

        val confidence = if (acfConf > 0.0) acfConf else (1.0 - ibriCv).coerceIn(0.1, 0.8)
        return RateEstimate(finalRpm, classifyRpm(finalRpm), confidence)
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

        val firstVal = input[0]
        for (i in 0 until padLen) {
            padded[i] = 2.0 * firstVal - input[padLen - i]
        }
        for (i in input.indices) {
            padded[padLen + i] = input[i]
        }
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