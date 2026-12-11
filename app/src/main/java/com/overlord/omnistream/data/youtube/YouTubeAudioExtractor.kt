package com.overlord.omnistream.data.youtube

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.concurrent.TimeUnit

data class YouTubeMediaInfo(
    val audioUrl: String,
    val title: String,
    val author: String,
    val durationMs: Long = 0L
)

/**
 * YouTube 純音訊與直接串流提取器：
 * 1. 主引擎：NewPipeExtractor v0.27.1（內建 JS 簽章解密、n-param 還原與最新 YouTube 客戶端協議）
 * 2. 備援引擎：Innertube 直連備援 (ANDROID 20.10.38 -> IOS 20.10.4 -> ANDROID_VR 1.61.48)
 */
class YouTubeAudioExtractor(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {

    internal class NewPipeOkHttpDownloader(
        private val okHttpClient: OkHttpClient
    ) : Downloader() {
        override fun execute(request: NpRequest): NpResponse {
            val httpMethod = request.httpMethod()
            val url = request.url()
            val headers = request.headers()
            val dataToSend = request.dataToSend()

            val requestBody = when {
                dataToSend != null -> dataToSend.toRequestBody(null)
                httpMethod.equals("POST", ignoreCase = true) || httpMethod.equals("PUT", ignoreCase = true) ->
                    ByteArray(0).toRequestBody(null)
                else -> null
            }

            val reqBuilder = Request.Builder()
                .method(httpMethod, requestBody)
                .url(url)
                .header("User-Agent", DEFAULT_BROWSER_UA)

            for ((headerName, headerValues) in headers) {
                reqBuilder.removeHeader(headerName)
                for (value in headerValues) {
                    reqBuilder.addHeader(headerName, value)
                }
            }

            okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code == 429) {
                    throw ReCaptchaException("reCaptcha Challenge requested", url)
                }
                val bodyString = response.body?.string() ?: ""
                val latestUrl = response.request.url.toString()
                return NpResponse(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    bodyString,
                    latestUrl
                )
            }
        }
    }

    companion object {
        private const val TAG = "YTAudioExtractor"
        internal const val DEFAULT_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val INNERTUBE_PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        private val VIDEO_ID_PATTERN =
            java.util.regex.Pattern.compile("(?:v=|v\\/|vi=|vi\\/|youtu\\.be\\/|embed\\/|shorts\\/|^)([a-zA-Z0-9_-]{11})(?:[^a-zA-Z0-9_-]|$)")

        @Volatile
        private var newPipeInitialized = false

        internal fun ensureNewPipeInitialized(okHttpClient: OkHttpClient) {
            if (newPipeInitialized) return
            synchronized(this) {
                if (!newPipeInitialized) {
                    NewPipe.init(NewPipeOkHttpDownloader(okHttpClient), Localization("zh", "TW"))
                    newPipeInitialized = true
                }
            }
        }

        /**
         * 全 App 統一判斷 YouTube 音訊網址是否尚未解析、為網頁網址，或 googlevideo 直鏈已過期（剩餘 < 5 分鐘）
         */
        fun isUrlExpiredOrUnresolved(uri: String?, nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
            val u = uri?.trim().orEmpty()
            if (u.isBlank() || u.contains("youtube.com/watch") || u.contains("youtu.be/")) return true
            if (u.contains("googlevideo.com") && u.contains("expire=")) {
                val expireMatch = Regex("[?&]expire=(\\d+)").find(u)
                if (expireMatch != null) {
                    val expireSec = expireMatch.groupValues[1].toLongOrNull() ?: 0L
                    if (expireSec <= nowSec + 300L) {
                        return true
                    }
                }
            }
            return false
        }

        /**
         * 從各種 YouTube 網址格式 (watch?v=, youtu.be/, shorts/, embed/, yt_ 前綴) 精準提取 11 位元 Video ID
         */
        fun extractVideoId(input: String): String {
            val trimmed = input.trim().removePrefix("yt_")
            val matcher = VIDEO_ID_PATTERN.matcher(trimmed)
            if (matcher.find()) {
                return matcher.group(1) ?: trimmed
            }
            if (trimmed.length == 11 && !trimmed.contains("/") && !trimmed.contains("?")) {
                return trimmed
            }
            return trimmed.substringBefore("&").substringBefore("?")
        }

        // 備援 Innertube 客戶端清單：ANDROID 20.10.38 -> IOS 20.10.4 -> ANDROID_VR 1.61.48
        private val CLIENT_CONFIGS = listOf(
            ClientConfig(
                name = "ANDROID",
                version = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip",
                extraContext = mapOf(
                    "androidSdkVersion" to 30,
                    "osName" to "Android",
                    "osVersion" to "11"
                )
            ),
            ClientConfig(
                name = "IOS",
                version = "20.10.4",
                userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                extraContext = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "osName" to "iPhone",
                    "osVersion" to "18.3.2.22D82"
                )
            ),
            ClientConfig(
                name = "ANDROID_VR",
                version = "1.61.48",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                extraContext = mapOf(
                    "deviceMake" to "Oculus",
                    "deviceModel" to "Quest 3",
                    "osName" to "Android",
                    "osVersion" to "12L",
                    "androidSdkVersion" to 32
                )
            )
        )
    }

    private data class ClientConfig(
        val name: String,
        val version: String,
        val userAgent: String,
        val extraContext: Map<String, Any>
    )

    suspend fun extractAudioStreamUrl(videoId: String): String? = withContext(Dispatchers.IO) {
        extractMediaInfo(videoId)?.audioUrl
    }

    suspend fun extractMediaInfo(videoId: String): YouTubeMediaInfo? = withContext(Dispatchers.IO) {
        val cleanId = extractVideoId(videoId)
        if (cleanId.isBlank()) return@withContext null

        // 1. 優先使用 NewPipeExtractor v0.27.1（完整支援 JS 簽章解密、n-param 還原與最新 YouTube 協議）
        extractViaNewPipe(cleanId)?.let { return@withContext it }

        // 2. 備援使用 Innertube 客戶端輪詢
        extractViaInnertubeFallback(cleanId)?.let { return@withContext it }

        Log.e(TAG, "All extraction methods failed for video $cleanId")
        return@withContext null
    }

    private fun extractViaNewPipe(cleanId: String): YouTubeMediaInfo? {
        return try {
            ensureNewPipeInitialized(client)
            val watchUrl = "https://www.youtube.com/watch?v=$cleanId"
            val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)

            val audioStreams = info.audioStreams
                .filter { it.isUrl && it.content.isNotBlank() }

            // 優先挑選 Progressive HTTP 的純音訊串流（m4a / webm，依位元率由高到低）
            val bestAudio = audioStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .sortedWith(
                    compareByDescending<org.schabi.newpipe.extractor.stream.AudioStream> {
                        val suffix = it.format?.suffix?.lowercase().orEmpty()
                        suffix == "m4a" || suffix == "webm"
                    }.thenByDescending { it.averageBitrate }
                )
                .firstOrNull()
                ?: audioStreams.maxByOrNull { it.averageBitrate }

            val chosenUrl = bestAudio?.content?.takeIf { it.isNotBlank() }
                ?: info.videoStreams
                    .filter { it.isUrl && it.content.isNotBlank() && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                    .maxByOrNull { it.bitrate }
                    ?.content

            if (!chosenUrl.isNullOrBlank()) {
                val title = info.name.orEmpty().ifBlank { "YouTube 音訊" }
                val author = info.uploaderName.orEmpty().ifBlank { "YouTube" }
                val durMs = if (info.duration > 0L) info.duration * 1000L else 0L
                Log.d(TAG, "Successfully extracted stream via NewPipeExtractor for $cleanId")
                YouTubeMediaInfo(
                    audioUrl = chosenUrl,
                    title = title,
                    author = author,
                    durationMs = durMs
                )
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "NewPipeExtractor failed for $cleanId: ${t.message}")
            null
        }
    }

    private fun extractViaInnertubeFallback(cleanId: String): YouTubeMediaInfo? {
        for (cfg in CLIENT_CONFIGS) {
            try {
                val clientObj = JSONObject().apply {
                    put("clientName", cfg.name)
                    put("clientVersion", cfg.version)
                    put("hl", "zh-TW")
                    put("gl", "TW")
                    for ((k, v) in cfg.extraContext) {
                        put(k, v)
                    }
                }

                val payload = JSONObject().apply {
                    put("context", JSONObject().apply {
                        put("client", clientObj)
                    })
                    put("videoId", cleanId)
                }

                val request = Request.Builder()
                    .url(INNERTUBE_PLAYER_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("User-Agent", cfg.userAgent)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body?.string() ?: return@use
                    val json = JSONObject(body)
                    val streamingData = json.optJSONObject("streamingData") ?: return@use
                    val videoDetails = json.optJSONObject("videoDetails")

                    val title = videoDetails?.optString("title").orEmpty().ifBlank { "YouTube 音訊" }
                    val author = videoDetails?.optString("author").orEmpty().ifBlank { "YouTube" }
                    val lengthSeconds = videoDetails?.optString("lengthSeconds")?.toLongOrNull() ?: 0L
                    val durationMs = lengthSeconds * 1000L

                    // 1. 優先尋找標準音訊 (itag 140 m4a / itag 251 opus)
                    val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats")
                    var bestAudioUrl: String? = null
                    var bestScore = -1

                    if (adaptiveFormats != null) {
                        for (i in 0 until adaptiveFormats.length()) {
                            val fmt = adaptiveFormats.getJSONObject(i)
                            val mimeType = fmt.optString("mimeType")
                            if (mimeType.contains("audio", ignoreCase = true)) {
                                val directUrl = fmt.optString("url")
                                if (directUrl.isNotBlank()) {
                                    val itag = fmt.optInt("itag", 0)
                                    val bitrate = fmt.optInt("bitrate", 0)
                                    val score = when (itag) {
                                        140 -> 1_000_000 + bitrate
                                        251 -> 900_000 + bitrate
                                        else -> bitrate
                                    }
                                    if (score > bestScore) {
                                        bestScore = score
                                        bestAudioUrl = directUrl
                                    }
                                }
                            }
                        }
                    }

                    // 2. 若無獨立純音訊，回退至 progressive formats (如 itag 18)
                    if (bestAudioUrl == null) {
                        val formats = streamingData.optJSONArray("formats")
                        if (formats != null) {
                            var maxProgBitrate = 0
                            for (i in 0 until formats.length()) {
                                val fmt = formats.getJSONObject(i)
                                val directUrl = fmt.optString("url")
                                val bitrate = fmt.optInt("bitrate", 0)
                                if (directUrl.isNotBlank() && bitrate > maxProgBitrate) {
                                    maxProgBitrate = bitrate
                                    bestAudioUrl = directUrl
                                }
                            }
                        }
                    }

                    if (bestAudioUrl != null) {
                        Log.d(TAG, "Successfully extracted fallback stream for $cleanId via ${cfg.name}")
                        return YouTubeMediaInfo(
                            audioUrl = bestAudioUrl,
                            title = title,
                            author = author,
                            durationMs = durationMs
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed extracting via ${cfg.name}: ${e.message}")
            }
        }
        return null
    }
}
