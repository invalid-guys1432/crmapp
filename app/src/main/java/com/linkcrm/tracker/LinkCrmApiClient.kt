package com.linkcrm.tracker

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

@Serializable
data class LoginRequest(
    val workspace: String,
    val email: String,
    val password: String,
    val code: String? = null
)

@Serializable
data class LoginResponse(
    val name: String? = null,
    val role: String? = null
)

@Serializable
data class SessionResponse(
    val id: String,
    @SerialName("workspace_id") val workspaceId: String? = null,
    val name: String? = null,
    val role: String? = null
)

@Serializable
data class ShiftInfo(
    val id: String,
    @SerialName("date_ist") val dateIst: String? = null,
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("ended_at") val endedAt: String? = null
)

@Serializable
data class LastPingInfo(
    val recordedAt: String? = null,
    @SerialName("recorded_at") val recordedAtSnake: String? = null
) {
    val timestamp: String? get() = recordedAt ?: recordedAtSnake
}

@Serializable
data class TrackingMeResponse(
    val shift: ShiftInfo? = null,
    val lastPing: LastPingInfo? = null
)

@Serializable
data class ShiftCoordPayload(
    val lat: Double? = null,
    val lng: Double? = null
)

@Serializable
data class PingPayload(
    val lat: Double,
    val lng: Double,
    val accuracy: Double? = null,
    val speed: Double? = null
)

@Serializable
data class PingResponse(
    val recordedAt: String
)

@Serializable
data class ProblemDetails(
    val title: String? = null,
    val detail: String? = null,
    val status: Int? = null
)

sealed class ApiResult<out T> {
    data class Success<T>(val data: T) : ApiResult<T>()
    data class HttpError(val code: Int, val title: String?, val detail: String? = null) : ApiResult<Nothing>()
    data class NetworkError(val isTimeout: Boolean, val message: String) : ApiResult<Nothing>()
}

/**
 * Shares the CRM session with WebView and imports legacy Keystore-backed sessions once.
 * Native requests use the cookie only for the configured HTTPS origin.
 */
class SecureOriginCookieJar(context: Context) : CookieJar {
    private val webCookies = CookieManager.getInstance()
    private val migration = context.getSharedPreferences("workspace_cookie_migration", Context.MODE_PRIVATE)
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "linkcrm_secure_cookies",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    @Volatile
    private var allowedOrigin: HttpUrl? = null

    @Synchronized
    fun setAllowedOrigin(url: HttpUrl) {
        allowedOrigin = url
        val key = "${url.host}:${url.port}"
        if (migration.getBoolean(key, false)) return
        if (loadForRequest(url).isEmpty()) {
            loadLegacyCookies(url).forEach { webCookies.setCookie(url.toString(), "$it; SameSite=Lax") }
            webCookies.flush()
        }
        migration.edit().putBoolean(key, true).apply()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!matchesOrigin(url)) return
        cookies.filter { it.name == "edgecrm" && it.hostOnly && it.secure }.forEach {
            webCookies.setCookie(url.toString(), "$it; SameSite=Lax")
            webCookies.flush()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!matchesOrigin(url)) return emptyList()
        return webCookies.getCookie(url.toString()).orEmpty().split(';')
            .mapNotNull { Cookie.parse(url, it.trim()) }
            .filter { it.name == "edgecrm" }
    }

    private fun matchesOrigin(url: HttpUrl): Boolean {
        val origin = allowedOrigin ?: return false
        return url.isHttps && url.host == origin.host && url.port == origin.port
    }

    private fun loadLegacyCookies(url: HttpUrl): List<Cookie> {
        val origin = allowedOrigin ?: return emptyList()
        if (!url.isHttps || !url.host.equals(origin.host, ignoreCase = true) || url.port != origin.port) {
            return emptyList()
        }
        val now = System.currentTimeMillis()
        val prefix = "${origin.host}:${origin.port}:"
        val result = mutableListOf<Cookie>()
        val expiredKeys = mutableListOf<String>()

        for ((key, raw) in prefs.all) {
            if (!key.startsWith(prefix) || raw !is String) continue
            val name = key.removePrefix(prefix)
            val parts = raw.split("|")
            if (parts.size < 5) continue
            val value = parts[0]
            val expiresAt = parts[1].toLongOrNull() ?: 0L
            val path = parts[2]
            if (expiresAt <= now) {
                expiredKeys.add(key)
                continue
            }
            val builder = Cookie.Builder()
                .name(name)
                .value(value)
                .expiresAt(expiresAt)
                .hostOnlyDomain(origin.host)
                .path(path)
                .secure()
            if (parts[3].toBoolean()) builder.httpOnly()
            val cookie = builder.build()
            if (cookie.name == "edgecrm" && cookie.matches(url)) {
                result.add(cookie)
            }
        }
        if (expiredKeys.isNotEmpty()) {
            prefs.edit().apply { expiredKeys.forEach { remove(it) } }.apply()
        }
        return result
    }

    @Synchronized
    fun clearAll() {
        val origin = allowedOrigin ?: return
        webCookies.setCookie(origin.toString(), "edgecrm=; Path=/; Max-Age=0; Secure; HttpOnly")
        webCookies.flush()
        prefs.edit().remove("${origin.host}:${origin.port}:edgecrm").apply()
    }

}

class LinkCrmApiClient(context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    val cookieJar = SecureOriginCookieJar(context.applicationContext)

    // Disable automatic cross-origin redirects so the session cookie is never leaked.
    private val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var baseUrl: HttpUrl? = null
    private val pinnedClient = client.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()

    fun configureBaseUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim().trimEnd('/')
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("Enter a valid HTTPS server URL."))
        if (!parsed.isHttps) {
            return Result.failure(IllegalArgumentException("LinkCRM server URL must use HTTPS."))
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            parsed.encodedPath != "/" || parsed.query != null || parsed.fragment != null
        ) {
            return Result.failure(IllegalArgumentException("Enter the HTTPS gateway origin without a path or credentials."))
        }
        cookieJar.setAllowedOrigin(parsed)
        baseUrl = parsed
        return Result.success(parsed.toString().removeSuffix("/"))
    }

    fun sessionCookie(): String? = baseUrl?.let { url ->
        cookieJar.loadForRequest(url).singleOrNull()?.let { "${it.name}=${it.value}" }
    }

    fun clearSessionCookies() {
        cookieJar.clearAll()
    }

    suspend fun login(
        workspace: String,
        email: String,
        password: String,
        mfaCode: String? = null
    ): ApiResult<LoginResponse> {
        val payload = LoginRequest(workspace.trim(), email.trim(), password, mfaCode?.trim()?.ifEmpty { null })
        return postJson("/api/v1/login", json.encodeToString(payload))
    }

    suspend fun getSession(): ApiResult<SessionResponse> = getJson("/api/v1/session")

    suspend fun logout(): ApiResult<Unit> = postEmpty("/api/v1/logout")

    suspend fun getTrackingMe(): ApiResult<TrackingMeResponse> = getJson("/api/v1/tracking/me")

    suspend fun startShift(lat: Double?, lng: Double?): ApiResult<ShiftInfo> {
        val body = if (lat != null && lng != null) {
            json.encodeToString(ShiftCoordPayload(lat, lng))
        } else {
            "{}"
        }
        return postJson("/api/v1/tracking/shift/start", body)
    }

    suspend fun sendPing(
        lat: Double,
        lng: Double,
        accuracy: Double?,
        speed: Double?,
        session: String
    ): ApiResult<PingResponse> {
        val safeAccuracy = accuracy?.takeIf { it.isFinite() && it >= 0.0 }
        val safeSpeed = speed?.takeIf { it.isFinite() && it >= 0.0 }
        val body = json.encodeToString(PingPayload(lat, lng, safeAccuracy, safeSpeed))
        return execute("/api/v1/tracking/ping", "POST", body, session)
    }

    suspend fun endShift(lat: Double?, lng: Double?): ApiResult<ShiftInfo> {
        val body = if (lat != null && lng != null) {
            json.encodeToString(ShiftCoordPayload(lat, lng))
        } else {
            "{}"
        }
        return postJson("/api/v1/tracking/shift/end", body)
    }

    private suspend inline fun <reified T> getJson(path: String): ApiResult<T> =
        execute(path, method = "GET", jsonBody = null)

    private suspend inline fun <reified T> postJson(path: String, jsonBody: String): ApiResult<T> =
        execute(path, method = "POST", jsonBody = jsonBody)

    private suspend fun postEmpty(path: String): ApiResult<Unit> =
        execute(path, method = "POST", jsonBody = "{}")

    private suspend inline fun <reified T> execute(
        path: String,
        method: String,
        jsonBody: String?,
        session: String? = null
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        val origin = baseUrl ?: return@withContext ApiResult.NetworkError(false, "Server URL is not configured.")
        val targetUrl = origin.newBuilder().encodedPath(path).build()

        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .header("Accept", "application/json")

        if (method == "POST") {
            val requestOrigin = targetUrl.newBuilder()
                .username("")
                .password("")
                .encodedPath("/")
                .query(null)
                .fragment(null)
                .build()
                .toString()
                .removeSuffix("/")
            reqBuilder.header("Origin", requestOrigin)
            reqBuilder.post((jsonBody ?: "{}").toRequestBody(jsonMediaType))
        } else {
            reqBuilder.get()
        }

        try {
            val requestClient = if (session == null) client else {
                if (session != sessionCookie()) return@withContext ApiResult.HttpError(409, "Tracking session changed")
                reqBuilder.header("Cookie", session)
                pinnedClient
            }
            requestClient.newCall(reqBuilder.build()).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    if (T::class == Unit::class) {
                        @Suppress("UNCHECKED_CAST")
                        return@withContext ApiResult.Success(Unit as T)
                    }
                    val parsed = json.decodeFromString<T>(rawBody)
                    return@withContext ApiResult.Success(parsed)
                }
                val problem = runCatching { json.decodeFromString<ProblemDetails>(rawBody) }.getOrNull()
                val title = problem?.title ?: "Request failed (${response.code})"
                return@withContext ApiResult.HttpError(response.code, title, problem?.detail)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.NetworkError(isTimeout = true, message = "Request timed out. Checking shift status...")
        } catch (e: IOException) {
            ApiResult.NetworkError(isTimeout = false, message = "Network unavailable.")
        } catch (e: Exception) {
            ApiResult.NetworkError(isTimeout = false, message = "Unexpected response error.")
        }
    }
}
