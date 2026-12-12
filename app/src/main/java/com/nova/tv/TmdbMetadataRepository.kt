package com.nova.tv

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class TmdbPerson(val name: String, val role: String, val profileUrl: String)
data class TmdbEpisodeMetadata(
    val number: Int,
    val name: String,
    val overview: String,
    val stillUrl: String,
    val rating: Double
)
data class TmdbSeasonMetadata(
    val number: Int,
    val name: String,
    val overview: String,
    val posterUrl: String,
    val episodes: List<TmdbEpisodeMetadata>
)
data class TmdbTvMetadata(
    val title: String,
    val originalTitle: String,
    val overview: String,
    val year: String,
    val posterUrl: String,
    val backdropUrl: String,
    val rating: Double,
    val genres: List<String>,
    val runtimeMinutes: Int?,
    val directors: List<TmdbPerson>,
    val cast: List<TmdbPerson>,
    val seasons: List<TmdbSeasonMetadata>,
    val isMovie: Boolean = false,
    val tmdbId: Int? = null,
    val missingSeasons: List<Int> = emptyList(),
)

/** Stores the TMDB bearer token encrypted with an Android Keystore AES key. */
class TmdbSettingsStore(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("cineo_tv_tmdb", Context.MODE_PRIVATE)
    internal val database = CineoDatabase(context.applicationContext)
    internal val artworkDirectory = File(context.applicationContext.filesDir, "tmdb-artwork")
    private val credentials = DeviceCredentialStore(context.applicationContext)
    internal val configurationRevision = TmdbAccessGate.revision


    val cacheRetentionDays: Int
        get() = preferences.getInt(CACHE_RETENTION_DAYS, DEFAULT_CACHE_RETENTION_DAYS)
            .coerceIn(MIN_CACHE_RETENTION_DAYS, MAX_CACHE_RETENTION_DAYS)

    fun saveCacheRetentionDays(days: Int) {
        preferences.edit().putInt(
            CACHE_RETENTION_DAYS,
            days.coerceIn(MIN_CACHE_RETENTION_DAYS, MAX_CACHE_RETENTION_DAYS)
        ).apply()
    }

    /** Cloud credentials are usable only after settings for this exact binding commit. */
    private fun activeCloudBinding(): String? {
        if (!credentials.isBound || credentials.revoked) return null
        val instance = credentials.bindingInstance
        if (!database.bindingMatches(instance) || database.readSyncState("hub_settings_ready") != instance) return null
        if (preferences.getString(CLOUD_BINDING, null) != instance) return null
        if (!credentials.isBound || credentials.revoked || credentials.bindingInstance != instance || !database.bindingMatches(instance)) return null
        return instance
    }

    fun isConfigured(): Boolean = readToken() != null

    internal fun hasUnscopedLegacyToken(): Boolean = preferences.contains("token_iv") && preferences.contains("token_ciphertext")

    /** Local tokens are kept separately and never overwritten by Hub synchronization. */
    fun saveToken(token: String) = synchronized(TmdbAccessGate.lock) {
        saveEncrypted(token, LOCAL_IV, LOCAL_CIPHERTEXT, null)
        TmdbAccessGate.notifyChanged()
    }

    private fun saveEncrypted(token: String, ivKey: String, cipherKey: String, binding: String?) {
        val normalized = token.trim()
        require(normalized.isNotEmpty()) { "请输入有效的 TMDB API Token" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(normalized.toByteArray(Charsets.UTF_8))
        val edit = preferences.edit().putString(ivKey, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(cipherKey, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
        if (binding != null) edit.putString(CLOUD_BINDING, binding)
        check(edit.commit()) { "无法保存 TMDB 凭证" }
    }

    fun clearToken() = synchronized(TmdbAccessGate.lock) {
        check(preferences.edit().remove(LOCAL_IV).remove(LOCAL_CIPHERTEXT).commit()) { "无法清除本地 TMDB 凭证" }
        TmdbAccessGate.notifyChanged()
    }

    internal fun saveCloudToken(token: String?, binding: String) {
        if (token.isNullOrBlank()) {
            check(preferences.edit().remove(CLOUD_IV).remove(CLOUD_CIPHERTEXT).putString(CLOUD_BINDING, binding).commit()) {
                "无法保存云端 TMDB 设置"
            }
        } else saveEncrypted(token, CLOUD_IV, CLOUD_CIPHERTEXT, binding)
    }

    internal fun applyCloudValues(binding: String, data: JSONObject, writer: (String?, String) -> Unit = ::saveCloudToken) = synchronized(TmdbAccessGate.lock) {
        check(credentials.isBound && !credentials.revoked && credentials.bindingInstance == binding && database.bindingMatches(binding))
        database.invalidateHubSettings()
        val token = if (!data.isNull("tmdb_key")) data.optString("tmdb_key").takeIf(String::isNotBlank) else null
        writer(token, binding)
        check(credentials.isBound && !credentials.revoked && credentials.bindingInstance == binding && database.bindingMatches(binding))
        val prefs = data.optJSONObject("preferences") ?: JSONObject()
        database.applyHubSettings(binding, mapOf(
            "hub.tmdb_language" to prefs.optString("tmdb_language", "zh-CN"),
            "hub.include_adult" to prefs.optBoolean("include_adult", false).toString()
        ))
    }

    internal data class TokenLease(
        val token: String,
        val scope: String,
        val language: String,
        val includeAdult: Boolean,
        val source: String,
        val cacheFingerprint: String,
    ) {
        override fun toString(): String = "TokenLease([redacted])"
    }

    private fun decryptToken(ivKey: String, cipherKey: String): String? {
        val iv = preferences.getString(ivKey, null) ?: return null
        val ciphertext = preferences.getString(cipherKey, null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        }.getOrNull()?.takeIf(String::isNotBlank)
    }

    internal fun tokenLease(): TokenLease? = synchronized(TmdbAccessGate.lock) {
        val cloudBinding = activeCloudBinding()
        val cloudToken = if (cloudBinding != null) decryptToken(CLOUD_IV, CLOUD_CIPHERTEXT) else null
        val isCloud = cloudToken != null
        val token = cloudToken ?: decryptToken(LOCAL_IV, LOCAL_CIPHERTEXT) ?: return@synchronized null
        val iv = preferences.getString(if (isCloud) CLOUD_IV else LOCAL_IV, null) ?: return@synchronized null
        val currentBinding = if (credentials.isBound) credentials.bindingInstance else "unbound"
        val epoch = database.readSyncState("hub_settings_epoch", "none")
        val revoked = credentials.revoked || database.readSyncState("device_revoked") == "1"
        val material = "v2:$currentBinding:$epoch:$revoked:${if (isCloud) "cloud" else "local"}:$iv"
        val scope = sha256(material)
        val language = (if (cloudBinding != null) database.readAppSetting("hub.tmdb_language") else null)
            ?.takeIf { it.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) } ?: "zh-CN"
        val adult = cloudBinding != null && database.readAppSetting("hub.include_adult") == "true"
        val source = if (isCloud) "cloud" else "local"
        val bindingState = when {
            currentBinding == "unbound" -> "unbound"
            !revoked && database.bindingMatches(currentBinding) -> "bound"
            else -> "inactive"
        }
        val credentialIdentity = if (isCloud) token else iv
        val fingerprint = sha256(
            listOf(currentBinding, bindingState, source, credentialIdentity, language, adult.toString()).joinToString("\u0000")
        )
        TokenLease(token, scope, language, adult, source, fingerprint)
    }

    internal fun beginCloudRefresh(binding: String) = synchronized(TmdbAccessGate.lock) {
        check(credentials.isBound && !credentials.revoked && credentials.bindingInstance == binding && database.bindingMatches(binding))
        val proof = tokenLease()?.let { it.scope to it.cacheFingerprint }
        database.invalidateHubSettings(refreshProof = proof)
    }

    internal fun applyRefreshedCloudValues(binding: String, data: JSONObject) = synchronized(TmdbAccessGate.lock) {
        applyCloudValues(binding, data)
        val current = tokenLease()
        database.finishTmdbCacheRefresh(current?.scope, current?.cacheFingerprint)
        TmdbAccessGate.notifyChanged()
    }

    internal fun leaseIsCurrent(lease: TokenLease): Boolean = synchronized(TmdbAccessGate.lock) { tokenLease() == lease }

    internal fun cloudSetting(key: String): String? = synchronized(TmdbAccessGate.lock) {
        if (activeCloudBinding() != null) database.readAppSetting(key) else null
    }

    internal fun readToken(): String? = tokenLease()?.token
    internal fun usesLocalToken(): Boolean = tokenLease()?.source == "local"

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "cineo_tv_tmdb_token"
        // Legacy unscoped ciphertext is intentionally retained but never read: its
        // origin (local or a previous Hub account) cannot be established.
        const val LOCAL_IV = "local_token_iv"
        const val LOCAL_CIPHERTEXT = "local_token_ciphertext"
        const val CLOUD_IV = "cloud_token_iv"
        const val CLOUD_CIPHERTEXT = "cloud_token_ciphertext"
        const val CLOUD_BINDING = "cloud_binding_instance"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val CACHE_RETENTION_DAYS = "cache_retention_days"
        const val DEFAULT_CACHE_RETENTION_DAYS = 7
        const val MIN_CACHE_RETENTION_DAYS = 1
        const val MAX_CACHE_RETENTION_DAYS = 30
    }
}

/** Fetches details on demand and shares cached metadata with browsing screens. */
class TmdbMetadataRepository internal constructor(
    private val settings: TmdbSettingsStore,
    private val fetchResponse: ((String, Map<String, String>) -> JSONObject)? = null,
    private val watchHistory: () -> List<WatchRecord> = { emptyList() },
) {
    private val database = settings.database

    private val revision = MutableStateFlow(0L)
    val cacheRevision = revision.asStateFlow()
    internal val configurationRevision = settings.configurationRevision

    private var clearGeneration = 0L

    fun clearCache() = synchronized(TmdbAccessGate.lock) {
        clearGeneration++
        database.clearTmdbMetadataCache()
        settings.artworkDirectory.listFiles()?.forEach { it.delete() }
        revision.update { it + 1 }
    }

    internal data class ArtworkAccess(val lease: TmdbSettingsStore.TokenLease, val generation: Long)

    internal fun artworkAccess(): ArtworkAccess? = synchronized(TmdbAccessGate.lock) {
        settings.tokenLease()?.let { ArtworkAccess(it, clearGeneration) }
    }

    internal fun readArtwork(url: String, access: ArtworkAccess): ByteArray? = synchronized(TmdbAccessGate.lock) {
        if (!artworkAccessIsCurrent(access)) return@synchronized null
        artworkFile(url, access)?.let { runCatching { it.readFully() }.getOrNull() }
    }

    internal fun saveArtwork(url: String, bytes: ByteArray, access: ArtworkAccess): Boolean = synchronized(TmdbAccessGate.lock) {
        if (!artworkAccessIsCurrent(access)) return@synchronized false
        val file = artworkFile(url, access) ?: return@synchronized false
        runCatching {
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (failure: Exception) {
                file.failWrite(stream)
                throw failure
            }
        }
        true
    }

    private fun artworkAccessIsCurrent(access: ArtworkAccess): Boolean =
        access.generation == clearGeneration && settings.leaseIsCurrent(access.lease)

    private fun artworkFile(url: String, access: ArtworkAccess): AtomicFile? {
        if (!url.startsWith("https://image.tmdb.org/t/p/")) return null
        return AtomicFile(File(settings.artworkDirectory, artworkName(url, access.lease.cacheFingerprint)))
    }

    private fun artworkName(url: String, fingerprint: String): String = sha256("$fingerprint:$url")

    /** Cache-only lookup, scoped to the current credential and settings epoch. */
    suspend fun cachedDetails(video: RemoteVideo): TmdbTvMetadata? = withContext(Dispatchers.IO) {
        if (video.sourceId == HUANGGUO_SOURCE_ID) return@withContext null
        val lease = settings.tokenLease() ?: return@withContext null
        readCachedDetails(video, System.currentTimeMillis(), lease)
    }

    internal fun cacheKeyForLease(video: RemoteVideo, lease: TmdbSettingsStore.TokenLease): String =
        "${lease.scope}:${lease.language}:${lease.includeAdult}:${cacheIdentity(video)}"

    private fun cacheIdentity(video: RemoteVideo): String =
        "v3/" + sha256(listOf(video.sourceId, video.remoteId, video.id).joinToString("\u0000"))

    private fun readCachedDetails(
        video: RemoteVideo,
        now: Long,
        lease: TmdbSettingsStore.TokenLease,
        touch: Boolean = false,
    ): TmdbTvMetadata? = synchronized(TmdbAccessGate.lock) {
        if (!settings.leaseIsCurrent(lease)) return@synchronized null
        val key = cacheKeyForLease(video, lease)
        val (json, lastAccessedAt) = database.readTmdbMetadataCache(key) ?: return@synchronized null
        if (now - lastAccessedAt >= cacheRetentionMillis() &&
            watchHistory().none { cacheIdentity(it.video) == cacheIdentity(video) }
        ) return@synchronized null
        val metadata = runCatching { JSONObject(json).toTmdbTvMetadata() }.getOrNull()
        if (metadata == null) database.deleteTmdbMetadataCache(key)
        else if (touch) database.touchTmdbMetadataCache(key, now)
        metadata
    }

    internal fun commitCacheForLease(lease: TmdbSettingsStore.TokenLease, key: String, json: String, now: Long): Boolean = synchronized(TmdbAccessGate.lock) {
        if (!settings.leaseIsCurrent(lease)) return@synchronized false
        database.writeTmdbMetadataCache(key, json, now)
        revision.update { it + 1 }
        true
    }

    fun pruneExpiredCache() = synchronized(TmdbAccessGate.lock) {
        val lease = settings.tokenLease() ?: return@synchronized
        val expired = database.expiredTmdbMetadataKeys(System.currentTimeMillis() - cacheRetentionMillis())
        if (expired.isEmpty()) return@synchronized
        val history = watchHistory().map { cacheIdentity(it.video) }.toSet()
        val pendingScope = database.readSyncState("tmdb_refresh_scope")
        val removable = expired.filter { key ->
            val scope = key.substringBefore(':')
            val identity = key.split(':', limit = 4).last()
            scope != pendingScope && (scope != lease.scope || identity !in history)
        }
        if (removable.isEmpty()) return@synchronized
        removable.forEach(database::deleteTmdbMetadataCache)
        val retained = database.tmdbMetadataDocuments().asSequence()
            .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .flatMap { json ->
                val fingerprint = json.optString("artworkFingerprint")
                if (fingerprint.isBlank()) emptySequence()
                else json.toTmdbTvMetadata().artworkUrls().asSequence().map { url -> artworkName(url, fingerprint) }
            }
            .toHashSet()
        settings.artworkDirectory.listFiles()?.forEach { file ->
            if (file.name !in retained) file.delete()
        }
    }

    suspend fun validateToken(token: String) = withContext(Dispatchers.IO) {
        request("configuration", token.trim(), mapOf("language" to configuredLanguage()))
        Unit
    }

    suspend fun loadDetails(video: RemoteVideo): TmdbTvMetadata? {
        // Short dramas are not on TMDB; a title match would attach unrelated artwork.
        if (video.sourceId == HUANGGUO_SOURCE_ID) return null
        return withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val lease = settings.tokenLease() ?: return@withContext null
            val cacheKey = cacheKeyForLease(video, lease)
            val cached = readCachedDetails(video, now, lease, touch = true)
            pruneExpiredCache()
            val generation = synchronized(TmdbAccessGate.lock) { clearGeneration }
            if (cached != null) {
                val id = cached.tmdbId ?: return@withContext cached
                if (cached.missingSeasons.isEmpty()) return@withContext cached
                val recovered = loadSeasons(id, cached.missingSeasons, lease)
                if (recovered.isEmpty()) return@withContext cached.takeIf { settings.leaseIsCurrent(lease) }
                val updated = cached.copy(
                    seasons = (cached.seasons + recovered).distinctBy { it.number }.sortedBy { it.number },
                    missingSeasons = cached.missingSeasons - recovered.map { it.number }.toSet()
                )
                return@withContext updated.takeIf { storeDetails(lease, cacheKey, it, generation) }
            }
            val token = lease.token
            val year = video.year.take(4).toIntOrNull()
            val query = searchTitle(video.title)
            if (query.isBlank()) return@withContext null
            val parameters = mapOf(
                "query" to query,
                "language" to lease.language,
                "include_adult" to lease.includeAdult.toString()
            )
            val preferred = preferredType(video)
            val alternate = if (preferred == "tv") "movie" else "tv"
            fun find(type: String, withYear: Boolean): JSONObject? {
                val yearField = if (type == "tv") "first_air_date_year" else "year"
                val filters = if (withYear && year != null) parameters + (yearField to year.toString()) else parameters
                return request("search/$type", token, filters, lease).array("results")
                    .filter { it.optInt("id") > 0 }
                    .map { it to matchScore(video, it) }
                    .maxByOrNull { it.second }
                    ?.takeIf { it.second >= MIN_MATCH_SCORE }?.first
            }
            var type = preferred
            val match = (find(preferred, true)
                ?: find(alternate, true)?.also { type = alternate }
                ?: if (year != null) find(preferred, false) ?: find(alternate, false)?.also { type = alternate } else null)
                ?: return@withContext null
            val isMovie = type == "movie"
            val id = match.optInt("id")
            val details = request(
                "$type/$id",
                token,
                mapOf(
                    "language" to lease.language,
                    "append_to_response" to if (isMovie) "credits,images" else "credits,aggregate_credits,images",
                    "include_image_language" to "${lease.language.substringBefore('-')},en,null"
                ), lease
            )
            val seasonNumbers = details.array("seasons")
                .map { it.optInt("season_number", -1) }
                .filter { it > 0 }
                .distinct()
            val seasons = loadSeasons(id, seasonNumbers, lease)
            val credits = details.optJSONObject("credits") ?: JSONObject()
            val aggregateCredits = details.optJSONObject("aggregate_credits") ?: JSONObject()
            val crew = aggregateCredits.array("crew").ifEmpty { credits.array("crew") }
            val directors = crew.asSequence()
                .filter { member ->
                    member.optString("department").equals("Directing", ignoreCase = true) ||
                        member.optString("job").equals("Director", ignoreCase = true) ||
                        member.array("jobs").any { it.optString("job").equals("Director", ignoreCase = true) }
                }
                .distinctBy { it.optInt("id") }
                .map { member ->
                    val jobs = member.array("jobs").map { it.optString("job") }.filter(String::isNotBlank)
                    person(member, jobs.firstOrNull() ?: member.optString("job").ifBlank { "导演" })
                }
                .filter { it.name.isNotBlank() }
                .toList()
            val castEntries = aggregateCredits.array("cast").ifEmpty { credits.array("cast") }
            val cast = castEntries.take(16)
                .map { member ->
                    val character = member.optString("character").ifBlank {
                        member.array("roles").firstOrNull()?.optString("character").orEmpty()
                    }
                    person(member, character)
                }
                .filter { it.name.isNotBlank() }
            val images = details.optJSONObject("images") ?: JSONObject()
            fun artwork(field: String, group: String, size: String): String =
                imageUrl(details.optString(field), size)
                    .ifBlank { imageUrl(match.optString(field), size) }
                    .ifBlank { images.array(group).firstNotNullOfOrNull { item ->
                        imageUrl(item.optString("file_path"), size).takeIf(String::isNotBlank)
                    }.orEmpty() }
            val result = TmdbTvMetadata(
                title = details.optString(if (isMovie) "title" else "name").ifBlank { match.optString(if (isMovie) "title" else "name") },
                originalTitle = details.optString(if (isMovie) "original_title" else "original_name"),
                overview = details.optString("overview"),
                year = details.optString(if (isMovie) "release_date" else "first_air_date").take(4),
                posterUrl = artwork("poster_path", "posters", "w500"),
                backdropUrl = artwork("backdrop_path", "backdrops", "w1280"),
                rating = details.optDouble("vote_average", 0.0),
                genres = details.array("genres").map { it.optString("name") }.filter(String::isNotBlank),
                runtimeMinutes = if (isMovie) details.optInt("runtime").takeIf { it > 0 } else details.optJSONArray("episode_run_time")
                    ?.takeIf { it.length() > 0 }?.optInt(0)?.takeIf { it > 0 },
                directors = directors,
                cast = cast,
                seasons = seasons,
                isMovie = isMovie,
                tmdbId = id,
                missingSeasons = seasonNumbers - seasons.map { it.number }.toSet()
            )
            result.takeIf { storeDetails(lease, cacheKey, it, generation) }
        }
    }

    private fun storeDetails(lease: TmdbSettingsStore.TokenLease, key: String, metadata: TmdbTvMetadata, generation: Long): Boolean =
        synchronized(TmdbAccessGate.lock) {
            generation == clearGeneration && commitCacheForLease(
                lease, key, metadata.toJson().put("artworkFingerprint", lease.cacheFingerprint).toString(), System.currentTimeMillis()
            )
        }

    private suspend fun loadSeasons(id: Int, numbers: List<Int>, lease: TmdbSettingsStore.TokenLease): List<TmdbSeasonMetadata> =
        coroutineScope {
            numbers.map { number -> async {
                try { readSeason(id, number, lease.token, lease) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            } }.awaitAll().filterNotNull()
        }

    private fun cacheRetentionMillis(): Long =
        settings.cacheRetentionDays * MILLIS_PER_DAY

    private fun configuredLanguage(): String = settings.cloudSetting("hub.tmdb_language")
        ?.takeIf { it.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) } ?: "zh-CN"

    private fun readSeason(tvId: Int, seasonNumber: Int, token: String, lease: TmdbSettingsStore.TokenLease): TmdbSeasonMetadata {
        val data = request("tv/$tvId/season/$seasonNumber", token, mapOf("language" to lease.language), lease)
        val episodes = data.array("episodes").mapNotNull { episode ->
            val number = episode.optInt("episode_number", 0)
            if (number <= 0) null else TmdbEpisodeMetadata(
                number = number,
                name = episode.optString("name").ifBlank { "第${number}集" },
                overview = episode.optString("overview"),
                stillUrl = imageUrl(episode.optString("still_path"), "w780"),
                rating = episode.optDouble("vote_average", 0.0)
            )
        }
        return TmdbSeasonMetadata(
            number = seasonNumber,
            name = data.optString("name").ifBlank { "第${seasonNumber}季" },
            overview = data.optString("overview"),
            posterUrl = imageUrl(data.optString("poster_path"), "w500"),
            episodes = episodes
        )
    }

    private fun request(path: String, token: String, parameters: Map<String, String>, lease: TmdbSettingsStore.TokenLease? = null): JSONObject {
        if (lease != null) check(settings.leaseIsCurrent(lease)) { "TMDB 设置已变更" }
        fetchResponse?.let { fetch ->
            val result = fetch(path, parameters)
            if (lease != null) check(settings.leaseIsCurrent(lease)) { "TMDB 设置已变更" }
            return result
        }
        val builder = android.net.Uri.parse("https://api.themoviedb.org/3/").buildUpon()
        path.split('/').filter(String::isNotBlank).forEach { builder.appendPath(it) }
        parameters.forEach { (key, value) -> builder.appendQueryParameter(key, value) }
        val uri = builder.build()
        val connection = URL(uri.toString()).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("User-Agent", "CineoTV/1.0 Android")
        return try {
            val status = connection.responseCode
            if (status !in 200..299) {
                val reason = when (status) {
                    401, 403 -> "TMDB Token 无效或无权访问"
                    404 -> "TMDB 未找到对应剧集"
                    429 -> "TMDB 请求过于频繁，请稍后重试"
                    else -> "TMDB 请求失败（HTTP $status）"
                }
                throw IllegalStateException(reason)
            }
            val result = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            if (lease != null) check(settings.leaseIsCurrent(lease)) { "TMDB 设置已变更" }
            result
        } finally {
            connection.disconnect()
        }
    }

    private fun preferredType(video: RemoteVideo): String =
        if (Regex("剧集|电视剧|连续剧|[日韩美泰网]剧|短剧|番剧|动漫|动画|series|season|\\btv\\b|第\\s*\\d+\\s*季|\\bs\\d{1,2}\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn("${video.category} ${video.title}")) "tv" else "movie"

    private fun matchScore(video: RemoteVideo, candidate: JSONObject): Int {
        val query = normalize(video.title)
        val names = listOf("name", "original_name", "title", "original_title").map(candidate::optString)
            .map(::normalize).filter(String::isNotBlank)
        val titleScore = names.maxOfOrNull { name ->
            when {
                name == query -> 100
                name.startsWith(query) || query.startsWith(name) -> 75
                name.contains(query) || query.contains(name) -> 55
                else -> 0
            }
        } ?: 0
        val sourceYear = video.year.take(4).toIntOrNull()
        val tmdbYear = candidate.optString("first_air_date").ifBlank { candidate.optString("release_date") }.take(4).toIntOrNull()
        val yearPenalty = if (sourceYear != null && tmdbYear != null) (kotlin.math.abs(sourceYear - tmdbYear) * 3).coerceAtMost(30) else 0
        return titleScore - yearPenalty + candidate.optDouble("popularity", 0.0).toInt().coerceAtMost(4)
    }

    private fun person(raw: JSONObject, role: String) = TmdbPerson(
        name = raw.optString("name"),
        role = role,
        profileUrl = imageUrl(raw.optString("profile_path"), "w185")
    )

    private fun imageUrl(path: String, size: String): String =
        path.takeIf { it.startsWith("/") && it.length > 1 }?.let { "https://image.tmdb.org/t/p/$size/${it.removePrefix("/")}" }.orEmpty()

    private fun normalize(value: String): String = value.lowercase()
        .replace(Regex("第\\s*\\d+\\s*季|s\\d{1,2}(?:e\\d{1,3})?"), "")
        .replace(Regex("\\b(?:19|20)\\d{2}\\b"), "")
        .replace(Regex("[\\s\\p{Punct}·]+"), "")

    private fun searchTitle(value: String): String = value
        .replace(Regex("(?i)第\\s*\\d+\\s*季|S\\d{1,2}(?:E\\d{1,3})?"), " ")
        .replace(Regex("\\b(?:19|20)\\d{2}\\b"), " ")
        .trim()

    private fun JSONObject.array(name: String): List<JSONObject> {
        val array = optJSONArray(name) ?: return emptyList()
        return buildList { for (index in 0 until array.length()) array.optJSONObject(index)?.let(::add) }
    }

    private companion object {
        const val MIN_MATCH_SCORE = 50
        const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
    }
}

private fun TmdbTvMetadata.toJson(): JSONObject = JSONObject().apply {
    put("title", title)
    put("isMovie", isMovie)
    put("tmdbId", tmdbId ?: JSONObject.NULL)
    put("missingSeasons", JSONArray(missingSeasons))
    put("originalTitle", originalTitle)
    put("overview", overview)
    put("year", year)
    put("posterUrl", posterUrl)
    put("backdropUrl", backdropUrl)
    put("rating", rating)
    put("runtimeMinutes", runtimeMinutes ?: JSONObject.NULL)
    put("genres", JSONArray().apply { genres.forEach { put(it) } })
    put("directors", JSONArray().apply {
        directors.forEach { person ->
            put(JSONObject().apply {
                put("name", person.name)
                put("role", person.role)
                put("profileUrl", person.profileUrl)
            })
        }
    })
    put("cast", JSONArray().apply {
        cast.forEach { person ->
            put(JSONObject().apply {
                put("name", person.name)
                put("role", person.role)
                put("profileUrl", person.profileUrl)
            })
        }
    })
    put("seasons", JSONArray().apply {
        seasons.forEach { season ->
            put(JSONObject().apply {
                put("number", season.number)
                put("name", season.name)
                put("overview", season.overview)
                put("posterUrl", season.posterUrl)
                put("episodes", JSONArray().apply {
                    season.episodes.forEach { episode ->
                        put(JSONObject().apply {
                            put("number", episode.number)
                            put("name", episode.name)
                            put("overview", episode.overview)
                            put("stillUrl", episode.stillUrl)
                            put("rating", episode.rating)
                        })
                    }
                })
            })
        }
    })
}

private fun JSONObject.toTmdbTvMetadata(): TmdbTvMetadata = TmdbTvMetadata(
    title = optString("title"),
    isMovie = optBoolean("isMovie"),
    tmdbId = optInt("tmdbId").takeIf { it > 0 },
    missingSeasons = optJSONArray("missingSeasons")?.let { numbers ->
        (0 until numbers.length()).mapNotNull { numbers.optInt(it).takeIf { number -> number > 0 } }
    }.orEmpty(),
    originalTitle = optString("originalTitle"),
    overview = optString("overview"),
    year = optString("year"),
    posterUrl = optString("posterUrl"),
    backdropUrl = optString("backdropUrl"),
    rating = optDouble("rating", 0.0),
    genres = optJSONArray("genres").stringValues(),
    runtimeMinutes = optInt("runtimeMinutes", 0).takeIf { it > 0 },
    directors = optJSONArray("directors").objectValues().map { person ->
        TmdbPerson(person.optString("name"), person.optString("role"), person.optString("profileUrl"))
    },
    cast = optJSONArray("cast").objectValues().map { person ->
        TmdbPerson(person.optString("name"), person.optString("role"), person.optString("profileUrl"))
    },
    seasons = optJSONArray("seasons").objectValues().map { season ->
        TmdbSeasonMetadata(
            number = season.optInt("number"),
            name = season.optString("name"),
            overview = season.optString("overview"),
            posterUrl = season.optString("posterUrl"),
            episodes = season.optJSONArray("episodes").objectValues().map { episode ->
                TmdbEpisodeMetadata(
                    number = episode.optInt("number"),
                    name = episode.optString("name"),
                    overview = episode.optString("overview"),
                    stillUrl = episode.optString("stillUrl"),
                    rating = episode.optDouble("rating", 0.0)
                )
            }
        )
    }
)

private fun JSONArray?.stringValues(): List<String> {
    if (this == null) return emptyList()
    return buildList { for (index in 0 until length()) optString(index).takeIf(String::isNotBlank)?.let(::add) }
}

private fun JSONArray?.objectValues(): List<JSONObject> {
    if (this == null) return emptyList()
    return buildList { for (index in 0 until length()) optJSONObject(index)?.let(::add) }
}

internal fun TmdbTvMetadata.artworkUrls(): List<String> = buildList {
    add(backdropUrl)
    add(posterUrl)
    seasons.forEach { season ->
        add(season.posterUrl)
        season.episodes.forEach { add(it.stillUrl) }
    }
    cast.forEach { add(it.profileUrl) }
    directors.forEach { add(it.profileUrl) }
}.filter(String::isNotBlank).distinct()

private fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
