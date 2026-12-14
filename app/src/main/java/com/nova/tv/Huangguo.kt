package com.nova.tv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

internal const val HUANGGUO_SOURCE_ID = "huangguo"
internal const val HUANGGUO_NAME = "红果短剧"
private const val HUANGGUO_SCHEME = "huangguo"

internal data class HuangguoConfig(val baseUrl: String, val apiKey: String) {
    override fun toString() = "HuangguoConfig($baseUrl)"
}

/** What a Hub settings response asks this device to do with its cloud configuration. */
internal sealed class HuangguoCloudUpdate {
    object Keep : HuangguoCloudUpdate()
    object Remove : HuangguoCloudUpdate()
    data class Replace(val config: HuangguoConfig) : HuangguoCloudUpdate()
}

/** A missing field is an older Hub; null means not configured; anything malformed throws. */
internal fun huangguoCloudUpdate(settings: JSONObject): HuangguoCloudUpdate {
    if (!settings.has("huangguo")) return HuangguoCloudUpdate.Keep
    if (settings.isNull("huangguo")) return HuangguoCloudUpdate.Remove
    val value = settings.optJSONObject("huangguo")
    val baseUrl = (value?.opt("base_url") as? String)?.let(::normalizeHuangguoBaseUrl)
    val apiKey = (value?.opt("api_key") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    // The message must never echo the received values.
    require(baseUrl != null && apiKey != null) { "Hub 下发的红果短剧配置无效" }
    return HuangguoCloudUpdate.Replace(HuangguoConfig(baseUrl, apiKey))
}

private const val HUANGGUO_PREFERENCES = "cineo_huangguo"
private const val CLOUD_BASE_URL = "cloud_base_url"
private const val CLOUD_IV = "cloud_key_iv"
private const val CLOUD_CIPHERTEXT = "cloud_key_ciphertext"
private const val CLOUD_BINDING = "cloud_binding_instance"

/** Lets screens reload when the Hub-delivered configuration changes, and drops it with the binding. */
internal object HuangguoCloud {
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes
    fun notifyChanged() { changes.update { it + 1 } }
    /** Decrypted keys, kept in memory only and dropped when a configuration is cleared. */
    val keyCache = ConcurrentHashMap<String, String>()

    fun clear(context: Context) {
        val preferences = context.applicationContext.getSharedPreferences(HUANGGUO_PREFERENCES, Context.MODE_PRIVATE)
        if (!preferences.contains(CLOUD_BASE_URL)) return
        preferences.edit().remove(CLOUD_BASE_URL).remove(CLOUD_IV).remove(CLOUD_CIPHERTEXT).remove(CLOUD_BINDING).commit()
        keyCache.clear()
        notifyChanged()
    }
}

/** Maps a ranking group name to its tab label, or null when the product does not show it. */
internal fun rankTabLabel(groupName: String): String? = when {
    groupName.contains("漫") -> "排行榜·漫剧"
    groupName.contains("真人") -> "排行榜·真人剧"
    groupName.contains("AI", ignoreCase = true) -> "排行榜·AI剧"
    else -> null
}

/** Builds the tabs from the panel response; each tab opens the group's first board without a third-level panel. */
internal fun rankBoardsFrom(groups: JSONArray): List<VideoCategory> {
    val tabs = mutableListOf<VideoCategory>()
    val seen = mutableSetOf<String>()
    for (index in 0 until groups.length()) {
        val group = groups.optJSONObject(index) ?: continue
        val label = rankTabLabel(group.optString("name")) ?: continue
        if (!seen.add(label)) continue
        val subs = group.optJSONArray("subs") ?: continue
        val board = (0 until subs.length()).mapNotNull { subs.optJSONObject(it) }.firstOrNull { sub ->
            sub.optString("id").isNotBlank() && (sub.optJSONArray("panel")?.length() ?: 0) == 0
        } ?: continue
        tabs += VideoCategory(rankCategoryId(group.optString("id"), board.optString("id")), label)
    }
    return tabs.filter { parseRankCategoryId(it.id) != null }
}

/** Ranking tabs share the genre list, so their ids carry the group and sub-board. */
internal fun rankCategoryId(groupId: String, subId: String) = "rank:$groupId:$subId"

internal fun parseRankCategoryId(id: String): Pair<String, String>? {
    if (!id.startsWith("rank:")) return null
    val parts = id.removePrefix("rank:").split(':', limit = 2)
    if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
    return parts[0] to parts[1]
}

internal data class HuangguoPage(val videos: List<RemoteVideo>, val cursor: String?)

/** Accepts the address with or without a trailing slash or `/api/v1`. */
internal fun normalizeHuangguoBaseUrl(raw: String): String? {
    val value = raw.trim().trimEnd('/').removeSuffix("/api/v1")
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
    if (uri.query != null || uri.fragment != null || uri.userInfo != null) return null
    return value
}

/**
 * The video identity a 红果 season is recorded under: each season has its own seriesId,
 * so its history and progress must not share the series card's id.
 */
internal fun huangguoSeasonVideo(video: RemoteVideo, line: PlaybackLine): RemoteVideo {
    val seriesId = line.seriesId?.takeIf { it.isNotBlank() } ?: return video
    if (video.sourceId != HUANGGUO_SOURCE_ID || video.remoteId == seriesId && video.id == "$HUANGGUO_SOURCE_ID:$seriesId") return video
    return video.copy(id = "$HUANGGUO_SOURCE_ID:$seriesId", remoteId = seriesId)
}

/**
 * A 红果 season record keeps its season id as remoteId. Loading that season directly finds its
 * full episode list; asking the series detail for the line name does not (names differ).
 */
internal fun savedSeasonLine(video: RemoteVideo, lineName: String): PlaybackLine? {
    if (video.sourceId != HUANGGUO_SOURCE_ID || video.remoteId.isBlank()) return null
    return PlaybackLine(lineName, emptyList(), video.remoteId)
}

/** Play addresses expire, so history and the player keep this stable reference instead. */
internal fun huangguoEpisodeUrl(seriesId: String, videoId: String) = "$HUANGGUO_SCHEME://$seriesId/$videoId"

internal fun huangguoEpisodeIds(url: String): Pair<String, String>? {
    if (!url.startsWith("$HUANGGUO_SCHEME://")) return null
    val parts = url.removePrefix("$HUANGGUO_SCHEME://").split('/')
    return if (parts.size == 2 && parts.none { it.isBlank() }) parts[0] to parts[1] else null
}

internal fun huangguoVideo(item: JSONObject): RemoteVideo? {
    // IDs exceed double precision: always read them as strings.
    val id = item.optString("id").trim()
    val title = item.optString("title").trim()
    if (id.isEmpty() || title.isEmpty()) return null
    val tags = item.optJSONArray("tags")
    val count = item.optInt("episodeCount")
    return RemoteVideo(
        id = "$HUANGGUO_SOURCE_ID:$id", sourceId = HUANGGUO_SOURCE_ID, sourceName = HUANGGUO_NAME,
        remoteId = id, title = title,
        category = tags?.let { list -> (0 until list.length()).joinToString(" / ") { list.optString(it) } }.orEmpty()
            .ifBlank { "短剧" },
        year = "", description = item.optString("intro"), posterUrl = item.optString("cover"),
        rating = "", episodeBadge = if (count > 0) "全${count}集" else ""
    )
}

internal fun huangguoPage(payload: JSONObject): HuangguoPage {
    val items = payload.optJSONArray("items") ?: throw IllegalStateException("红果短剧返回的数据格式不正确")
    val cursor = if (payload.optBoolean("hasMore")) payload.optString("cursor").takeIf(String::isNotBlank) else null
    return HuangguoPage((0 until items.length()).mapNotNull { items.optJSONObject(it)?.let(::huangguoVideo) }, cursor)
}

internal fun huangguoEpisodes(seriesId: String, items: JSONArray): List<PlaybackEpisode> =
    (0 until items.length()).mapNotNull { items.optJSONObject(it) }.mapNotNull { item ->
        val videoId = item.optString("videoId").trim()
        val number = item.optInt("index")
        if (videoId.isEmpty() || number <= 0 || item.optBoolean("locked")) return@mapNotNull null
        PlaybackEpisode(
            item.optString("title").ifBlank { "第 $number 集" },
            huangguoEpisodeUrl(seriesId, videoId), number - 1
        )
    }.sortedBy { it.lineEpisodeIndex }

/** One season of a series. Its episodes are addressed by its own [seriesId]. */
internal data class HuangguoSeason(val seriesId: String, val label: String, val title: String, val upcoming: Boolean) {
    val displayName: String get() = label.ifBlank { title }.ifBlank { seriesId }
}

/** Null, non-list or empty payloads give no seasons, which means no season switch. */
internal fun huangguoSeasons(payload: String): List<HuangguoSeason> {
    val items = runCatching { JSONArray(payload) }.getOrNull() ?: return emptyList()
    return (0 until items.length()).mapNotNull { items.optJSONObject(it) }.mapNotNull { item ->
        val seriesId = item.optString("seriesId").trim()
        if (seriesId.isEmpty()) return@mapNotNull null
        HuangguoSeason(seriesId, item.optString("label").trim(), item.optString("title").trim(), item.optBoolean("upcoming"))
    }
}

internal fun retryOnBadGateway(request: () -> Pair<Int, String>): Pair<Int, String> =
    request().let { if (it.first == 502) request() else it }

/** Media addresses expire (404/410) and the first media request can answer 502. */
internal fun isStaleMediaStatus(status: Int) = status == 404 || status == 410 || status == 502

/** Opens once more with a freshly resolved address. The caller's position is unchanged. */
internal fun <T> openWithFreshAddress(
    resolve: () -> T, open: (T) -> Long, isStale: (Exception) -> Boolean, discard: () -> Unit
): Long = try {
    open(resolve())
} catch (error: Exception) {
    if (!isStale(error)) throw error
    discard()
    open(resolve())
}

/** Cursors belong to one server address and are dropped when it changes. */
internal class HuangguoCursors {
    private var base: String? = null
    private val cursors = HashMap<String, String>()

    @Synchronized fun get(baseUrl: String, genre: String?, page: Int): String? {
        reset(baseUrl)
        return cursors["$genre|$page"]
    }

    @Synchronized fun put(baseUrl: String, genre: String?, page: Int, cursor: String) {
        reset(baseUrl)
        cursors["$genre|$page"] = cursor
    }

    private fun reset(baseUrl: String) {
        if (base != baseUrl) cursors.clear()
        base = baseUrl
    }
}

/** One playable resolution of an episode, as the service names it. */
internal data class HuangguoQuality(val name: String, val url: String, val codec: String = "")

/**
 * Playable resolutions from a play response, in display order. An entry without a usable name or address is
 * skipped instead of failing the whole episode. A response with no usable entry is an error: nothing is invented.
 */
internal fun parseHuangguoQualities(info: JSONObject, baseUrl: String): List<HuangguoQuality> {
    val array = info.optJSONArray("qualities") ?: throw IOException("播放信息缺少清晰度列表")
    val parsed = (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        val name = item.optString("name").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val path = item.optString("url").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val absolute = runCatching { URL(URL("$baseUrl/"), path).toString() }.getOrNull() ?: return@mapNotNull null
        HuangguoQuality(name, absolute, item.optString("codec").trim())
    }
    if (parsed.isEmpty()) throw IOException("没有可用的清晰度")
    return orderHuangguoQualities(onePerName(parsed), info.optString("default"))
}

/**
 * One entry per resolution name. The service can list the same name more than once (for example the same height in
 * two codecs); the name is what the panel and the viewer's pick identify by, so duplicates would look like several
 * identical buttons. The H.264 entry is kept when there is one, else the first. Order follows the first occurrence.
 */
internal fun onePerName(qualities: List<HuangguoQuality>): List<HuangguoQuality> =
    qualities.groupBy { it.name }.values.map { same -> same.firstOrNull { it.codec.contains("264") } ?: same.first() }

/** What the player panel shows for one episode's resolutions. */
internal sealed interface HuangguoQualityStatus {
    object Loading : HuangguoQualityStatus
    data class Ready(val qualities: List<HuangguoQuality>) : HuangguoQualityStatus
    data class Failed(val message: String) : HuangguoQualityStatus
}

/** Runs [load] and reports its outcome. A failure keeps its reason; no rendition is made up. */
internal fun loadHuangguoQualityStatus(load: () -> List<HuangguoQuality>): HuangguoQualityStatus =
    try {
        HuangguoQualityStatus.Ready(load())
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        HuangguoQualityStatus.Failed(error.message?.takeIf { it.isNotBlank() } ?: "无法获取清晰度")
    }

/**
 * The status a retry shows at once, or null when no retry should start: only a failed load can be retried,
 * so a second tap while the load is running does not start another request.
 */
internal fun retryHuangguoQualityStatus(current: HuangguoQualityStatus): HuangguoQualityStatus? =
    if (current is HuangguoQualityStatus.Failed) HuangguoQualityStatus.Loading else null

/**
 * The label of the one quality control that stays on screen while the status is Loading or Failed. Null when the
 * panel shows no such control (Ready), so nothing is focusable that has nothing to do.
 */
internal fun qualityActionLabel(status: HuangguoQualityStatus): String? = when (status) {
    HuangguoQualityStatus.Loading -> "正在加载清晰度…"
    is HuangguoQualityStatus.Failed -> "重试清晰度"
    is HuangguoQualityStatus.Ready -> null
}

/**
 * Whether the viewer has moved focus off the quality control during its own retry's load. Only a real focus change
 * counts, and only while that load is running: a control leaving the tree when the result arrives is not a move.
 */
internal fun viewerMovedQualityFocus(
    mounted: Boolean,
    moved: Boolean,
    pendingAttempt: Int,
    currentAttempt: Int,
    status: HuangguoQualityStatus,
    controlFocused: Boolean
): Boolean =
    // A callback from a control that has already left the composition is the system removing it, not the viewer.
    if (!mounted) {
        moved
    } else if (pendingAttempt >= 0 && pendingAttempt == currentAttempt && status is HuangguoQualityStatus.Loading) {
        !controlFocused
    } else {
        moved
    }

/**
 * Whether a finished load should take the focus. Only the retry that set [pendingAttempt] may, and only for its own
 * result (a later request never inherits the mark), and not once the viewer has moved focus with the remote.
 */
internal fun shouldHandOffQualityFocus(
    pendingAttempt: Int,
    currentAttempt: Int,
    status: HuangguoQualityStatus,
    viewerMovedFocus: Boolean
): Boolean =
    pendingAttempt >= 0 && pendingAttempt == currentAttempt && status !is HuangguoQualityStatus.Loading && !viewerMovedFocus

/** Height in pixels of a name such as "720p". Anything else is unknown: its meaning is never guessed. */
internal fun huangguoHeight(name: String): Int? =
    Regex("""(\d{3,4})[pP]""").matchEntire(name.trim())?.groupValues?.get(1)?.toIntOrNull()

/**
 * Recognised resolutions, highest first. Unknown names follow; if nothing is recognised,
 * the service's default comes first and the rest keep the service's order.
 */
internal fun orderHuangguoQualities(qualities: List<HuangguoQuality>, defaultName: String): List<HuangguoQuality> {
    val (known, unknown) = qualities.partition { huangguoHeight(it.name) != null }
    if (known.isEmpty()) return qualities.sortedByDescending { it.name == defaultName }
    return known.sortedByDescending { huangguoHeight(it.name) } + unknown
}

/**
 * The rendition to play for one episode. [choice] is the viewer's pick for the series, or null.
 * 1. An exact name match wins.
 * 2. A recognised pick that this episode lacks falls back to the closest lower resolution, else the closest higher one.
 * 3. No usable pick: the highest recognised resolution, or the first (service default) when none is recognised.
 */
internal fun chooseHuangguoQuality(options: List<HuangguoQuality>, choice: String?): HuangguoQuality {
    options.firstOrNull { it.name == choice }?.let { return it }
    val wanted = choice?.let(::huangguoHeight)
    val known = options.mapNotNull { option -> huangguoHeight(option.name)?.let { option to it } }
    if (wanted != null && known.isNotEmpty()) {
        known.filter { it.second <= wanted }.maxByOrNull { it.second }?.let { return it.first }
        return known.minBy { it.second }.first
    }
    return known.maxByOrNull { it.second }?.first ?: options.first()
}

/**
 * Keys are encrypted with an Android Keystore key. A manually entered key never leaves this device.
 * The Hub-delivered configuration has its own slot and wins while its binding is active.
 */
internal class HuangguoClient(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(HUANGGUO_PREFERENCES, Context.MODE_PRIVATE)
    private val credentials = DeviceCredentialStore(appContext)
    // Every resolution of an episode, the service's default first, so the player can switch.
    private val playCache = ConcurrentHashMap<String, Triple<Long, HuangguoConfig, List<HuangguoQuality>>>()

    fun config(): HuangguoConfig? = cloudConfig() ?: manualConfig()

    fun cloudConfig(): HuangguoConfig? {
        if (!preferences.contains(CLOUD_BASE_URL)) return null
        if (!credentials.isBound || credentials.revoked ||
            preferences.getString(CLOUD_BINDING, null) != credentials.bindingInstance) return null
        return read(CLOUD_BASE_URL, CLOUD_IV, CLOUD_CIPHERTEXT)
    }

    fun manualConfig(): HuangguoConfig? = read("base_url", "key_iv", "key_ciphertext")

    private fun read(urlName: String, ivName: String, cipherName: String): HuangguoConfig? = runCatching {
        val baseUrl = preferences.getString(urlName, null) ?: return null
        val ciphertext = preferences.getString(cipherName, null) ?: return null
        val apiKey = HuangguoCloud.keyCache[ciphertext] ?: Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, decode(ivName)))
            doFinal(decode(cipherName)).toString(Charsets.UTF_8)
        }.also { HuangguoCloud.keyCache[ciphertext] = it }
        HuangguoConfig(baseUrl, apiKey)
    }.getOrNull()

    /** Verifies the address and key with a real request before replacing the manual configuration. */
    fun verifyAndSave(baseUrl: String, apiKey: String) {
        val config = HuangguoConfig(
            normalizeHuangguoBaseUrl(baseUrl) ?: throw IllegalArgumentException("接口地址无效，请填写 http(s) 地址"),
            apiKey.trim().takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("请填写密钥")
        )
        huangguoPage(JSONObject(get(config, "/api/v1/category")))
        write(config, "base_url", "key_iv", "key_ciphertext")
        HuangguoCloud.notifyChanged()
    }

    /** Applies a successful Hub settings response. No network check: the Hub already tested it. */
    fun applyCloudSettings(binding: String, settings: JSONObject) {
        val update = huangguoCloudUpdate(settings)
        synchronized(TmdbAccessGate.lock) {
            check(credentials.isBound && !credentials.revoked && credentials.bindingInstance == binding) { "绑定已变更" }
            when (update) {
                HuangguoCloudUpdate.Keep -> Unit
                HuangguoCloudUpdate.Remove -> HuangguoCloud.clear(appContext)
                is HuangguoCloudUpdate.Replace -> if (update.config != cloudConfig()) {
                    write(update.config, CLOUD_BASE_URL, CLOUD_IV, CLOUD_CIPHERTEXT, binding)
                    HuangguoCloud.notifyChanged()
                }
            }
        }
    }

    private fun write(config: HuangguoConfig, urlName: String, ivName: String, cipherName: String, binding: String? = null) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encrypted = cipher.doFinal(config.apiKey.toByteArray(Charsets.UTF_8))
        val edit = preferences.edit().putString(urlName, config.baseUrl)
            .putString(ivName, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(cipherName, Base64.encodeToString(encrypted, Base64.NO_WRAP))
        if (binding != null) edit.putString(CLOUD_BINDING, binding)
        check(edit.commit()) { "无法保存配置" }
    }

    /** Removes only the manual configuration. */
    fun clear() {
        preferences.edit().remove("base_url").remove("key_iv").remove("key_ciphertext").commit()
        HuangguoCloud.keyCache.clear()
        playCache.clear()
        HuangguoCloud.notifyChanged()
    }

    fun categories(): List<VideoCategory> {
        val config = required()
        val groups = JSONArray(get(config, "/api/v1/category/selectors"))
        val genres = (0 until groups.length()).mapNotNull { groups.optJSONObject(it) }
            .firstOrNull { it.optString("key") == "genre" }
            ?.optJSONArray("options")
            ?.let { options ->
                (0 until options.length()).mapNotNull { options.optJSONObject(it) }
                    .map { VideoCategory(it.optString("id"), it.optString("name")) }
                    .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            }.orEmpty()
        // The ranking boards are optional: a failure here must not hide the genres.
        val boards = runCatching { rankBoards(config) }.getOrDefault(emptyList())
        return genres + boards
    }

    /** Shows only the three ranking tabs the product uses: 漫剧, 真人剧 and AI剧. */
    private fun rankBoards(config: HuangguoConfig): List<VideoCategory> =
        rankBoardsFrom(JSONArray(get(config, "/api/v1/rank/panel")))

    fun rank(groupId: String, subId: String, cursor: String?): HuangguoPage = huangguoPage(JSONObject(get(required(),
        "/api/v1/rank" + query("rank" to groupId, "rank_sub" to subId, "cursor" to cursor))))

    fun browse(genre: String?, cursor: String?): HuangguoPage = huangguoPage(JSONObject(get(required(), "/api/v1/category" +
        query("genre" to genre, "cursor" to cursor))))

    fun search(text: String, cursor: String? = null): HuangguoPage = huangguoPage(JSONObject(get(required(),
        "/api/v1/series/search" + query("q" to text.trim(), "cursor" to cursor))))

    fun detail(video: RemoteVideo): RemoteVideoDetail {
        val config = required()
        val path = "/api/v1/series/${encode(video.remoteId)}"
        val full = huangguoVideo(JSONObject(get(config, path))) ?: video
        // Upcoming seasons have no episodes yet. Without seasons the series id itself is used.
        val seasons = huangguoSeasons(runCatching { get(config, "$path/seasons") }.getOrDefault("null"))
            .filterNot { it.upcoming }
        if (seasons.size <= 1) {
            // One season keeps the plain line name, which synced history already uses.
            val seriesId = seasons.firstOrNull()?.seriesId ?: video.remoteId
            val episodes = episodesOf(config, seriesId)
            check(episodes.isNotEmpty()) { "这部短剧暂时没有可播放的剧集" }
            return RemoteVideoDetail(full, listOf(PlaybackLine(HUANGGUO_NAME, episodes, seriesId)))
        }
        // Only the first season with episodes is fetched now. The other seasons load when
        // they are chosen, so the detail page is not held up by every season's episode list.
        var firstEpisodes: List<PlaybackEpisode> = emptyList()
        val firstIndex = seasons.indexOfFirst { season ->
            firstEpisodes = episodesOf(config, season.seriesId)
            firstEpisodes.isNotEmpty()
        }
        check(firstIndex >= 0) { "这部短剧暂时没有可播放的剧集" }
        val lines = seasons.mapIndexed { index, season ->
            PlaybackLine(season.displayName, if (index == firstIndex) firstEpisodes else emptyList(), season.seriesId)
        }
        return RemoteVideoDetail(full, lines)
    }

    /** Episodes of one season, loaded when that season is chosen. */
    fun seasonEpisodes(seriesId: String): List<PlaybackEpisode> = episodesOf(required(), seriesId)

    private fun episodesOf(config: HuangguoConfig, seriesId: String): List<PlaybackEpisode> =
        huangguoEpisodes(seriesId, JSONArray(get(config, "/api/v1/series/${encode(seriesId)}/episodes")))

    /** All resolutions of an episode, the service's default first. Called off the main thread. */
    fun qualities(url: String): List<HuangguoQuality> {
        val (seriesId, videoId) = huangguoEpisodeIds(url) ?: throw IOException("无法识别剧集地址")
        val config = config() ?: throw IOException("请先在配置中设置红果短剧")
        val now = System.currentTimeMillis()
        playCache[url]?.takeIf { now - it.first < PLAY_CACHE_MS && it.second == config }?.let { return it.third }
        val ordered = try {
            val info = JSONObject(get(config, "/api/v1/episodes/${encode(videoId)}/play" + query("seriesId" to seriesId)))
            parseHuangguoQualities(info, config.baseUrl)
        } catch (error: Exception) {
            throw IOException(error.message ?: "无法获取播放地址", error)
        }
        playCache[url] = Triple(now, config, ordered)
        return ordered
    }

    /** Called on the player's loading thread. Returns the media URL and the headers it needs. */
    fun resolvePlayback(url: String, quality: String? = null): Pair<String, Map<String, String>> {
        val config = config() ?: throw IOException("请先在配置中设置红果短剧")
        val options = qualities(url)
        // No pick, or one this episode cannot match, falls back to the rules in chooseHuangguoQuality.
        val media = chooseHuangguoQuality(options, quality).url
        // Only the service's own media proxy needs the key; never send it elsewhere.
        val needsKey = media.startsWith("${config.baseUrl}/api/v1/media/")
        return media to if (needsKey) mapOf("X-API-Key" to config.apiKey) else emptyMap()
    }

    /** Forgets a play address the media server no longer accepts. */
    fun invalidatePlayback(url: String) { playCache.remove(url) }

    private fun required() = config() ?: throw IllegalStateException("请先在配置中设置红果短剧")

    private fun get(config: HuangguoConfig, path: String): String {
        val (status, body) = retryOnBadGateway { request(config, path) }
        if (status !in 200..299) throw IllegalStateException(when (status) {
            401 -> "红果短剧密钥无效或已过期"
            403 -> "这一集暂未授权播放"
            404 -> "红果短剧中找不到该内容"
            else -> "红果短剧服务异常（HTTP $status）"
        })
        return body
    }

    private fun request(config: HuangguoConfig, path: String): Pair<Int, String> {
        val connection = URL(config.baseUrl + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 45_000
        // Redirects could carry the key to another host.
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "CineoTV/1.0 Android")
        connection.setRequestProperty("X-API-Key", config.apiKey)
        return try {
            val status = connection.responseCode
            status to if (status in 200..299) connection.inputStream.bufferedReader().use { it.readText() } else ""
        } finally {
            connection.disconnect()
        }
    }

    private fun query(vararg pairs: Pair<String, String?>): String {
        val text = pairs.filter { !it.second.isNullOrBlank() }.joinToString("&") { "${it.first}=${encode(it.second!!)}" }
        return if (text.isEmpty()) "" else "?$text"
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun decode(name: String) = Base64.decode(preferences.getString(name, null), Base64.NO_WRAP)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "cineo_huangguo_api_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PLAY_CACHE_MS = 10 * 60_000L
    }
}
