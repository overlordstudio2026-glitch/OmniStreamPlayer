package com.overlord.omnistream.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 尾段無聲自動切歌偵測核心（純演算法狀態機，無 Android 依賴，支援完整 JVM 單元測試）
 *
 * 取代原本的淡入淡出（Crossfade）：
 * - 歌曲全程維持 100% 原始音量，不做尾段淡出或開頭淡入。
 * - 當曲目進入尾段區間，且實際解碼輸出之 PCM 音訊已持續低於無聲門檻（RMS <= -45 dBFS 且 Peak <= -37 dBFS），
 *   即刻回傳 `true` 通知播放器直接切掉尾段空白並銜接下一首。
 * - 雙段門檻設計：
 *   - 剩餘 <= 12 秒：連續無聲達 1.4 秒即切歌（扣除 AudioTrack 約 0.25~0.75 秒緩衝後，聽感上幾乎是剛安靜就俐落銜接）
 *   - 剩餘 12~30 秒（如 YouTube MV 長片尾靜音）：需連續無聲達 2.5 秒才切歌，避免誤切副歌前的戲劇性停頓
 */
class TrailingSilenceDetector(
    var enabled: Boolean = true,
    val silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
    val silencePeakThreshold: Float = DEFAULT_SILENCE_PEAK_THRESHOLD,
    val nearEndSilenceMs: Long = DEFAULT_NEAR_END_SILENCE_MS,
    val farTailSilenceMs: Long = DEFAULT_FAR_TAIL_SILENCE_MS,
    val nearEndWindowMs: Long = DEFAULT_NEAR_END_WINDOW_MS,
    val tailWindowMaxMs: Long = DEFAULT_TAIL_WINDOW_MAX_MS,
    val minTrackDurationMs: Long = DEFAULT_MIN_TRACK_DURATION_MS,
    val minAudibleMsBeforeCut: Long = DEFAULT_MIN_AUDIBLE_MS_BEFORE_CUT
) {
    private var currentTrackId: String? = null
    private var triggeredTrackId: String? = null
    private var audibleDurationMs: Double = 0.0
    private var continuousSilenceMs: Double = 0.0

    @Synchronized
    fun resetForTrack(trackId: String?) {
        currentTrackId = trackId
        triggeredTrackId = null
        audibleDurationMs = 0.0
        continuousSilenceMs = 0.0
    }

    @Synchronized
    fun onFlush() {
        continuousSilenceMs = 0.0
    }

    @Synchronized
    fun getContinuousSilenceMs(): Long = continuousSilenceMs.toLong()

    @Synchronized
    fun getAudibleDurationMs(): Long = audibleDurationMs.toLong()

    /**
     * 計算目前播放位置位於尾段時所需的連續無聲門檻（ms）；若尚未進入尾段則回傳 null
     */
    fun requiredSilenceDurationMs(positionMs: Long, durationMs: Long): Long? {
        if (durationMs < minTrackDurationMs || positionMs < minAudibleMsBeforeCut) return null
        val remainingMs = durationMs - positionMs
        if (remainingMs <= 0L) return null

        val maxTailWindow = minOf(tailWindowMaxMs, (durationMs * 0.25).toLong()).coerceAtLeast(3_000L)
        if (remainingMs > maxTailWindow) return null

        return if (remainingMs <= nearEndWindowMs) nearEndSilenceMs else farTailSilenceMs
    }

    /**
     * 分析一塊 16-bit PCM 樣本陣列（便於單元測試與離線驗證）
     */
    @Synchronized
    fun analyzePcm16(
        samples: ShortArray,
        sampleCount: Int = samples.size,
        sampleRate: Int,
        channelCount: Int,
        positionMs: Long,
        durationMs: Long
    ): Boolean {
        if (!enabled || sampleCount <= 0 || sampleRate <= 0 || channelCount <= 0) return false
        val count = sampleCount.coerceAtMost(samples.size)
        var sumSq = 0.0
        var peak = 0f
        for (i in 0 until count) {
            val norm = abs(samples[i].toInt() / 32768f)
            sumSq += norm * norm
            if (norm > peak) peak = norm
        }
        val rms = sqrt(sumSq / count).toFloat()
        val frameCount = count / channelCount
        val chunkDurationMs = (frameCount * 1000.0) / sampleRate
        return evaluateChunk(rms, peak, chunkDurationMs, positionMs, durationMs)
    }

    /**
     * 零配置分析 Little-Endian 16-bit PCM ByteBuffer（不改變呼叫端 buffer position）
     */
    @Synchronized
    fun analyzePcm16Buffer(
        buffer: ByteBuffer,
        sampleRate: Int,
        channelCount: Int,
        positionMs: Long,
        durationMs: Long
    ): Boolean {
        if (!enabled || sampleRate <= 0 || channelCount <= 0) return false
        val remainingBytes = buffer.remaining()
        val sampleCount = remainingBytes / 2
        if (sampleCount <= 0) return false

        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var peak = 0f
        for (i in 0 until sampleCount) {
            val norm = abs(view.getShort().toInt() / 32768f)
            sumSq += norm * norm
            if (norm > peak) peak = norm
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()
        val frameCount = sampleCount / channelCount
        val chunkDurationMs = (frameCount * 1000.0) / sampleRate
        return evaluateChunk(rms, peak, chunkDurationMs, positionMs, durationMs)
    }

    /**
     * 零配置分析 Little-Endian 32-bit Float PCM ByteBuffer（不改變呼叫端 buffer position）
     */
    @Synchronized
    fun analyzePcmFloatBuffer(
        buffer: ByteBuffer,
        sampleRate: Int,
        channelCount: Int,
        positionMs: Long,
        durationMs: Long
    ): Boolean {
        if (!enabled || sampleRate <= 0 || channelCount <= 0) return false
        val remainingBytes = buffer.remaining()
        val sampleCount = remainingBytes / 4
        if (sampleCount <= 0) return false

        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var peak = 0f
        for (i in 0 until sampleCount) {
            val raw = view.getFloat()
            val norm = if (raw.isFinite()) abs(raw).coerceAtMost(1f) else 0f
            sumSq += norm * norm
            if (norm > peak) peak = norm
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()
        val frameCount = sampleCount / channelCount
        val chunkDurationMs = (frameCount * 1000.0) / sampleRate
        return evaluateChunk(rms, peak, chunkDurationMs, positionMs, durationMs)
    }

    private fun evaluateChunk(
        rms: Float,
        peak: Float,
        chunkDurationMs: Double,
        positionMs: Long,
        durationMs: Long
    ): Boolean {
        if (chunkDurationMs <= 0.0) return false

        val isSilentChunk = rms <= silenceRmsThreshold && peak <= silencePeakThreshold
        if (!isSilentChunk) {
            audibleDurationMs += chunkDurationMs
            continuousSilenceMs = 0.0
            return false
        }

        // 尚未聽到足夠的有效聲音（例如靜音前奏或剛起步），絕不誤切
        if (audibleDurationMs < minAudibleMsBeforeCut) {
            return false
        }

        val requiredSilenceMs = requiredSilenceDurationMs(positionMs, durationMs)
        if (requiredSilenceMs == null) {
            // 仍在曲目中段，不將中段停頓累積帶入尾段
            continuousSilenceMs = 0.0
            return false
        }

        continuousSilenceMs += chunkDurationMs
        if (continuousSilenceMs >= requiredSilenceMs && triggeredTrackId != currentTrackId) {
            triggeredTrackId = currentTrackId
            return true
        }
        return false
    }

    companion object {
        const val DEFAULT_SILENCE_RMS_THRESHOLD = 0.0056f    // 約 -45 dBFS
        const val DEFAULT_SILENCE_PEAK_THRESHOLD = 0.014f    // 約 -37 dBFS（保護輕柔人聲/鋼琴收尾）
        const val DEFAULT_NEAR_END_SILENCE_MS = 1400L        // 尾端 12 秒內持續無聲 1.4 秒即切歌
        const val DEFAULT_FAR_TAIL_SILENCE_MS = 2500L        // 剩餘 12~30 秒需持續無聲 2.5 秒才切歌
        const val DEFAULT_NEAR_END_WINDOW_MS = 12_000L
        const val DEFAULT_TAIL_WINDOW_MAX_MS = 30_000L
        const val DEFAULT_MIN_TRACK_DURATION_MS = 10_000L
        const val DEFAULT_MIN_AUDIBLE_MS_BEFORE_CUT = 1_000L
    }
}
