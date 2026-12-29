package com.overlord.omnistream.playback

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Media3 ExoPlayer 無損監聽型音訊處理器（Pass-through AudioProcessor）：
 * - 原樣轉傳所有 PCM 位元組，絕不改變音量、不做淡入淡出、無需 RECORD_AUDIO 權限
 * - 透過 [TrailingSilenceDetector] 偵測歌曲尾段進入持續無聲時，立即觸發回呼直接切接下一首
 */
@OptIn(UnstableApi::class)
class TrailingSilenceAudioProcessor(
    private val detector: TrailingSilenceDetector = TrailingSilenceDetector(),
    private val onTrailingSilenceDetected: (trackId: String?) -> Unit
) : BaseAudioProcessor() {

    @Volatile
    private var activeTrackId: String? = null
    @Volatile
    private var basePositionMs: Long = 0L
    @Volatile
    private var basePositionRealtimeMs: Long = 0L
    @Volatile
    private var trackDurationMs: Long = C.TIME_UNSET
    @Volatile
    private var isPlayingSnapshot: Boolean = false

    fun onTrackChanged(trackId: String?, durationMs: Long = C.TIME_UNSET, positionMs: Long = 0L) {
        activeTrackId = trackId
        trackDurationMs = durationMs
        basePositionMs = positionMs.coerceAtLeast(0L)
        basePositionRealtimeMs = SystemClock.elapsedRealtime()
        detector.resetForTrack(trackId)
    }

    fun onSeek(positionMs: Long) {
        basePositionMs = positionMs.coerceAtLeast(0L)
        basePositionRealtimeMs = SystemClock.elapsedRealtime()
        detector.onFlush()
    }

    fun updatePlaybackSnapshot(
        trackId: String?,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean
    ) {
        if (trackId != activeTrackId) {
            onTrackChanged(trackId, durationMs, positionMs)
        } else {
            basePositionMs = positionMs.coerceAtLeast(0L)
            basePositionRealtimeMs = SystemClock.elapsedRealtime()
            if (durationMs > 0L && durationMs != C.TIME_UNSET) {
                trackDurationMs = durationMs
            }
        }
        isPlayingSnapshot = isPlaying
    }

    private fun estimateCurrentPositionMs(): Long {
        val base = basePositionMs
        if (!isPlayingSnapshot) return base
        val elapsed = (SystemClock.elapsedRealtime() - basePositionRealtimeMs).coerceIn(0L, 5_000L)
        return base + elapsed
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // 僅監聽標準 PCM 16-bit / Float；其他透傳格式安全回傳 NOT_SET（完全不介入且不拋錯）
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val format = inputAudioFormat
        val duration = trackDurationMs
        if (isPlayingSnapshot && duration > 0L && duration != C.TIME_UNSET && format != AudioProcessor.AudioFormat.NOT_SET) {
            val posMs = estimateCurrentPositionMs()
            val shouldCut = when (format.encoding) {
                C.ENCODING_PCM_16BIT -> detector.analyzePcm16Buffer(
                    buffer = inputBuffer,
                    sampleRate = format.sampleRate,
                    channelCount = format.channelCount,
                    positionMs = posMs,
                    durationMs = duration
                )
                C.ENCODING_PCM_FLOAT -> detector.analyzePcmFloatBuffer(
                    buffer = inputBuffer,
                    sampleRate = format.sampleRate,
                    channelCount = format.channelCount,
                    positionMs = posMs,
                    durationMs = duration
                )
                else -> false
            }
            if (shouldCut) {
                val trackIdToCut = activeTrackId
                onTrailingSilenceDetected(trackIdToCut)
            }
        }

        // 無損原樣複製 PCM 資料至下游 AudioSink（零淡出、零失真）
        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()
    }

    override fun onFlush() {
        detector.onFlush()
    }

    override fun onReset() {
        detector.onFlush()
    }
}
