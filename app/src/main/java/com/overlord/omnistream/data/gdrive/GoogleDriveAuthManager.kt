package com.overlord.omnistream.data.gdrive

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class DriveAccountState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val displayName: String? = null,
    val isBusy: Boolean = false,
    val lastError: String? = null
)

sealed class DriveAuthStartOutcome {
    data class Authorized(val accessToken: String) : DriveAuthStartOutcome()
    data class NeedsResolution(val pendingIntent: PendingIntent) : DriveAuthStartOutcome()
    data class Failed(val message: String) : DriveAuthStartOutcome()
}

/**
 * Google Drive OAuth 2.0 授權管理器（基於現代 Google Identity Services AuthorizationClient）
 *
 * 設計原則：
 * - 僅向 Google 申請 `drive.readonly` 唯讀權限，不嵌入任何 client_secret 或 google-services.json
 * - 僅持久化非機密帳號識別資訊（email / displayName），絕不將 Access Token 寫入檔案或備份 JSON
 * - 支援前景登入、登出撤銷、以及 1 小時過期自動靜默續期（含 HTTP 401 clearToken 重試）
 * - OkHttp Bearer 注入嚴格限定於 `https://www.googleapis.com/drive/v3/...`，絕不外洩至其他網域
 */
class GoogleDriveAuthManager(
    context: Context,
    private val profileClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val appContext = context.applicationContext
    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val tokenMutex = Mutex()
    @Volatile
    private var cachedAccessToken: String? = null
    @Volatile
    private var tokenExpiresAtMs: Long = 0L

    private val _accountState = MutableStateFlow(loadPersistedState())
    val accountState: StateFlow<DriveAccountState> = _accountState.asStateFlow()

    var onTokenChanged: ((String?) -> Unit)? = null

    private fun loadPersistedState(): DriveAccountState {
        return try {
            val connected = prefs.getBoolean(KEY_CONNECTED, false)
            val email = prefs.getString(KEY_EMAIL, null)?.takeIf { it.isNotBlank() }
            val displayName = prefs.getString(KEY_DISPLAY_NAME, null)?.takeIf { it.isNotBlank() }
            DriveAccountState(
                isSignedIn = connected,
                email = email,
                displayName = displayName
            )
        } catch (_: Throwable) {
            DriveAccountState()
        }
    }

    private fun persistAccount(email: String?, displayName: String?) {
        try {
            prefs.edit()
                .putBoolean(KEY_CONNECTED, true)
                .putString(KEY_EMAIL, email)
                .putString(KEY_DISPLAY_NAME, displayName)
                .apply()
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to persist Google Drive account profile", e)
        }
    }

    private fun clearPersistedAccount() {
        try {
            prefs.edit().clear().apply()
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to clear persisted Google Drive account profile", e)
        }
    }

    /**
     * 發起前景 Google 帳號登入與雲端硬碟唯讀授權
     */
    suspend fun requestAuthorization(activity: Activity): DriveAuthStartOutcome {
        _accountState.value = _accountState.value.copy(isBusy = true, lastError = null)
        return try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(DRIVE_READONLY_SCOPE)))
                .build()
            val result = Identity.getAuthorizationClient(activity).authorize(request).awaitTask()
            val pendingIntent = result.pendingIntent
            if (result.hasResolution() && pendingIntent != null) {
                DriveAuthStartOutcome.NeedsResolution(pendingIntent)
            } else {
                val token = result.accessToken
                if (!token.isNullOrBlank()) {
                    completeAuthorizationWithToken(token)
                    DriveAuthStartOutcome.Authorized(token)
                } else {
                    val msg = "Google 授權完成但未取得存取憑證，請再試一次"
                    _accountState.value = _accountState.value.copy(isBusy = false, lastError = msg)
                    DriveAuthStartOutcome.Failed(msg)
                }
            }
        } catch (e: Exception) {
            val msg = formatThrowableError(e)
            Log.w(TAG, "requestAuthorization failed: $msg", e)
            _accountState.value = _accountState.value.copy(isBusy = false, lastError = msg)
            DriveAuthStartOutcome.Failed(msg)
        }
    }

    /**
     * 處理 Google 授權視窗（PendingIntent）回傳結果
     */
    suspend fun handleAuthorizationResult(activity: Activity, resultCode: Int, data: Intent?): DriveAuthStartOutcome {
        if (resultCode != Activity.RESULT_OK || data == null) {
            val msg = "已取消 Google 帳號登入"
            _accountState.value = _accountState.value.copy(isBusy = false, lastError = null)
            return DriveAuthStartOutcome.Failed(msg)
        }
        return try {
            val result = Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                completeAuthorizationWithToken(token)
                DriveAuthStartOutcome.Authorized(token)
            } else {
                val msg = "未取得 Google Drive 存取權限，請確認已勾選雲端硬碟唯讀權限"
                _accountState.value = _accountState.value.copy(isBusy = false, lastError = msg)
                DriveAuthStartOutcome.Failed(msg)
            }
        } catch (e: Exception) {
            val msg = formatThrowableError(e)
            Log.w(TAG, "handleAuthorizationResult failed: $msg", e)
            _accountState.value = _accountState.value.copy(isBusy = false, lastError = msg)
            DriveAuthStartOutcome.Failed(msg)
        }
    }

    private suspend fun completeAuthorizationWithToken(token: String) {
        updateCachedToken(token)
        val (email, displayName) = fetchUserProfile(token)
        val finalEmail = email ?: _accountState.value.email
        val finalName = displayName ?: _accountState.value.displayName ?: finalEmail ?: "Google 帳號"
        persistAccount(finalEmail, finalName)
        _accountState.value = DriveAccountState(
            isSignedIn = true,
            email = finalEmail,
            displayName = finalName,
            isBusy = false,
            lastError = null
        )
    }

    private fun updateCachedToken(token: String?) {
        cachedAccessToken = token
        tokenExpiresAtMs = if (token.isNullOrBlank()) 0L else (System.currentTimeMillis() + TOKEN_CACHE_TTL_MS)
        onTokenChanged?.invoke(token)
    }

    /**
     * App 啟動時靜默恢復已連結的 Google 帳號 Token（不彈出登入視窗）
     */
    suspend fun restoreSessionSilently() {
        if (!_accountState.value.isSignedIn) return
        val token = getAccessToken(forceRefresh = false)
        if (!token.isNullOrBlank() && _accountState.value.email.isNullOrBlank()) {
            val (email, displayName) = fetchUserProfile(token)
            if (!email.isNullOrBlank() || !displayName.isNullOrBlank()) {
                persistAccount(email ?: _accountState.value.email, displayName ?: _accountState.value.displayName)
                _accountState.value = _accountState.value.copy(
                    email = email ?: _accountState.value.email,
                    displayName = displayName ?: _accountState.value.displayName
                )
            }
        }
    }

    /**
     * 取得有效的 Google Drive Access Token（若已過期或 forceRefresh=true，自動透過 Play Services 靜默續期）
     */
    suspend fun getAccessToken(forceRefresh: Boolean = false): String? {
        if (!_accountState.value.isSignedIn) return null

        val now = System.currentTimeMillis()
        val existing = cachedAccessToken
        if (!forceRefresh && !existing.isNullOrBlank() && now < tokenExpiresAtMs) {
            return existing
        }

        return tokenMutex.withLock {
            val lockedNow = System.currentTimeMillis()
            val lockedToken = cachedAccessToken
            if (!forceRefresh && !lockedToken.isNullOrBlank() && lockedNow < tokenExpiresAtMs) {
                return@withLock lockedToken
            }

            val authClient = Identity.getAuthorizationClient(appContext)
            if (forceRefresh && !lockedToken.isNullOrBlank()) {
                runCatching {
                    val clearReq = ClearTokenRequest.builder().setToken(lockedToken).build()
                    authClient.clearToken(clearReq).awaitTask()
                }.onFailure {
                    Log.w(TAG, "clearToken best-effort failed: ${it.message}")
                }
                updateCachedToken(null)
            }

            try {
                val reqBuilder = AuthorizationRequest.builder()
                    .setRequestedScopes(listOf(Scope(DRIVE_READONLY_SCOPE)))
                val savedEmail = _accountState.value.email
                if (!savedEmail.isNullOrBlank()) {
                    reqBuilder.setAccount(Account(savedEmail, GOOGLE_ACCOUNT_TYPE))
                }
                val result = authClient.authorize(reqBuilder.build()).awaitTask()
                if (!result.hasResolution() && !result.accessToken.isNullOrBlank()) {
                    val fresh = result.accessToken!!
                    updateCachedToken(fresh)
                    if (_accountState.value.lastError != null) {
                        _accountState.value = _accountState.value.copy(lastError = null)
                    }
                    fresh
                } else {
                    updateCachedToken(null)
                    _accountState.value = _accountState.value.copy(
                        lastError = "Google 授權需要重新確認，請至「Google 雲端」分頁重新登入"
                    )
                    null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Silent token refresh failed: ${e.message}")
                if (forceRefresh) {
                    updateCachedToken(null)
                }
                null
            }
        }
    }

    /**
     * 供 OkHttp Interceptor / Authenticator 同步呼叫的 Token 讀取函式
     */
    fun getAccessTokenBlocking(forceRefresh: Boolean = false): String? {
        if (!_accountState.value.isSignedIn) return null
        if (!forceRefresh) {
            val cached = cachedAccessToken
            if (!cached.isNullOrBlank() && System.currentTimeMillis() < tokenExpiresAtMs) {
                return cached
            }
        }
        return runCatching {
            runBlocking(Dispatchers.IO) { getAccessToken(forceRefresh) }
        }.getOrNull()
    }

    /**
     * 登出並清除本機與 Play Services 的授權快取（方便切換其他 Google 帳號）
     */
    suspend fun signOut(activity: Activity? = null) {
        _accountState.value = _accountState.value.copy(isBusy = true, lastError = null)
        val oldToken = cachedAccessToken
        val oldEmail = _accountState.value.email

        tokenMutex.withLock {
            updateCachedToken(null)
            val authClient = if (activity != null) {
                Identity.getAuthorizationClient(activity)
            } else {
                Identity.getAuthorizationClient(appContext)
            }
            if (!oldToken.isNullOrBlank()) {
                runCatching {
                    authClient.clearToken(ClearTokenRequest.builder().setToken(oldToken).build()).awaitTask()
                }
            }
            if (!oldEmail.isNullOrBlank()) {
                runCatching {
                    val revokeReq = RevokeAccessRequest.builder()
                        .setAccount(Account(oldEmail, GOOGLE_ACCOUNT_TYPE))
                        .setScopes(listOf(Scope(DRIVE_READONLY_SCOPE)))
                        .build()
                    authClient.revokeAccess(revokeReq).awaitTask()
                }.onFailure {
                    Log.w(TAG, "revokeAccess best-effort failed: ${it.message}")
                }
            }
        }

        clearPersistedAccount()
        _accountState.value = DriveAccountState(isSignedIn = false)
    }

    private suspend fun fetchUserProfile(accessToken: String): Pair<String?, String?> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("$DRIVE_ABOUT_URL?fields=user(displayName,emailAddress)")
                .addHeader("Authorization", "Bearer $accessToken")
                .get()
                .build()
            profileClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext (null to null)
                val body = resp.body?.string().orEmpty()
                parseDriveAboutUserJson(body)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch Drive user profile: ${e.message}")
            null to null
        }
    }

    fun createAuthInterceptor(): Interceptor = createDriveAuthInterceptor { force ->
        getAccessTokenBlocking(forceRefresh = force)
    }

    fun createTokenAuthenticator(): Authenticator = createDriveTokenAuthenticator { force ->
        getAccessTokenBlocking(forceRefresh = force)
    }

    private fun formatThrowableError(e: Exception): String {
        return if (e is ApiException) {
            formatAuthorizationError(e.statusCode, e.localizedMessage)
        } else {
            "Google 登入失敗：${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    companion object {
        private const val TAG = "GoogleDriveAuth"
        const val DRIVE_READONLY_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
        private const val DRIVE_ABOUT_URL = "https://www.googleapis.com/drive/v3/about"
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"
        private const val PREFS_NAME = "omnistream_gdrive_auth"
        private const val KEY_CONNECTED = "is_connected"
        private const val KEY_EMAIL = "account_email"
        private const val KEY_DISPLAY_NAME = "account_display_name"
        private const val TOKEN_CACHE_TTL_MS = 50L * 60L * 1000L // Google Access Token 60 分鐘過期，50 分鐘即主動續期

        /**
         * 嚴格檢查網址是否為 Google Drive v3 API，避免 Bearer Token 外洩至 YouTube 或其他主機
         */
        fun isGoogleDriveApiUrl(url: HttpUrl): Boolean {
            return url.scheme.equals("https", ignoreCase = true) &&
                url.host.equals("www.googleapis.com", ignoreCase = true) &&
                url.encodedPath.startsWith("/drive/v3/")
        }

        fun isGoogleDriveApiUrl(urlStr: String): Boolean {
            if (!urlStr.startsWith("https://", ignoreCase = true)) return false
            return urlStr.lowercase().startsWith("https://www.googleapis.com/drive/v3/")
        }

        /**
         * 建立僅對 Google Drive v3 API 自動注入 Bearer Token 的 OkHttp Interceptor
         */
        fun createDriveAuthInterceptor(tokenProvider: (forceRefresh: Boolean) -> String?): Interceptor {
            return Interceptor { chain ->
                val original = chain.request()
                if (!isGoogleDriveApiUrl(original.url) || original.header("Authorization") != null) {
                    return@Interceptor chain.proceed(original)
                }
                val token = tokenProvider(false)
                if (token.isNullOrBlank()) {
                    return@Interceptor chain.proceed(original)
                }
                val authed = original.newBuilder()
                    .header("Authorization", "Bearer $token")
                    .build()
                chain.proceed(authed)
            }
        }

        /**
         * 建立專為 Google Drive v3 API HTTP 401 自動換發新 Token 重試一次的 OkHttp Authenticator
         */
        fun createDriveTokenAuthenticator(tokenProvider: (forceRefresh: Boolean) -> String?): Authenticator {
            return Authenticator { _: Route?, response: Response ->
                if (!isGoogleDriveApiUrl(response.request.url)) return@Authenticator null
                if (responseCount(response) >= 2) return@Authenticator null

                val freshToken = tokenProvider(true) ?: return@Authenticator null
                val previousAuth = response.request.header("Authorization")
                val nextAuth = "Bearer $freshToken"
                if (previousAuth == nextAuth && responseCount(response) >= 2) {
                    return@Authenticator null
                }
                response.request.newBuilder()
                    .header("Authorization", nextAuth)
                    .build()
            }
        }

        private fun responseCount(response: Response): Int {
            var count = 1
            var prior = response.priorResponse
            while (prior != null) {
                count++
                prior = prior.priorResponse
            }
            return count
        }

        /**
         * 解析 `drive/v3/about?fields=user(displayName,emailAddress)` JSON
         */
        internal fun parseDriveAboutUserJson(jsonBody: String): Pair<String?, String?> {
            return try {
                val root = JSONObject(jsonBody)
                val user = root.optJSONObject("user") ?: return null to null
                val email = user.optString("emailAddress").trim().takeIf { it.isNotBlank() }
                val displayName = user.optString("displayName").trim().takeIf { it.isNotBlank() }
                email to displayName
            } catch (_: Exception) {
                null to null
            }
        }

        /**
         * 將 Google Play Services ApiException 狀態碼轉為明確繁體中文診斷提示
         */
        internal fun formatAuthorizationError(statusCode: Int, fallbackMessage: String? = null): String {
            return when (statusCode) {
                CommonStatusCodes.DEVELOPER_ERROR ->
                    "Google 授權設定尚未完成（錯誤 10）：請確認 Google Cloud Console 已建立套件 com.overlord.omnistream.v3 與對應 SHA-1 的 Android OAuth 用戶端，並已啟用 Google Drive API"
                CommonStatusCodes.CANCELED, 12501 ->
                    "已取消 Google 帳號登入"
                CommonStatusCodes.NETWORK_ERROR ->
                    "網路連線失敗，請檢查網路狀態後再試"
                CommonStatusCodes.SIGN_IN_REQUIRED ->
                    "需要登入 Google 帳號才能存取雲端硬碟"
                else ->
                    "Google 授權失敗（代碼 $statusCode）${if (!fallbackMessage.isNullOrBlank()) "：$fallbackMessage" else ""}"
            }
        }
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { ex ->
        if (cont.isActive) cont.resumeWithException(ex)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}
