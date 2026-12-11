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
        private const val REFRACTORY_MAX_BPM = 185          // Periode refrakter ~0,324 detik
        private const val BPM_SUBWINDOW_SEC = 8.0           // Window evaluasi <= 10 detik untuk Time to Alarm

        // Parameter deteksi artefak gerakan, posisi dada, & kualitas sinyal adaptif
        private const val MOTION_OVERLOAD_WINDOW_SEC = 2.5
        private const val MOTION_OVERLOAD_THRESHOLD = 0.75  // m/s^2
        private const val MOTION_HPF_CUTOFF_HZ = 0.5
        private const val MIN_GRAVITY_MAG = 7.5             // m/s^2
        private const val MAX_GRAVITY_MAG = 12.2            // m/s^2
        private const val MIN_CHEST_NORMAL_RATIO = 0.65     // Toleran posisi telentang hingga bersandar ~49 deg
        private const val MIN_HEART_SIGNAL_RMS = 0.0055     // m/s^2 (adaptif untuk ponsel berbobot berat)
        private const val MIN_GCG_SIGNAL_RMS = 0.0012       // rad/s
        private const val MIN_CARDIAC_POWER_RATIO = 0.04
        private const val MAX_VALID_IBI_CV = 0.30
        private const val MIN_WINDOW_DURATION_SEC = 4.0

        // Parameter respirasi (acuan monitor dewasa IEC 60601-2-49 / IEC 80601-2-49)
        private const val RPM_SUBWINDOW_SEC = 16.0
        private const val MIN_RESP_DURATION_SEC = 8.0
        private const val MIN_VALID_RPM = 4
        private const val MAX_VALID_RPM = 60
        private const val REFRACTORY_MAX_RPM = 42           // Mencegah detak jantung (>=1 Hz) terhitung sebagai napas
        private const val MIN_RESP_SIGNAL_RMS = 0.0040      // m/s^2
        private const val MIN_GRG_SIGNAL_RMS = 0.0009       // rad/s
        private const val MAX_VALID_IBRI_CV = 0.35

        // Frekuensi cutoff filter IIR Butterworth (Hz)
        private const val HEART_HPF_CUTOFF_HZ = 4.0         // Meredam harmonik respirasi & goyangan dada
        private const val HEART_LPF_CUTOFF_HZ = 20.0
        private const val HEART_ENVELOPE_LPF_HZ = 2.2       // Menyatukan kompleks sistolik S1-S2 menjadi satu puncak
        private const val RESP_HPF_CUTOFF_HZ = 0.10         // Menghilangkan drift baseline lambat (< 6 BrPM)
        private const val RESP_LPF_CUTOFF_HZ = 0.72         // Meredam komponen detak jantung (>= 1,0 Hz)
    }

    private data class RawSample(
        val timestampSec: Double,
        val rawX: Double,
        val rawY: Double,
        val rawZ: Double,
        val gyroX: Double,
        val gyroY: Double,
        val gyroZ: Double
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

    fun addSample(
        timestampSec: Double,
        rawX: Float,
        rawY: Float,
        rawZ: Float,
        gyroX: Float = 0f,
        gyroY: Float = 0f,
        gyroZ: Float = 0f
    ) {
        samples.addLast(
            RawSample(
                timestampSec = timestampSec,
                rawX = rawX.toDouble(),
                rawY = rawY.toDouble(),
                rawZ = rawZ.toDouble(),
                gyroX = gyroX.toDouble(),
                gyroY = gyroY.toDouble(),
                gyroZ = gyroZ.toDouble()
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
        val rawX = DoubleArray(samples.size) { samples[it].rawX }
        val rawY = DoubleArray(samples.size) { samples[it].rawY }
        val rawZ = DoubleArray(samples.size) { samples[it].rawZ }
        val rawGyroX = DoubleArray(samples.size) { samples[it].gyroX }
        val rawGyroY = DoubleArray(samples.size) { samples[it].gyroY }
        val rawGyroZ = DoubleArray(samples.size) { samples[it].gyroZ }

        // Resampling linear ke 50 Hz seragam agar stabil terhadap variasi sampling rate antar-HP Android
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
        val xUniform = resampleUniform(rawTimes, rawX, times)
        val yUniform = resampleUniform(rawTimes, rawY, times)
        val zUniform = resampleUniform(rawTimes, rawZ, times)
        val gxUniform = resampleUniform(rawTimes, rawGyroX, times)
        val gyUniform = resampleUniform(rawTimes, rawGyroY, times)
        val gzUniform = resampleUniform(rawTimes, rawGyroZ, times)

        // Cek vektor gravitasi 3D & orientasi layar menghadap ke atas di dada
        val xMean = xUniform.average()
        val yMean = yUniform.average()
        val zMean = zUniform.average()
        val gMag = sqrt(xMean * xMean + yMean * yMean + zMean * zMean)

        if (gMag < MIN_GRAVITY_MAG || gMag > MAX_GRAVITY_MAG || (abs(zMean) / gMag) < MIN_CHEST_NORMAL_RATIO) {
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

        // Hilangkan komponen DC awal (gravitasi statis & bias giroskop)
        val gxMean = gxUniform.average()
        val gyMean = gyUniform.average()
        val gzMean = gzUniform.average()

        val xCentered = DoubleArray(uniformLen) { xUniform[it] - xMean }
        val yCentered = DoubleArray(uniformLen) { yUniform[it] - yMean }
        val zCentered = DoubleArray(uniformLen) { zUniform[it] - zMean }
        val gxCentered = DoubleArray(uniformLen) { gxUniform[it] - gxMean }
        val gyCentered = DoubleArray(uniformLen) { gyUniform[it] - gyMean }
        val gzCentered = DoubleArray(uniformLen) { gzUniform[it] - gzMean }

        // Proyeksi 3D ke vektor normal gravitasi (dorso-ventral dada) agar kebal kemiringan posisi tubuh
        val ux = xMean / gMag
        val uy = yMean / gMag
        val uz = zMean / gMag
        val chestNormalCentered = DoubleArray(uniformLen) { i ->
            xCentered[i] * ux + yCentered[i] * uy + zCentered[i] * uz
        }

        // 1. Deteksi artefak gerakan kasar 3-sumbu pada 2,5 detik terakhir
        val dynX = applyZeroPhaseButterworth2ndOrder(xCentered, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val dynY = applyZeroPhaseButterworth2ndOrder(yCentered, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val dynZ = applyZeroPhaseButterworth2ndOrder(zCentered, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val motionSamples = min(uniformLen, (MOTION_OVERLOAD_WINDOW_SEC * fs).roundToInt())
        val motionStartIdx = (uniformLen - motionSamples).coerceAtLeast(0)
        for (i in motionStartIdx until uniformLen) {
            val mag = sqrt(dynX[i] * dynX[i] + dynY[i] * dynY[i] + dynZ[i] * dynZ[i])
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

        // 2. Kanal Jantung:
        //    Kanal A: SCG Normal-Gravitasi (dorso-ventral 3D)
        val bpmSamples = min(uniformLen, (BPM_SUBWINDOW_SEC * fs).roundToInt())
        val bpmStartIdx = (uniformLen - bpmSamples).coerceAtLeast(0)
        val timeSubBpm = times.copyOfRange(bpmStartIdx, uniformLen)

        val scgHp = applyZeroPhaseButterworth2ndOrder(chestNormalCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true)
        val scgFiltered = applyZeroPhaseButterworth2ndOrder(scgHp, fs, HEART_LPF_CUTOFF_HZ, highPass = false)
        val scgSub = scgFiltered.copyOfRange(bpmStartIdx, uniformLen)
        val broadSub = chestNormalCentered.copyOfRange(bpmStartIdx, uniformLen)

        val rmsScg = computeRms(scgSub)
        val rmsBroad = computeRms(broadSub)
        val scgPowerRatio = if (rmsBroad > 1e-9) (rmsScg / rmsBroad) else 0.0
        val scgValid = rmsScg >= MIN_HEART_SIGNAL_RMS && scgPowerRatio >= MIN_CARDIAC_POWER_RATIO
        val scgEst = if (scgValid) {
            computeHeartRateFromWaveform(scgSub, timeSubBpm, fs, MIN_HEART_SIGNAL_RMS)
        } else {
            RateEstimate(null, RateStatus.INVALID, 0.0)
        }

        //    Kanal B: GCG 3-Sumbu (jika giroskop tersedia) ATAU SCG-3D Magnitude (fallback HP tanpa giroskop)
        val rmsGyroTotal = computeRms(gxCentered.copyOfRange(bpmStartIdx, uniformLen)) +
                computeRms(gyCentered.copyOfRange(bpmStartIdx, uniformLen)) +
                computeRms(gzCentered.copyOfRange(bpmStartIdx, uniformLen))

        var auxValid = false
        var auxEst = RateEstimate(null, RateStatus.INVALID, 0.0)

        if (rmsGyroTotal > 1e-4) {
            val gcgX = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(gxCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true),
                fs, HEART_LPF_CUTOFF_HZ, highPass = false
            )
            val gcgY = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(gyCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true),
                fs, HEART_LPF_CUTOFF_HZ, highPass = false
            )
            val gcgZ = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(gzCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true),
                fs, HEART_LPF_CUTOFF_HZ, highPass = false
            )
            val gcgMagSub = DoubleArray(uniformLen - bpmStartIdx) { idx ->
                val k = bpmStartIdx + idx
                sqrt(gcgX[k] * gcgX[k] + gcgY[k] * gcgY[k] + gcgZ[k] * gcgZ[k])
            }
            val rmsGcg = computeRms(gcgMagSub)
            if (rmsGcg >= MIN_GCG_SIGNAL_RMS) {
                auxValid = true
                auxEst = computeHeartRateFromEnvelope(gcgMagSub, timeSubBpm, fs, MIN_GCG_SIGNAL_RMS)
            }
        } else {
            // Fallback lintas-perangkat untuk ponsel Android tanpa giroskop: 3D SCG Magnitude
            val scgX = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(xCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true),
                fs, HEART_LPF_CUTOFF_HZ, highPass = false
            )
            val scgY = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(yCentered, fs, HEART_HPF_CUTOFF_HZ, highPass = true),
                fs, HEART_LPF_CUTOFF_HZ, highPass = false
            )
            val scg3dMagSub = DoubleArray(uniformLen - bpmStartIdx) { idx ->
                val k = bpmStartIdx + idx
                sqrt(scgX[k] * scgX[k] + scgY[k] * scgY[k] + scgFiltered[k] * scgFiltered[k])
            }
            val rms3d = computeRms(scg3dMagSub)
            if (rms3d >= MIN_HEART_SIGNAL_RMS) {
                auxValid = true
                auxEst = computeHeartRateFromEnvelope(scg3dMagSub, timeSubBpm, fs, MIN_HEART_SIGNAL_RMS)
            }
        }

        val hrContactOk = scgValid || auxValid
        val bpm: Int?
        val bpmStatus: RateStatus
        if (!hrContactOk) {
            hasLockedHeartSignal = false
            bpm = null
            bpmStatus = RateStatus.INVALID
        } else {
            val selectedHr = when {
                auxEst.rate != null && scgEst.rate != null -> {
                    if (abs(auxEst.rate - scgEst.rate) <= 10) {
                        val avgRate = ((auxEst.rate + scgEst.rate) / 2.0).roundToInt()
                        RateEstimate(avgRate, classifyBpm(avgRate), max(auxEst.confidence, scgEst.confidence))
                    } else if (auxEst.confidence >= scgEst.confidence) {
                        auxEst
                    } else {
                        scgEst
                    }
                }
                auxEst.rate != null -> auxEst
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

        // 3. Kanal Respirasi: PCA 3-Sumbu Akselerometer (ARG) + Validasi Silang PCA Giroskop (GRG)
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
            val respX = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(xCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true),
                fs, RESP_LPF_CUTOFF_HZ, highPass = false
            ).copyOfRange(rpmStartIdx, uniformLen)
            val respY = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(yCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true),
                fs, RESP_LPF_CUTOFF_HZ, highPass = false
            ).copyOfRange(rpmStartIdx, uniformLen)
            val respZ = applyZeroPhaseButterworth2ndOrder(
                applyZeroPhaseButterworth2ndOrder(zCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true),
                fs, RESP_LPF_CUTOFF_HZ, highPass = false
            ).copyOfRange(rpmStartIdx, uniformLen)

            val respPcaSub = extractPrincipalComponent3D(respX, respY, respZ)
            val rmsArg = computeRms(respPcaSub)

            var grgPcaSub: DoubleArray? = null
            var rmsGrg = 0.0
            if (rmsGyroTotal > 1e-4) {
                val grgX = applyZeroPhaseButterworth2ndOrder(
                    applyZeroPhaseButterworth2ndOrder(gxCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true),
                    fs, RESP_LPF_CUTOFF_HZ, highPass = false
                ).copyOfRange(rpmStartIdx, uniformLen)
                val grgY = applyZeroPhaseButterworth2ndOrder(
                    applyZeroPhaseButterworth2ndOrder(gyCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true),
                    fs, RESP_LPF_CUTOFF_HZ, highPass = false
                ).copyOfRange(rpmStartIdx, uniformLen)
                val grgZ = applyZeroPhaseButterworth2ndOrder(
                    applyZeroPhaseButterworth2ndOrder(gzCentered, fs, RESP_HPF_CUTOFF_HZ, highPass = true),
                    fs, RESP_LPF_CUTOFF_HZ, highPass = false
                ).copyOfRange(rpmStartIdx, uniformLen)

                grgPcaSub = extractPrincipalComponent3D(grgX, grgY, grgZ)
                rmsGrg = computeRms(grgPcaSub)
            }

            val argSignalOk = rmsArg >= MIN_RESP_SIGNAL_RMS
            val grgSignalOk = grgPcaSub != null && rmsGrg >= MIN_GRG_SIGNAL_RMS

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
                    computeRespirationRate(respPcaSub, timeSubRpm, fs, rmsArg)
                } else {
                    RateEstimate(null, RateStatus.INVALID, 0.0)
                }
                val grgEst = if (grgSignalOk && grgPcaSub != null) {
                    computeRespirationRate(grgPcaSub, timeSubRpm, fs, rmsGrg)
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

    /**
     * Ekstraksi Komponen Utama Pertama (PC1) dari sinyal 3-sumbu menggunakan Power Iteration.
     * Menjamin sumbu napas maksimum tetap tertangkap meskipun ponsel berotasi pada permukaan dada.
     */
    private fun extractPrincipalComponent3D(
        sx: DoubleArray,
        sy: DoubleArray,
        sz: DoubleArray
    ): DoubleArray {
        val n = sx.size
        if (n == 0) return DoubleArray(0)

        var c00 = 0.0
        var c01 = 0.0
        var c02 = 0.0
        var c11 = 0.0
        var c12 = 0.0
        var c22 = 0.0

        for (i in 0 until n) {
            val x = sx[i]
            val y = sy[i]
            val z = sz[i]
            c00 += x * x
            c01 += x * y
            c02 += x * z
            c11 += y * y
            c12 += y * z
            c22 += z * z
        }

        var vx = 0.33
        var vy = 0.67
        var vz = 0.67
        for (iter in 0 until 12) {
            val nx = c00 * vx + c01 * vy + c02 * vz
            val ny = c01 * vx + c11 * vy + c12 * vz
            val nz = c02 * vx + c12 * vy + c22 * vz
            val norm = sqrt(nx * nx + ny * ny + nz * nz)
            if (norm <= 1e-12) break
            vx = nx / norm
            vy = ny / norm
            vz = nz / norm
        }

        return DoubleArray(n) { i -> sx[i] * vx + sy[i] * vy + sz[i] * vz }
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
     * Estimasi periode fundamental menggunakan Harmonic-Corrected Autocorrelation.
     * Menolak sub-harmonik (2T) maupun puncak ganda sistolik-diastolik (T/2)
     * sehingga hasil tidak bergeser 2x atau 0.5x di berbagai tipe HP Android.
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
        val maxLag = min((n * 0.70).toInt(), ceil(fs * 60.0 / minRate).toInt())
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

        // Kumpulkan semua kandidat puncak lokal ACF di atas ambang korelasi
        val candidateThreshold = max(minCorrelation, 0.78 * globalMaxR)
        val candidates = mutableListOf<Int>()
        for (lag in (minLag + 1) until maxLag) {
            if (acf[lag] >= candidateThreshold && acf[lag] >= acf[lag - 1] && acf[lag] >= acf[lag + 1]) {
                candidates.add(lag)
            }
        }

        if (candidates.isEmpty()) return Pair(null, globalMaxR)

        var selectedLag = candidates.first()

        // Koreksi harmonik ganda (jika 2*selectedLag memiliki korelasi jauh lebih kuat, berarti selectedLag adalah S1-S2)
        val doubleLag = selectedLag * 2
        if (doubleLag < maxLag) {
            var bestDoubleLag = doubleLag
            for (offset in -2..2) {
                val idx = doubleLag + offset
                if (idx in (minLag + 1) until maxLag && acf[idx] > acf[bestDoubleLag]) {
                    bestDoubleLag = idx
                }
            }
            if (acf[bestDoubleLag] > acf[selectedLag] + 0.06) {
                selectedLag = bestDoubleLag
            }
        }

        // Interpolasi parabolik pada puncak ACF terpilih untuk resolusi sub-sampel
        val prev = acf[selectedLag - 1]
        val curr = acf[selectedLag]
        val next = acf[selectedLag + 1]
        val denom = prev - 2.0 * curr + next
        val delta = if (abs(denom) > 1e-9) (0.5 * (prev - next) / denom).coerceIn(-0.5, 0.5) else 0.0
        val refinedLag = selectedLag + delta

        val rate = 60.0 * fs / refinedLag
        return Pair(rate, acf[selectedLag])
    }

    private fun computeHeartRateFromWaveform(
        cardiacSub: DoubleArray,
        timeSub: DoubleArray,
        fs: Double,
        minSignalRms: Double
    ): RateEstimate {
        val squaredEnergy = DoubleArray(cardiacSub.size) { cardiacSub[it] * cardiacSub[it] }
        return computeHeartRateFromEnvelope(squaredEnergy, timeSub, fs, minSignalRms)
    }

    private fun computeHeartRateFromEnvelope(
        rawEnergy: DoubleArray,
        timeSub: DoubleArray,
        fs: Double,
        minSignalRms: Double
    ): RateEstimate {
        val envelope = applyZeroPhaseButterworth2ndOrder(
            rawEnergy,
            fs,
            HEART_ENVELOPE_LPF_HZ,
            highPass = false
        )

        // 1. Estimasi utama via Harmonic-Corrected Autocorrelation
        val (acfBpmRaw, acfConf) = estimateRateViaAutocorrelation(
            signal = envelope,
            fs = fs,
            minRate = MIN_VALID_BPM.toDouble(),
            maxRate = REFRACTORY_MAX_BPM.toDouble(),
            minCorrelation = 0.26
        )

        // 2. Estimasi pembanding via Peak-Prominence IBI
        val meanEnv = envelope.average()
        val stdEnv = computeRms(envelope)
        val minEnergyFloor = minSignalRms * minSignalRms * 0.25
        val threshold = meanEnv + max(0.55 * stdEnv, minEnergyFloor)
        val minProminence = 0.40 * stdEnv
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
                if (abs(acfBpmRaw - peakBpmRaw) <= 10.0) {
                    (0.65 * acfBpmRaw + 0.35 * peakBpmRaw).roundToInt()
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
        // 1. Estimasi utama via Harmonic-Corrected Autocorrelation pada band respirasi 0.10 - 0.72 Hz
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
                    (0.65 * acfRpmRaw + 0.35 * peakRpmRaw).roundToInt()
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