package com.vectorglow.data.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.vectorglow.BuildConfig
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.ZoneAssignmentWire
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

@Serializable
data class MoodCreateWire(
    val id: String? = null,
    val title: String,
    val transcript: String,
    @SerialName("scene_description") val sceneDescription: String,
    @SerialName("palette_hex") val paletteHex: List<String>,
    val assignments: List<ZoneAssignmentWire>,
)

@Serializable
data class MoodOutWire(
    val id: String,
    val title: String,
    val transcript: String,
    @SerialName("scene_description") val sceneDescription: String,
    @SerialName("palette_hex") val paletteHex: List<String>,
    val assignments: List<ZoneAssignmentWire>,
    @SerialName("embedding_model") val embeddingModel: String = "gemini-embedding-001",
    @SerialName("use_count") val useCount: Int = 1,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("last_used_at") val lastUsedAt: String? = null,
)

@Serializable
data class MoodListWireResponse(
    val items: List<MoodOutWire> = emptyList(),
)

@Serializable
data class SearchRequestWire(
    val transcript: String,
    @SerialName("top_k") val topK: Int = 5,
    val threshold: Float? = null,
)

@Serializable
data class SearchMatchWire(
    val id: String,
    val title: String,
    val transcript: String,
    @SerialName("scene_description") val sceneDescription: String,
    @SerialName("palette_hex") val paletteHex: List<String>,
    val assignments: List<ZoneAssignmentWire>,
    @SerialName("embedding_model") val embeddingModel: String = "gemini-embedding-001",
    @SerialName("use_count") val useCount: Int = 1,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("last_used_at") val lastUsedAt: String? = null,
    val similarity: Float,
    @SerialName("is_strong_match") val isStrongMatch: Boolean,
)

@Serializable
data class SearchWireResponse(
    val query: String,
    val threshold: Float,
    val matches: List<SearchMatchWire> = emptyList(),
)

@Serializable
data class ApiErrorEnvelope(
    val code: String? = null,
    val detail: String? = null,
)

data class MoodSearchMatch(
    val scene: MoodScene,
    val similarity: Float,
    val isStrongMatch: Boolean,
)

data class MoodSearchOutcome(
    val query: String,
    val threshold: Float,
    val matches: List<MoodSearchMatch>,
) {
    val strongMatches: List<MoodSearchMatch>
        get() = matches.filter { it.isStrongMatch }
}

sealed interface LanResult<out T> {
    data class Success<T>(val value: T, val statusCode: Int = 200) : LanResult<T>
    data class HttpFailure(
        val statusCode: Int,
        val code: String? = null,
        val detail: String = "",
    ) : LanResult<Nothing>

    data class Offline(
        val reason: String,
        val isTimeout: Boolean = false,
        val cause: Throwable? = null,
    ) : LanResult<Nothing>
}

data class BatchSyncResult(
    val syncedByClientId: Map<String, MoodScene> = emptyMap(),
    val serverScenesResult: LanResult<List<MoodScene>>,
)

data class WifiNetworkHandle(
    val socketFactory: SocketFactory,
    val dns: Dns,
    val release: () -> Unit,
)

interface WifiNetworkBinder {
    suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle?
    fun releaseAll() {}
}

class DirectWifiNetworkBinder(
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    private val dns: Dns = Dns.SYSTEM,
) : WifiNetworkBinder {
    override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle =
        WifiNetworkHandle(
            socketFactory = socketFactory,
            dns = dns,
            release = {},
        )
}

/**
 * Wear OS 5 Wi-Fi network binder using `ConnectivityManager.requestNetwork(TRANSPORT_WIFI)` so
 * LAN HTTP calls bypass the watch's phone Bluetooth proxy, with strict `unregisterNetworkCallback`
 * cleanup on completion, error, timeout, or coroutine cancellation.
 */
class AndroidWifiNetworkBinder(
    context: Context,
) : WifiNetworkBinder {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val activeCallbacks = ConcurrentHashMap<ConnectivityManager.NetworkCallback, () -> Unit>()

    override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle? {
        val cm = connectivityManager ?: return null
        val boundedTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val acquiredHandle = AtomicReference<WifiNetworkHandle?>(null)
        val result = withTimeoutOrNull(boundedTimeoutMs) {
            suspendCancellableCoroutine<WifiNetworkHandle?> { cont ->
                val released = AtomicBoolean(false)
                val deliveredHandle = AtomicBoolean(false)
                lateinit var callback: ConnectivityManager.NetworkCallback
                val unregister = {
                    if (released.compareAndSet(false, true)) {
                        activeCallbacks.remove(callback)
                        runCatching { cm.unregisterNetworkCallback(callback) }
                    }
                    Unit
                }

                callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (!deliveredHandle.compareAndSet(false, true)) {
                            // Ignore duplicate capability/re-association onAvailable notifications
                            // while an already-delivered WifiNetworkHandle is actively in use.
                            return
                        }
                        val handle = WifiNetworkHandle(
                            socketFactory = network.socketFactory,
                            dns = object : Dns {
                                override fun lookup(hostname: String): List<InetAddress> {
                                    return try {
                                        network.getAllByName(hostname).toList()
                                    } catch (e: UnknownHostException) {
                                        throw e
                                    } catch (t: Throwable) {
                                        throw UnknownHostException("DNS lookup failed for $hostname").apply {
                                            initCause(t)
                                        }
                                    }
                                }
                            },
                            release = unregister,
                        )
                        if (cont.isActive) {
                            acquiredHandle.set(handle)
                            cont.resume(handle)
                        } else {
                            unregister()
                        }
                    }

                    override fun onUnavailable() {
                        unregister()
                        if (cont.isActive) {
                            cont.resume(null)
                        }
                    }
                }

                activeCallbacks[callback] = unregister
                cont.invokeOnCancellation { unregister() }

                try {
                    cm.requestNetwork(request, callback, boundedTimeoutMs.toInt())
                } catch (_: Throwable) {
                    unregister()
                    if (cont.isActive) {
                        cont.resume(null)
                    }
                }
            }
        }

        if (result == null) {
            acquiredHandle.get()?.release?.invoke()
        }
        return result
    }

    override fun releaseAll() {
        val snapshot = activeCallbacks.values.toList()
        for (unregister in snapshot) {
            unregister()
        }
    }
}

object MoodWireMapper {
    private val DEFAULT_FALLBACK_PALETTE = listOf("#FF8C42", "#FFB563", "#3D2B56")

    fun toCreatePayload(scene: MoodScene): MoodCreateWire {
        val cleanId = runCatching { UUID.fromString(scene.id).toString() }
            .getOrElse { UUID.randomUUID().toString() }
        val cleanTitle = scene.title.trim().take(120).trimEnd().ifBlank { "Custom Mood" }
        val cleanTranscript = scene.transcript?.trim()?.take(1000)?.trimEnd()?.takeIf { it.isNotEmpty() }
            ?: cleanTitle
        val cleanDescription = scene.sceneDescription?.trim()?.take(1000)?.trimEnd()?.takeIf { it.isNotEmpty() }
            ?: cleanTranscript

        val normalizedHexes = scene.effectiveWirePaletteHex()
            .mapNotNull { MoodGenerationValidator.normalizeHexOrNull(it) }
            .take(6)
            .toMutableList()
        if (normalizedHexes.isEmpty()) {
            normalizedHexes.addAll(DEFAULT_FALLBACK_PALETTE)
        }
        while (normalizedHexes.size < 3) {
            normalizedHexes.add(normalizedHexes.last())
        }

        val wireAssignments = if (scene.zoneAssignments.isNotEmpty()) {
            scene.zoneAssignments.take(3).map { z ->
                val hex = MoodGenerationValidator.normalizeHexOrNull(z.hex)
                    ?: normalizedHexes[z.paletteIndex.coerceIn(0, normalizedHexes.lastIndex)]
                val resolvedIdx = if (z.paletteIndex in normalizedHexes.indices &&
                    normalizedHexes[z.paletteIndex] == hex
                ) {
                    z.paletteIndex
                } else {
                    normalizedHexes.indexOf(hex).takeIf { it >= 0 } ?: 0
                }
                ZoneAssignmentWire(
                    area = MoodSpatialMapper.normalizeAreaTitleCase(z.area),
                    hex = hex,
                    paletteIndex = resolvedIdx,
                    brightness = z.brightness.coerceIn(1, 100),
                )
            }
        } else if (scene.assignments.isNotEmpty()) {
            scene.assignments.take(3).mapIndexed { idx, a ->
                val area = MoodSpatialMapper.normalizeAreaTitleCase(
                    a.areaTag ?: when (idx % 3) {
                        0 -> "Left"
                        1 -> "Center"
                        else -> "Right"
                    },
                )
                val hex = MoodGenerationValidator.normalizeHexOrNull(a.hex)
                    ?: normalizedHexes[idx % normalizedHexes.size]
                val pIdx = normalizedHexes.indexOf(hex).takeIf { it >= 0 }
                    ?: (idx % normalizedHexes.size)
                ZoneAssignmentWire(
                    area = area,
                    hex = hex,
                    paletteIndex = pIdx,
                    brightness = (a.brightness * 100f).toInt().coerceIn(1, 100),
                )
            }
        } else {
            listOf("Left", "Center", "Right").mapIndexed { idx, area ->
                ZoneAssignmentWire(
                    area = area,
                    hex = normalizedHexes[idx % normalizedHexes.size],
                    paletteIndex = idx % normalizedHexes.size,
                    brightness = 75,
                )
            }
        }

        return MoodCreateWire(
            id = cleanId,
            title = cleanTitle,
            transcript = cleanTranscript,
            sceneDescription = cleanDescription,
            paletteHex = normalizedHexes,
            assignments = wireAssignments,
        )
    }

    fun toMoodScene(dto: MoodOutWire, profile: AnchorProfile): MoodScene {
        val wirePalette = dto.paletteHex
            .mapNotNull { MoodGenerationValidator.normalizeHexOrNull(it) }
            .ifEmpty { DEFAULT_FALLBACK_PALETTE }
        val wireAssignments = dto.assignments.map { z ->
            val hex = MoodGenerationValidator.normalizeHexOrNull(z.hex)
                ?: wirePalette[z.paletteIndex.coerceIn(0, wirePalette.lastIndex)]
            val idx = z.paletteIndex.coerceIn(0, wirePalette.lastIndex)
            ZoneAssignmentWire(
                area = MoodSpatialMapper.normalizeAreaTitleCase(z.area),
                hex = hex,
                paletteIndex = idx,
                brightness = z.brightness.coerceIn(1, 100),
            )
        }
        val generated = GeneratedMood(
            title = dto.title,
            sceneDescription = dto.sceneDescription,
            paletteHex = wirePalette,
            assignments = wireAssignments.map { z ->
                GeneratedAreaAssignment(
                    area = z.area,
                    paletteIndex = z.paletteIndex,
                    hex = z.hex,
                    brightness = z.brightness,
                )
            },
        )
        val mapped = MoodSpatialMapper.mapToRoom(
            generated = generated,
            activeProfile = profile,
            transcript = dto.transcript,
        )
        return mapped.scene.copy(
            id = dto.id,
            sceneDescription = dto.sceneDescription,
            wirePaletteHex = wirePalette,
            zoneAssignments = wireAssignments,
            pendingSync = false,
            useCount = dto.useCount,
            createdAt = dto.createdAt,
            createdAtMs = MoodScene.parseIsoTimestampMs(dto.createdAt),
            lastUsedAt = dto.lastUsedAt,
        )
    }

    fun toSearchMatch(dto: SearchMatchWire, profile: AnchorProfile): MoodSearchMatch {
        val asOut = MoodOutWire(
            id = dto.id,
            title = dto.title,
            transcript = dto.transcript,
            sceneDescription = dto.sceneDescription,
            paletteHex = dto.paletteHex,
            assignments = dto.assignments,
            embeddingModel = dto.embeddingModel,
            useCount = dto.useCount,
            createdAt = dto.createdAt,
            lastUsedAt = dto.lastUsedAt,
        )
        return MoodSearchMatch(
            scene = toMoodScene(asOut, profile),
            similarity = dto.similarity,
            isStrongMatch = dto.isStrongMatch,
        )
    }
}

interface MoodBackendClient {
    suspend fun listMoods(profile: AnchorProfile, limit: Int = 100): LanResult<List<MoodScene>>
    suspend fun createMood(scene: MoodScene, profile: AnchorProfile): LanResult<MoodScene>
    suspend fun searchMoods(
        transcript: String,
        profile: AnchorProfile,
        topK: Int = 5,
        threshold: Float? = null,
    ): LanResult<MoodSearchOutcome>

    suspend fun markMoodUsed(moodId: String, profile: AnchorProfile): LanResult<MoodScene>
    suspend fun syncPendingAndFetch(
        pendingScenes: List<MoodScene>,
        profile: AnchorProfile,
        limit: Int = 100,
    ): BatchSyncResult

    fun releaseNetworkResources() {}
}

class LanMoodClient(
    private val networkBinder: WifiNetworkBinder,
    private val baseUrlProvider: () -> String = { BuildConfig.BACKEND_BASE_URL },
    private val apiKeyProvider: () -> String = { BuildConfig.BACKEND_API_KEY },
    private val baseClient: OkHttpClient = OkHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val wifiAcquireTimeoutMs: Long = WIFI_ACQUIRE_TIMEOUT_MS,
    private val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val voiceSearchCeilingMs: Long = VOICE_SEARCH_CEILING_MS,
) : MoodBackendClient {

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    override suspend fun listMoods(
        profile: AnchorProfile,
        limit: Int,
    ): LanResult<List<MoodScene>> = withBoundClient { client, baseUrl ->
        executeGetList(client, baseUrl, profile, limit)
    }

    override suspend fun createMood(
        scene: MoodScene,
        profile: AnchorProfile,
    ): LanResult<MoodScene> = withBoundClient { client, baseUrl ->
        executeCreateMood(client, baseUrl, scene, profile)
    }

    override suspend fun searchMoods(
        transcript: String,
        profile: AnchorProfile,
        topK: Int,
        threshold: Float?,
    ): LanResult<MoodSearchOutcome> {
        val clean = transcript.trim()
        if (clean.isEmpty()) {
            return LanResult.HttpFailure(statusCode = 422, detail = "Empty transcript")
        }
        val boundedResult = withTimeoutOrNull(voiceSearchCeilingMs) {
            withBoundClient { client, baseUrl ->
                val url = "$baseUrl/api/v1/moods/search"
                val bodyJson = json.encodeToString(
                    SearchRequestWire(
                        transcript = clean,
                        topK = topK.coerceIn(1, 20),
                        threshold = threshold,
                    ),
                )
                executeJsonRequest(client, buildRequest(url, "POST", bodyJson)) { _, rawBody ->
                    val parsed = json.decodeFromString<SearchWireResponse>(rawBody)
                    MoodSearchOutcome(
                        query = parsed.query,
                        threshold = parsed.threshold,
                        matches = parsed.matches.map { MoodWireMapper.toSearchMatch(it, profile) },
                    )
                }
            }
        }
        return boundedResult ?: LanResult.Offline(
            reason = "Voice search exceeded ${voiceSearchCeilingMs}ms ceiling",
            isTimeout = true,
        )
    }

    override suspend fun markMoodUsed(
        moodId: String,
        profile: AnchorProfile,
    ): LanResult<MoodScene> {
        val cleanId = runCatching { UUID.fromString(moodId.trim()).toString() }.getOrNull()
            ?: return LanResult.HttpFailure(statusCode = 422, detail = "Invalid mood UUID")
        return withBoundClient { client, baseUrl ->
            val url = "$baseUrl/api/v1/moods/$cleanId/use"
            executeJsonRequest(client, buildRequest(url, "POST", "")) { _, rawBody ->
                MoodWireMapper.toMoodScene(json.decodeFromString<MoodOutWire>(rawBody), profile)
            }
        }
    }

    override suspend fun syncPendingAndFetch(
        pendingScenes: List<MoodScene>,
        profile: AnchorProfile,
        limit: Int,
    ): BatchSyncResult = withContext(ioDispatcher) {
        val baseUrl = resolveBaseUrl()
            ?: return@withContext BatchSyncResult(
                serverScenesResult = LanResult.Offline("Invalid backend URL"),
            )
        val handle = networkBinder.acquireWifiNetwork(wifiAcquireTimeoutMs)
            ?: return@withContext BatchSyncResult(
                serverScenesResult = LanResult.Offline("Wi-Fi unavailable", isTimeout = true),
            )
        val boundClient = createBoundClient(handle)
        try {
            val syncedMap = linkedMapOf<String, MoodScene>()
            for (pending in pendingScenes) {
                when (val res = executeCreateMood(boundClient, baseUrl, pending, profile)) {
                    is LanResult.Success -> syncedMap[pending.id] = res.value
                    is LanResult.HttpFailure -> {
                        if (res.statusCode == 401 || res.statusCode == 403) {
                            return@withContext BatchSyncResult(
                                syncedByClientId = syncedMap,
                                serverScenesResult = res,
                            )
                        }
                        if (res.statusCode >= 500) {
                            break
                        }
                    }
                    is LanResult.Offline -> {
                        return@withContext BatchSyncResult(
                            syncedByClientId = syncedMap,
                            serverScenesResult = res,
                        )
                    }
                }
            }
            val listRes = executeGetList(boundClient, baseUrl, profile, limit)
            BatchSyncResult(
                syncedByClientId = syncedMap,
                serverScenesResult = listRes,
            )
        } finally {
            boundClient.connectionPool.evictAll()
            handle.release()
        }
    }

    override fun releaseNetworkResources() {
        networkBinder.releaseAll()
    }

    private suspend fun executeGetList(
        client: OkHttpClient,
        baseUrl: String,
        profile: AnchorProfile,
        limit: Int,
    ): LanResult<List<MoodScene>> {
        val url = "$baseUrl/api/v1/moods?limit=${limit.coerceIn(1, 200)}"
        return executeJsonRequest(client, buildRequest(url, "GET", null)) { _, rawBody ->
            val parsed = json.decodeFromString<MoodListWireResponse>(rawBody)
            parsed.items.map { MoodWireMapper.toMoodScene(it, profile) }
        }
    }

    private suspend fun executeCreateMood(
        client: OkHttpClient,
        baseUrl: String,
        scene: MoodScene,
        profile: AnchorProfile,
    ): LanResult<MoodScene> {
        val url = "$baseUrl/api/v1/moods"
        val payload = MoodWireMapper.toCreatePayload(scene)
        val bodyJson = json.encodeToString(payload)
        return executeJsonRequest(client, buildRequest(url, "POST", bodyJson)) { _, rawBody ->
            MoodWireMapper.toMoodScene(json.decodeFromString<MoodOutWire>(rawBody), profile)
        }
    }

    private suspend fun <T> withBoundClient(
        block: suspend (client: OkHttpClient, baseUrl: String) -> LanResult<T>,
    ): LanResult<T> = withContext(ioDispatcher) {
        val baseUrl = resolveBaseUrl()
            ?: return@withContext LanResult.Offline("Invalid backend URL")
        val handle = networkBinder.acquireWifiNetwork(wifiAcquireTimeoutMs)
            ?: return@withContext LanResult.Offline("Wi-Fi unavailable", isTimeout = true)
        val boundClient = createBoundClient(handle)
        try {
            block(boundClient, baseUrl)
        } finally {
            boundClient.connectionPool.evictAll()
            handle.release()
        }
    }

    private fun resolveBaseUrl(): String? {
        val raw = baseUrlProvider().trim().trimEnd('/')
        if (raw.isEmpty()) return null
        val parsed = raw.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        return raw
    }

    private fun createBoundClient(handle: WifiNetworkHandle): OkHttpClient =
        baseClient.newBuilder()
            .socketFactory(handle.socketFactory)
            .dns(handle.dns)
            .connectionPool(ConnectionPool(2, 10, TimeUnit.SECONDS))
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    private fun buildRequest(url: String, method: String, jsonBody: String?): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isNotEmpty()) {
            builder.header("X-API-Key", apiKey)
        }
        when (method) {
            "GET" -> builder.get()
            "POST" -> {
                val body = (jsonBody ?: "").toRequestBody(JSON_MEDIA_TYPE)
                builder.post(body)
            }
        }
        return builder.build()
    }

    private suspend fun <T> executeJsonRequest(
        client: OkHttpClient,
        request: Request,
        decode: (statusCode: Int, body: String) -> T,
    ): LanResult<T> {
        return try {
            val (code, rawBody) = client.newCall(request).awaitResponse()
            if (code in 200..299) {
                LanResult.Success(decode(code, rawBody), statusCode = code)
            } else {
                val err = runCatching { json.decodeFromString<ApiErrorEnvelope>(rawBody) }.getOrNull()
                LanResult.HttpFailure(
                    statusCode = code,
                    code = err?.code,
                    detail = err?.detail ?: rawBody.take(200),
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (timeout: SocketTimeoutException) {
            LanResult.Offline(
                reason = timeout.message ?: "Socket timed out",
                isTimeout = true,
                cause = timeout,
            )
        } catch (io: IOException) {
            LanResult.Offline(
                reason = io.message ?: "Network unreachable",
                isTimeout = false,
                cause = io,
            )
        } catch (t: Throwable) {
            LanResult.Offline(
                reason = t.message ?: "Unexpected decode/network error",
                isTimeout = false,
                cause = t,
            )
        }
    }

    private suspend fun Call.awaitResponse(): Pair<Int, String> =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { res ->
                                val body = res.body?.string().orEmpty()
                                if (cont.isActive) {
                                    cont.resume(res.code to body)
                                }
                            }
                        } catch (t: Throwable) {
                            if (cont.isActive) {
                                cont.resumeWithException(t)
                            }
                        }
                    }
                },
            )
        }

    companion object {
        const val WIFI_ACQUIRE_TIMEOUT_MS = 4_000L
        const val CONNECT_TIMEOUT_MS = 3_000L
        const val READ_TIMEOUT_MS = 5_000L
        const val VOICE_SEARCH_CEILING_MS = 8_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
