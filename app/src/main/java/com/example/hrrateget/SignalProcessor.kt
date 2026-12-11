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

/**
 * Pemroses sinyal HR (seismokardiografi/giroskardiografi) & RR (akselerometer/giroskop)
 * dari sensor internal smartphone yang diletakkan di dada.
 *
 * Revisi utama dibanding versi sebelumnya (sumber error tinggi):
 *  1. Resampling 100 Hz (bukan 50 Hz) agar energi SCG 5-30 Hz tidak ter-alias/hilang.
 *  2. Tidak lagi memakai ambang RMS absolut (sangat bergantung HP & berat ponsel) sebagai gerbang
 *     validitas HR; diganti indeks periodisitas (puncak autokorelasi ternormalisasi).
 *  3. Fusi multi-kanal: envelope energi dari sumbu normal-dada, 3 sumbu akselerometer, dan 3 sumbu
 *     giroskop digabung pada domain autokorelasi dengan bobot = periodisitas masing-masing kanal.
 *  4. Pemilihan periode dengan "subharmonic summation" di domain lag (r(T), r(2T), r(3T)) lalu
 *     memilih lag terkecil yang skornya mendekati maksimum -> mencegah hasil 1/2x (2T) maupun 2x (S1-S2).
 *  5. Pelacakan periode antar-update (tracking) + refinement IBI dari deteksi puncak.
 *  6. RR dihitung dengan penghitungan siklus napas (advanced counting) pada jendela 30 detik,
 *     bukan autokorelasi, agar tidak terkunci pada drift lambat (penyebab RR terbaca terlalu kecil).
 *  7. Masa tenggang sebelum melaporkan asistol/apnea agar satu jendela gagal tidak memicu alarm palsu.
 */
class SignalProcessor(private val maxSamples: Int = 20000) {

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
        // Laju cuplik seragam hasil interpolasi (adaptif: 100 Hz bila sensor mampu >= 80 Hz)
        private const val HIGH_SAMPLE_RATE_HZ = 100.0
        private const val LOW_SAMPLE_RATE_HZ = 50.0
        private const val MAX_BUFFER_DURATION_SEC = 32.0
        private const val MIN_WINDOW_DURATION_SEC = 4.0

        // Rentang tampilan HR ANSI/AAMI EC13 (30-200 BPM)
        private const val MIN_VALID_BPM = 30
        private const val MAX_VALID_BPM = 200
        private const val HR_SEARCH_MIN_BPM = 30.0
        private const val HR_SEARCH_MAX_BPM = 200.0
        private const val BPM_SUBWINDOW_SEC = 8.0             // jendela HR 8 detik -> waktu respons HR <= 10 detik (EC13)

        // Deteksi artefak gerakan & orientasi
        private const val MOTION_OVERLOAD_WINDOW_SEC = 2.5
        private const val MOTION_OVERLOAD_THRESHOLD = 0.75    // m/s^2
        private const val MOTION_HPF_CUTOFF_HZ = 0.5
        // Setelah guncangan (mis. saat HP diletakkan di dada), data sebelum guncangan + margin
        // pengendapan dibuang dari buffer agar tidak mencemari jendela RR 30 detik.
        private const val POST_MOTION_SETTLE_SEC = 5.0
        private const val MIN_GRAVITY_MAG = 7.5               // m/s^2
        private const val MAX_GRAVITY_MAG = 12.2              // m/s^2
        private const val MIN_CHEST_NORMAL_RATIO = 0.65

        // Filter kanal jantung
        private const val HEART_HPF_CUTOFF_HZ = 5.0           // buang napas & goyangan dada
        private const val HEART_LPF_CUTOFF_HZ = 30.0          // dibatasi 0,4*fs
        private const val HEART_ENVELOPE_LPF_HZ = 6.0         // envelope energi (S1/S2 tetap terpisah)
        private const val MIN_HR_PERIODICITY = 0.22           // indeks periodisitas minimum
        private const val MIN_GYRO_ACTIVITY = 1e-4            // rad/s; di bawah ini dianggap tanpa giroskop

        // Respirasi (acuan monitor dewasa IEC 80601-2-49)
        private const val RPM_SUBWINDOW_SEC = 30.0
        private const val MIN_RESP_DURATION_SEC = 15.0        // minimal 15 detik sebelum RR ditampilkan (Romano et al., 2022)
        private const val MIN_VALID_RPM = 4
        private const val MAX_VALID_RPM = 60
        private const val RESP_HPF_CUTOFF_HZ = 0.08
        private const val RESP_LPF_CUTOFF_HZ = 1.0
        private const val RESP_DECIMATED_RATE_HZ = 10.0
        // Penghitungan napas "advanced counting" (Schafer & Kratky, 2008)
        private const val RESP_COUNT_THRESHOLD_Q3 = 0.30      // ambang swing = 0,3 x kuartil-3 swing
        private const val MIN_RESP_CYCLES = 2                  // minimal 2 siklus lengkap
        private const val MAX_BREATH_INTERVAL_CV = 0.35        // tolak pola yang terlalu tidak teratur
        private const val CHANNEL_AGREEMENT_FRAC = 0.12

        // Pemilihan periode (subharmonic summation + tracking)
        private const val SELECT_FRACTION = 0.80
        private const val TRACK_FRACTION = 0.60
        private const val TRACK_TOLERANCE = 0.15

        // Jumlah update (~1 detik) gagal berturut-turut setelah terkunci sebelum lapor <30 / <4
        private const val LOSS_GRACE_UPDATES = 3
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

    private data class PeriodEstimate(val lagSamples: Double, val periodicity: Double)

    private val samples = ArrayDeque<RawSample>()

    // Status pelacakan antar-update
    private var hasLockedHeartSignal = false
    private var hasLockedRespSignal = false
    private var lastBpm: Int? = null
    private var lastRpm: Int? = null
    private var heartMissCount = 0
    private var respMissCount = 0

    fun clear() {
        samples.clear()
        resetTracking()
    }

    private fun resetTracking() {
        hasLockedHeartSignal = false
        hasLockedRespSignal = false
        lastBpm = null
        lastRpm = null
        heartMissCount = 0
        respMissCount = 0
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
        // Abaikan timestamp yang tidak monoton (bisa terjadi pada beberapa HAL sensor)
        if (samples.isNotEmpty() && timestampSec <= samples.last().timestampSec) return
        samples.addLast(
            RawSample(
                timestampSec, rawX.toDouble(), rawY.toDouble(), rawZ.toDouble(),
                gyroX.toDouble(), gyroY.toDouble(), gyroZ.toDouble()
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

    private fun invalidResult(quality: SignalQuality, durationSec: Double) = ProcessResult(
        quality = quality,
        durationSec = durationSec,
        bpm = null,
        bpmStatus = RateStatus.INVALID,
        rpm = null,
        rpmStatus = RateStatus.INVALID
    )

    fun processWindow(): ProcessResult {
        val durationSec = getWindowDuration()
        if (samples.size < 20 || durationSec < MIN_WINDOW_DURATION_SEC) {
            return invalidResult(SignalQuality.INSUFFICIENT_DATA, durationSec)
        }

        val n0 = samples.size
        val rawTimes = DoubleArray(n0) { samples[it].timestampSec }
        val rawX = DoubleArray(n0) { samples[it].rawX }
        val rawY = DoubleArray(n0) { samples[it].rawY }
        val rawZ = DoubleArray(n0) { samples[it].rawZ }
        val rawGx = DoubleArray(n0) { samples[it].gyroX }
        val rawGy = DoubleArray(n0) { samples[it].gyroY }
        val rawGz = DoubleArray(n0) { samples[it].gyroZ }

        // Laju cuplik adaptif sesuai kemampuan sensor HP
        val diffs = DoubleArray(n0 - 1) { rawTimes[it + 1] - rawTimes[it] }
        val medianDt = medianOf(diffs)
        val fs = if (medianDt > 0 && 1.0 / medianDt >= 80.0) HIGH_SAMPLE_RATE_HZ else LOW_SAMPLE_RATE_HZ

        val uniformLen = floor(durationSec * fs).toInt() + 1
        if (uniformLen < 20) return invalidResult(SignalQuality.INSUFFICIENT_DATA, durationSec)

        val t0 = rawTimes.first()
        val times = DoubleArray(uniformLen) { t0 + it / fs }
        val xU = resampleUniform(rawTimes, rawX, times)
        val yU = resampleUniform(rawTimes, rawY, times)
        val zU = resampleUniform(rawTimes, rawZ, times)
        val gxU = resampleUniform(rawTimes, rawGx, times)
        val gyU = resampleUniform(rawTimes, rawGy, times)
        val gzU = resampleUniform(rawTimes, rawGz, times)

        // 1. Artefak gerakan kasar (dicek pada SELURUH buffer, sebelum cek orientasi)
        val dynX = filtFilt(xU, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val dynY = filtFilt(yU, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        val dynZ = filtFilt(zU, fs, MOTION_HPF_CUTOFF_HZ, highPass = true)
        var lastArtifactIdx = -1
        for (i in uniformLen - 1 downTo 0) {
            val mag = sqrt(dynX[i] * dynX[i] + dynY[i] * dynY[i] + dynZ[i] * dynZ[i])
            if (mag > MOTION_OVERLOAD_THRESHOLD) { lastArtifactIdx = i; break }
        }
        if (lastArtifactIdx >= 0) {
            val artifactTime = times[lastArtifactIdx]
            if (times[uniformLen - 1] - artifactTime <= MOTION_OVERLOAD_WINDOW_SEC) {
                // guncangan masih berlangsung
                resetTracking()
                return invalidResult(SignalQuality.MOTION_ARTIFACT_OVERLOAD, durationSec)
            }
            // guncangan sudah lewat: buang data lama yang tercemar lalu proses ulang
            val cutTime = artifactTime + POST_MOTION_SETTLE_SEC
            val before = samples.size
            while (samples.isNotEmpty() && samples.first().timestampSec < cutTime) samples.removeFirst()
            resetTracking()
            if (samples.size < before) return processWindow()
        }

        // 2. Cek vektor gravitasi & posisi layar menghadap atas di dada
        val xMean = xU.average()
        val yMean = yU.average()
        val zMean = zU.average()
        val gMag = sqrt(xMean * xMean + yMean * yMean + zMean * zMean)
        if (gMag < MIN_GRAVITY_MAG || gMag > MAX_GRAVITY_MAG || (abs(zMean) / gMag) < MIN_CHEST_NORMAL_RATIO) {
            resetTracking()
            return invalidResult(SignalQuality.LOW_SIGNAL_OR_NO_CONTACT, durationSec)
        }

        val xC = DoubleArray(uniformLen) { xU[it] - xMean }
        val yC = DoubleArray(uniformLen) { yU[it] - yMean }
        val zC = DoubleArray(uniformLen) { zU[it] - zMean }
        val gxMean = gxU.average()
        val gyMean = gyU.average()
        val gzMean = gzU.average()
        val gxC = DoubleArray(uniformLen) { gxU[it] - gxMean }
        val gyC = DoubleArray(uniformLen) { gyU[it] - gyMean }
        val gzC = DoubleArray(uniformLen) { gzU[it] - gzMean }

        val ux = xMean / gMag
        val uy = yMean / gMag
        val uz = zMean / gMag
        val chestNormal = DoubleArray(uniformLen) { xC[it] * ux + yC[it] * uy + zC[it] * uz }

        val hasGyro = computeRms(gxC) + computeRms(gyC) + computeRms(gzC) > MIN_GYRO_ACTIVITY

        // 3. Detak jantung
        val rawBpm = estimateHeartRate(fs, uniformLen, chestNormal, xC, yC, zC, gxC, gyC, gzC, hasGyro)
        val bpm: Int?
        val bpmStatus: RateStatus
        if (rawBpm != null) {
            hasLockedHeartSignal = true
            heartMissCount = 0
            lastBpm = rawBpm
            bpm = rawBpm
            bpmStatus = classify(rawBpm, MIN_VALID_BPM, MAX_VALID_BPM)
        } else if (hasLockedHeartSignal) {
            heartMissCount++
            if (heartMissCount <= LOSS_GRACE_UPDATES && lastBpm != null) {
                bpm = lastBpm                       // tahan nilai terakhir sebentar
                bpmStatus = classify(lastBpm!!, MIN_VALID_BPM, MAX_VALID_BPM)
            } else {
                bpm = 0                             // sinyal hilang setelah terkunci -> kemungkinan asistol
                bpmStatus = RateStatus.BELOW_RANGE
                lastBpm = null
            }
        } else {
            bpm = null
            bpmStatus = RateStatus.INVALID
        }

        // 4. Respirasi
        val rpmStartIdx = (uniformLen - (RPM_SUBWINDOW_SEC * fs).roundToInt()).coerceAtLeast(0)
        val respDuration = times[uniformLen - 1] - times[rpmStartIdx]
        val rpm: Int?
        val rpmStatus: RateStatus
        if (respDuration < MIN_RESP_DURATION_SEC) {
            rpm = null
            rpmStatus = RateStatus.INVALID
        } else {
            val rawRpm = estimateRespirationRate(fs, rpmStartIdx, xC, yC, zC, gxC, gyC, gzC, hasGyro)
            if (rawRpm != null) {
                hasLockedRespSignal = true
                respMissCount = 0
                lastRpm = rawRpm
                rpm = rawRpm
                rpmStatus = classify(rawRpm, MIN_VALID_RPM, MAX_VALID_RPM)
            } else if (hasLockedRespSignal) {
                respMissCount++
                if (respMissCount <= LOSS_GRACE_UPDATES && lastRpm != null) {
                    rpm = lastRpm
                    rpmStatus = classify(lastRpm!!, MIN_VALID_RPM, MAX_VALID_RPM)
                } else {
                    rpm = 0
                    rpmStatus = RateStatus.BELOW_RANGE
                    lastRpm = null
                }
            } else {
                rpm = null
                rpmStatus = RateStatus.INVALID
            }
        }

        val hrMissing = bpmStatus == RateStatus.INVALID
        val rrMissing = rpmStatus == RateStatus.INVALID
        if (hrMissing && rrMissing && respDuration >= MIN_RESP_DURATION_SEC) {
            return invalidResult(SignalQuality.LOW_SIGNAL_OR_NO_CONTACT, durationSec)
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

    // ------------------------------------------------------------------------------------------
    // Estimasi HR: envelope energi multi-kanal -> ACF tergabung -> subharmonic summation
    // ------------------------------------------------------------------------------------------
    private fun estimateHeartRate(
        fs: Double,
        uniformLen: Int,
        chestNormal: DoubleArray,
        xC: DoubleArray, yC: DoubleArray, zC: DoubleArray,
        gxC: DoubleArray, gyC: DoubleArray, gzC: DoubleArray,
        hasGyro: Boolean
    ): Int? {
        val startIdx = (uniformLen - (BPM_SUBWINDOW_SEC * fs).roundToInt()).coerceAtLeast(0)
        val n = uniformLen - startIdx
        if (n < (2.0 * fs).toInt()) return null
        val lpf = min(HEART_LPF_CUTOFF_HZ, 0.4 * fs)

        val channels = mutableListOf(chestNormal, xC, yC, zC)
        if (hasGyro) {
            channels.add(gxC); channels.add(gyC); channels.add(gzC)
        }

        val maxLag = (0.66 * n).toInt()
        val minLag = floor(fs * 60.0 / HR_SEARCH_MAX_BPM).toInt()
        val maxSearchLag = min(maxLag - 1, ceil(fs * 60.0 / HR_SEARCH_MIN_BPM).toInt())
        if (maxSearchLag <= minLag + 2) return null

        val fusedAcf = DoubleArray(maxLag + 1)
        val fusedEnv = DoubleArray(n)
        var weightSum = 0.0
        for (ch in channels) {
            // filter dijalankan pada seluruh buffer agar transien tepi tidak masuk jendela HR
            val bp = filtFilt(filtFilt(ch, fs, HEART_HPF_CUTOFF_HZ, true), fs, lpf, false)
            val energy = DoubleArray(n) { val v = bp[startIdx + it]; v * v }
            val env = filtFilt(energy, fs, HEART_ENVELOPE_LPF_HZ, false)
            val scale = medianOf(env) + 1e-12
            for (i in env.indices) env[i] /= scale
            val acf = normalizedAcf(env, maxLag)
            var peak = 0.0
            for (lag in minLag..maxSearchLag) if (acf[lag] > peak) peak = acf[lag]
            val w = peak * peak
            if (w <= 0.0) continue
            weightSum += w
            for (i in fusedAcf.indices) fusedAcf[i] += w * acf[i]
            for (i in fusedEnv.indices) fusedEnv[i] += w * env[i]
        }
        if (weightSum <= 0.0) return null
        for (i in fusedAcf.indices) fusedAcf[i] /= weightSum
        for (i in fusedEnv.indices) fusedEnv[i] /= weightSum

        val prevLag = lastBpm?.takeIf { it > 0 }?.let { fs * 60.0 / it }
        val est = periodFromAcf(fusedAcf, fs, HR_SEARCH_MIN_BPM, HR_SEARCH_MAX_BPM, maxLag, prevLag) ?: return null
        if (est.periodicity < MIN_HR_PERIODICITY) return null

        val refined = refinePeriodByPeaks(fusedEnv, est.lagSamples)
        val period = if (refined != null) 0.5 * (est.lagSamples + refined) else est.lagSamples
        return (60.0 * fs / period).roundToInt()
    }

    // ------------------------------------------------------------------------------------------
    // Estimasi RR: PCA akselerometer (ARG) + PCA giroskop (GRG) -> decimation 10 Hz ->
    // penghitungan siklus napas (advanced counting) pada tiap kanal -> fusi.
    //
    // Mengapa tidak lagi memakai autokorelasi: pada data nyata, napas tidak teratur
    // (variasi interval 10-25 %) dan ada drift lambat akibat pergeseran posisi tubuh/jaringan.
    // ACF lalu terkunci pada komponen lambat tsb sehingga RR terbaca jauh lebih kecil (4-7 BrPM).
    // Penghitungan puncak-lembah dengan ambang hysteresis adaptif tetap menghitung setiap napas
    // meskipun baseline bergeser.
    // ------------------------------------------------------------------------------------------
    private data class BreathCount(val rpm: Double, val cycles: Int, val cv: Double, val isArg: Boolean = true)

    private fun estimateRespirationRate(
        fs: Double,
        startIdx: Int,
        xC: DoubleArray, yC: DoubleArray, zC: DoubleArray,
        gxC: DoubleArray, gyC: DoubleArray, gzC: DoubleArray,
        hasGyro: Boolean
    ): Int? {
        val decim = max(1, (fs / RESP_DECIMATED_RATE_HZ).roundToInt())
        val fsR = fs / decim

        fun respBand(sig: DoubleArray): DoubleArray {
            val f = filtFilt(filtFilt(sig, fs, RESP_HPF_CUTOFF_HZ, true), fs, RESP_LPF_CUTOFF_HZ, false)
            val len = (f.size - startIdx + decim - 1) / decim
            return DoubleArray(len) { f[startIdx + it * decim] }
        }

        val signals = mutableListOf<DoubleArray>()
        signals.add(extractPrincipalComponent3D(respBand(xC), respBand(yC), respBand(zC)))
        if (hasGyro) {
            signals.add(extractPrincipalComponent3D(respBand(gxC), respBand(gyC), respBand(gzC)))
        }

        val estimates = signals.mapIndexedNotNull { i, sig -> countBreaths(sig, fsR)?.copy(isArg = i == 0) }
            .filter { it.cycles >= MIN_RESP_CYCLES && it.cv <= MAX_BREATH_INTERVAL_CV }
        if (estimates.isEmpty()) return null

        // Prioritas kanal ARG (PPV deteksi napas lebih tinggi daripada GRG, Cinotti et al. 2025);
        // GRG dipakai bila ARG tidak valid, dan dirata-rata bila kedua kanal sepakat.
        val arg = estimates.firstOrNull { it.isArg }
        val grg = estimates.firstOrNull { !it.isArg }
        val rate = when {
            arg != null && grg != null &&
                    abs(arg.rpm - grg.rpm) <= max(2.0, CHANNEL_AGREEMENT_FRAC * arg.rpm) -> 0.5 * (arg.rpm + grg.rpm)
            arg != null -> arg.rpm
            else -> grg!!.rpm
        }
        return rate.roundToInt()
    }

    /**
     * "Advanced counting" (Schafer & Kratky, Ann Biomed Eng 2008):
     * 1) cari semua maksimum & minimum lokal (dibuat selang-seling),
     * 2) ambang = 0,3 x kuartil-3 dari selisih vertikal ekstrem berurutan,
     * 3) hapus berulang pasangan ekstrem dengan selisih terkecil di bawah ambang,
     * 4) satu siklus napas = jarak antar-maksimum berurutan.
     */
    private fun countBreaths(raw: DoubleArray, fsR: Double): BreathCount? {
        if (raw.size < 5) return null
        val s = detrendQuadratic(raw)   // langkah "detrend" Count-adv: buang sisa tren pengendapan HP
        val idx = mutableListOf<Int>()
        val type = mutableListOf<Int>()        // +1 = maksimum, -1 = minimum

        fun pushExtremum(i: Int, t: Int) {
            if (type.isNotEmpty() && type.last() == t) {
                val j = idx.last()
                if ((t == 1 && s[i] > s[j]) || (t == -1 && s[i] < s[j])) idx[idx.lastIndex] = i
            } else {
                idx.add(i); type.add(t)
            }
        }

        for (i in 1 until s.size - 1) {
            val d0 = s[i] - s[i - 1]
            val d1 = s[i + 1] - s[i]
            if (d0 > 0 && d1 <= 0) pushExtremum(i, 1)
            else if (d0 < 0 && d1 >= 0) pushExtremum(i, -1)
        }
        if (idx.size < 4) return null

        val swings0 = DoubleArray(idx.size - 1) { abs(s[idx[it + 1]] - s[idx[it]]) }
        val threshold = RESP_COUNT_THRESHOLD_Q3 * percentileOf(swings0, 0.75)

        while (idx.size >= 4) {
            var kMin = 0
            var minSwing = Double.POSITIVE_INFINITY
            for (k in 0 until idx.size - 1) {
                val sw = abs(s[idx[k + 1]] - s[idx[k]])
                if (sw < minSwing) { minSwing = sw; kMin = k }
            }
            if (minSwing >= threshold) break
            // hapus pasangan ekstrem kecil lalu gabungkan ekstrem bertipe sama yang kini bersebelahan
            idx.removeAt(kMin); type.removeAt(kMin)
            idx.removeAt(kMin); type.removeAt(kMin)
            var k = 1
            while (k < idx.size) {
                if (type[k] == type[k - 1]) {
                    val keepLater = if (type[k] == 1) s[idx[k]] > s[idx[k - 1]] else s[idx[k]] < s[idx[k - 1]]
                    if (keepLater) { idx.removeAt(k - 1); type.removeAt(k - 1) } else { idx.removeAt(k); type.removeAt(k) }
                } else {
                    k++
                }
            }
        }

        val maxima = idx.filterIndexed { i, _ -> type[i] == 1 }
        if (maxima.size < 3) return null
        val intervals = DoubleArray(maxima.size - 1) { (maxima[it + 1] - maxima[it]) / fsR }
        val mean = intervals.average()
        if (mean <= 0.0) return null
        var ss = 0.0
        for (v in intervals) ss += (v - mean) * (v - mean)
        val cv = sqrt(ss / intervals.size) / mean
        return BreathCount(60.0 / mean, intervals.size, cv)
    }

    // ------------------------------------------------------------------------------------------
    // Utilitas estimasi periode
    // ------------------------------------------------------------------------------------------

    /** Autokorelasi ternormalisasi (unbiased), r[0] = 1. */
    private fun normalizedAcf(signal: DoubleArray, maxLag: Int): DoubleArray {
        val n = signal.size
        val out = DoubleArray(maxLag + 1)
        if (n < 4) return out
        val mean = signal.average()
        val c = DoubleArray(n) { signal[it] - mean }
        var r0 = 0.0
        for (v in c) r0 += v * v
        if (r0 <= 1e-18) return out
        val lagLimit = min(maxLag, n - 1)
        for (lag in 0..lagLimit) {
            var s = 0.0
            for (i in 0 until n - lag) s += c[i] * c[i + lag]
            out[lag] = (s / r0) * n.toDouble() / (n - lag).toDouble()
        }
        return out
    }

    private fun localMaxNear(r: DoubleArray, center: Double, tol: Double): Double {
        val lo = max(1, floor(center - tol).toInt())
        val hi = min(r.size - 2, ceil(center + tol).toInt())
        if (hi < lo) return Double.NaN
        var m = Double.NEGATIVE_INFINITY
        for (i in lo..hi) if (r[i] > m) m = r[i]
        return m
    }

    /**
     * Subharmonic summation di domain lag: skor(lag) = rata-rata r(k*lag), k = 1..3.
     * Periode sebenarnya T memiliki r(T), r(2T), r(3T) tinggi; kandidat T/2 (interval S1-S2)
     * gagal di r(1,5T); kandidat 2T/3T disingkirkan dengan memilih lag terkecil yang skornya
     * >= SELECT_FRACTION x skor terbaik. Bila ada estimasi sebelumnya, kandidat di dekatnya
     * diprioritaskan (tracking) selama skornya >= TRACK_FRACTION x skor terbaik.
     */
    private fun periodFromAcf(
        r: DoubleArray,
        fs: Double,
        minRate: Double,
        maxRate: Double,
        maxUsableLag: Int,
        prevLag: Double?
    ): PeriodEstimate? {
        val minLag = max(2, floor(fs * 60.0 / maxRate).toInt())
        val maxLag = min(r.size - 2, ceil(fs * 60.0 / minRate).toInt())
        if (maxLag <= minLag + 2) return null

        val lags = mutableListOf<Int>()
        val scores = mutableListOf<Double>()
        var best = Double.NEGATIVE_INFINITY
        for (lag in minLag..maxLag) {
            if (!(r[lag] > 0 && r[lag] >= r[lag - 1] && r[lag] >= r[lag + 1])) continue
            var sum = r[lag]
            var cnt = 1
            for (k in 2..3) {
                if (k * lag > maxUsableLag) break
                val v = localMaxNear(r, (k * lag).toDouble(), max(1.0, 0.06 * k * lag))
                if (!v.isNaN()) { sum += v; cnt++ }
            }
            val score = sum / cnt
            lags.add(lag); scores.add(score)
            if (score > best) best = score
        }
        if (lags.isEmpty() || best <= 0.0) return null

        var chosen = -1
        if (prevLag != null) {
            var bestNear = Double.NEGATIVE_INFINITY
            for (i in lags.indices) {
                if (abs(lags[i] - prevLag) <= TRACK_TOLERANCE * prevLag &&
                    scores[i] >= TRACK_FRACTION * best && scores[i] > bestNear
                ) {
                    bestNear = scores[i]; chosen = i
                }
            }
        }
        if (chosen < 0) {
            for (i in lags.indices) {               // lags sudah terurut naik
                if (scores[i] >= SELECT_FRACTION * best) { chosen = i; break }
            }
        }
        if (chosen < 0) return null

        val lag = lags[chosen]
        val p = r[lag - 1]
        val c = r[lag]
        val nx = r[lag + 1]
        val d = p - 2.0 * c + nx
        val delta = if (abs(d) > 1e-12) (0.5 * (p - nx) / d).coerceIn(-0.5, 0.5) else 0.0
        return PeriodEstimate(lag + delta, r[lag])
    }

    /** Deteksi puncak dengan periode refrakter 0,6*T; kembalikan rata-rata IBI bila konsisten. */
    private fun refinePeriodByPeaks(env: DoubleArray, lag: Double): Double? {
        val minDist = (0.6 * lag).toInt().coerceAtLeast(1)
        val thr = percentileOf(env, 0.60)
        val peaks = mutableListOf<Int>()
        var i = 1
        while (i < env.size - 1) {
            if (env[i] > thr && env[i] >= env[i - 1] && env[i] > env[i + 1]) {
                val end = min(env.size, i + minDist)
                var j = i
                for (k in i until end) if (env[k] > env[j]) j = k
                if (peaks.isNotEmpty() && j - peaks.last() < minDist) {
                    if (env[j] > env[peaks.last()]) peaks[peaks.lastIndex] = j
                } else {
                    peaks.add(j)
                }
                i = j + 1
            } else {
                i++
            }
        }
        if (peaks.size < 3) return null
        val ibi = DoubleArray(peaks.size - 1) { (peaks[it + 1] - peaks[it]).toDouble() }
        val med = medianOf(ibi)
        if (abs(med - lag) > 0.12 * lag) return null
        val good = ibi.filter { abs(it - med) < 0.2 * med }
        return if (good.size >= 2) good.average() else null
    }

    /** Kurangi tren polinomial orde-2 (least squares) dari sinyal. */
    private fun detrendQuadratic(y: DoubleArray): DoubleArray {
        val n = y.size
        if (n < 3) return y.copyOf()
        // x dinormalisasi ke [-1, 1] untuk kestabilan numerik
        var s0 = 0.0; var s1 = 0.0; var s2 = 0.0; var s3 = 0.0; var s4 = 0.0
        var t0 = 0.0; var t1 = 0.0; var t2 = 0.0
        for (i in 0 until n) {
            val x = 2.0 * i / (n - 1) - 1.0
            val x2 = x * x
            s0 += 1.0; s1 += x; s2 += x2; s3 += x2 * x; s4 += x2 * x2
            t0 += y[i]; t1 += x * y[i]; t2 += x2 * y[i]
        }
        // selesaikan [s0 s1 s2; s1 s2 s3; s2 s3 s4] c = [t0 t1 t2] dengan aturan Cramer
        fun det(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double, g: Double, h: Double, k: Double) =
            a * (e * k - f * h) - b * (d * k - f * g) + c * (d * h - e * g)
        val dd = det(s0, s1, s2, s1, s2, s3, s2, s3, s4)
        if (abs(dd) < 1e-12) return y.copyOf()
        val c0 = det(t0, s1, s2, t1, s2, s3, t2, s3, s4) / dd
        val c1 = det(s0, t0, s2, s1, t1, s3, s2, t2, s4) / dd
        val c2 = det(s0, s1, t0, s1, s2, t1, s2, s3, t2) / dd
        return DoubleArray(n) { i ->
            val x = 2.0 * i / (n - 1) - 1.0
            y[i] - (c0 + c1 * x + c2 * x * x)
        }
    }

    /** PC1 sinyal 3-sumbu via power iteration (sumbu gerak napas dominan). */
    private fun extractPrincipalComponent3D(sx: DoubleArray, sy: DoubleArray, sz: DoubleArray): DoubleArray {
        val n = sx.size
        if (n == 0) return DoubleArray(0)
        var c00 = 0.0; var c01 = 0.0; var c02 = 0.0
        var c11 = 0.0; var c12 = 0.0; var c22 = 0.0
        for (i in 0 until n) {
            val x = sx[i]; val y = sy[i]; val z = sz[i]
            c00 += x * x; c01 += x * y; c02 += x * z
            c11 += y * y; c12 += y * z; c22 += z * z
        }
        var vx = 0.33; var vy = 0.67; var vz = 0.67
        repeat(20) {
            val nx = c00 * vx + c01 * vy + c02 * vz
            val ny = c01 * vx + c11 * vy + c12 * vz
            val nz = c02 * vx + c12 * vy + c22 * vz
            val norm = sqrt(nx * nx + ny * ny + nz * nz)
            if (norm <= 1e-15) return@repeat
            vx = nx / norm; vy = ny / norm; vz = nz / norm
        }
        return DoubleArray(n) { sx[it] * vx + sy[it] * vy + sz[it] * vz }
    }

    private fun classify(rate: Int, minValid: Int, maxValid: Int): RateStatus = when {
        rate < minValid -> RateStatus.BELOW_RANGE
        rate > maxValid -> RateStatus.ABOVE_RANGE
        else -> RateStatus.NORMAL
    }

    // ------------------------------------------------------------------------------------------
    // Utilitas umum
    // ------------------------------------------------------------------------------------------
    private fun resampleUniform(rawTimes: DoubleArray, rawValues: DoubleArray, targetTimes: DoubleArray): DoubleArray {
        val result = DoubleArray(targetTimes.size)
        var src = 0
        val maxSrc = rawTimes.lastIndex
        for (i in targetTimes.indices) {
            val t = targetTimes[i]
            while (src < maxSrc - 1 && rawTimes[src + 1] < t) src++
            val ta = rawTimes[src]
            val tb = rawTimes[src + 1]
            val dt = tb - ta
            result[i] = if (dt <= 1e-9) rawValues[src] else {
                val a = ((t - ta) / dt).coerceIn(0.0, 1.0)
                rawValues[src] + a * (rawValues[src + 1] - rawValues[src])
            }
        }
        return result
    }

    private fun computeRms(signal: DoubleArray): Double {
        if (signal.isEmpty()) return 0.0
        val mean = signal.average()
        var s = 0.0
        for (v in signal) { val d = v - mean; s += d * d }
        return sqrt(s / signal.size)
    }

    private fun medianOf(values: DoubleArray): Double = percentileOf(values, 0.5)

    private fun percentileOf(values: DoubleArray, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sortedArray()
        val pos = q * (sorted.size - 1)
        val lo = floor(pos).toInt()
        val hi = min(sorted.size - 1, lo + 1)
        return sorted[lo] + (pos - lo) * (sorted[hi] - sorted[lo])
    }

    /** Butterworth orde-2 zero-phase (forward-backward) dengan odd-reflection padding. */
    private fun filtFilt(input: DoubleArray, fs: Double, cutoffHz: Double, highPass: Boolean): DoubleArray {
        if (input.size < 4) return input.copyOf()
        val padLen = min(input.size - 1, (3.0 * fs).roundToInt().coerceAtLeast(4))
        val padded = DoubleArray(input.size + 2 * padLen)
        val first = input[0]
        for (i in 0 until padLen) padded[i] = 2.0 * first - input[padLen - i]
        for (i in input.indices) padded[padLen + i] = input[i]
        val last = input.last()
        val lastIdx = input.lastIndex
        for (i in 0 until padLen) padded[padLen + input.size + i] = 2.0 * last - input[lastIdx - 1 - i]

        val fwd = biquad(padded, fs, cutoffHz, highPass)
        fwd.reverse()
        val bwd = biquad(fwd, fs, cutoffHz, highPass)
        bwd.reverse()
        return bwd.copyOfRange(padLen, padLen + input.size)
    }

    private fun biquad(input: DoubleArray, fs: Double, cutoffHz: Double, highPass: Boolean): DoubleArray {
        val out = DoubleArray(input.size)
        if (input.isEmpty()) return out
        val fc = cutoffHz.coerceIn(0.01, 0.45 * fs)
        val k = tan(PI * fc / fs)
        val q = 0.7071067811865476
        val k2 = k * k
        val norm = 1.0 / (1.0 + k / q + k2)
        val b0: Double
        val b1: Double
        val b2: Double
        if (highPass) {
            b0 = norm; b1 = -2.0 * norm; b2 = norm
        } else {
            b0 = k2 * norm; b1 = 2.0 * b0; b2 = b0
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
            out[i] = y
        }
        return out
    }
}
