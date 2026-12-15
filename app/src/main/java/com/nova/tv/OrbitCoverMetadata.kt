package com.nova.tv

import org.json.JSONObject

internal data class OrbitCoverMetadata(
    val rating: String?,
    val episodes: String?,
    val duration: String? = null,
    val views: String? = null,
    val likes: String? = null
)

/** Jable items are identified by plugin id or by the `jable:` item key prefix. */
internal fun isOrbitJablePlugin(pluginId: String?, itemKey: String?): Boolean =
    pluginId == "jable" || itemKey?.substringBefore(':', "") == "jable"

/**
 * Reads the jable `summary` line, e.g. "时长 2:31:24 · 观看 8881 · 喜欢 66".
 * Each field is accepted only when its own label and number format match; nothing is inferred.
 */
internal fun orbitJableStats(pluginId: String?, itemKey: String?, summary: String?): OrbitCoverMetadata {
    if (!isOrbitJablePlugin(pluginId, itemKey) || summary.isNullOrBlank()) return OrbitCoverMetadata(null, null)
    val durationPattern = Regex("时长\\s*(\\d{1,3}(?::\\d{1,2}){1,2})")
    val viewsPattern = Regex("观看\\s*(\\d{1,12})")
    val likesPattern = Regex("喜欢\\s*(\\d{1,12})")
    var duration: String? = null
    var views: String? = null
    var likes: String? = null
    for (segment in summary.split('·').map { it.trim() }) {
        durationPattern.matchEntire(segment)?.let { if (duration == null) duration = it.groupValues[1] }
        viewsPattern.matchEntire(segment)?.let { if (views == null) views = "观看 ${it.groupValues[1].toLong()}" }
        likesPattern.matchEntire(segment)?.let { if (likes == null) likes = "喜欢 ${it.groupValues[1].toLong()}" }
    }
    return OrbitCoverMetadata(null, null, duration, views, likes)
}

/** Combines the existing rating/episode prefix parser with jable stats for one cover. */
internal fun orbitCardMetadata(pluginId: String?, content: String?, itemKey: String?, summary: String?): OrbitCoverMetadata {
    val base = orbitCoverMetadata(pluginId, content, itemKey)
    val stats = orbitJableStats(pluginId, itemKey, summary)
    val drama = orbit91DramaMetadata(pluginId, itemKey, summary)
    return base.copy(
        rating = base.rating ?: drama.rating,
        episodes = base.episodes ?: drama.episodes,
        duration = stats.duration, views = stats.views, likes = stats.likes
    )
}

/** Reads the 91短剧 summary, e.g. "更新中 · 3集 · ★8.3 · 成人短剧 · 4万热度". Only rating and episodes are shown. */
internal fun orbit91DramaMetadata(pluginId: String?, itemKey: String?, summary: String?): OrbitCoverMetadata {
    val supported = pluginId == "91crdj" || itemKey?.substringBefore(':', "") == "91crdj"
    if (!supported || summary.isNullOrBlank()) return OrbitCoverMetadata(null, null)
    val episodePattern = Regex("(\\d{1,6})\\s*集")
    val ratingPattern = Regex("★\\s*(\\d{1,2}(?:\\.\\d{1,2})?)")
    var rating: String? = null
    var episodes: String? = null
    for (segment in summary.split('·').map { it.trim() }) {
        ratingPattern.matchEntire(segment)?.let {
            val value = it.groupValues[1]
            if (rating == null && value.toDoubleOrNull()?.let { v -> v in 0.0..10.0 } == true) rating = "$value 分"
        }
        episodePattern.matchEntire(segment)?.let {
            val value = it.groupValues[1].toIntOrNull()
            if (episodes == null && value != null && value > 0) episodes = "$value 集"
        }
    }
    return OrbitCoverMetadata(rating, episodes)
}

/** Preview video is shown only for jable items and only when the URL is HTTPS. */
internal fun orbitPreviewUrl(pluginId: String?, itemKey: String?, raw: JSONObject): String? {
    if (!isOrbitJablePlugin(pluginId, itemKey)) return null
    return safeMediaUri(raw.optString("preview_url")).takeUnless { it.isNullOrBlank() }
}

/** Only the metadata prefix is interpreted; the synopsis is never searched for numbers. */
internal fun orbitCoverMetadata(pluginId: String?, content: String?, itemKey: String? = null): OrbitCoverMetadata {
    val supported = pluginId in setOf("aihuangdou", "huangguoai") ||
        itemKey?.substringBefore(':', "") == "huangguoai"
    if (!supported || content.isNullOrBlank()) return OrbitCoverMetadata(null, null)
    val ratingPattern = Regex("评分\\s*(\\d{1,2}(?:\\.\\d{1,2})?)\\s*分")
    val episodePattern = Regex("(\\d{1,6})\\s*集")
    var rating: String? = null
    var episodes: String? = null
    for (segment in content.split('·').map { it.trim() }) {
        val score = ratingPattern.matchEntire(segment)
        val count = episodePattern.matchEntire(segment)
        when {
            score != null -> {
                val value = score.groupValues[1]
                if (rating == null && value.toDoubleOrNull()?.let { it in 0.0..10.0 } == true) rating = "$value 分"
            }
            count != null -> {
                val value = count.groupValues[1]
                if (episodes == null && value.toIntOrNull()?.let { it > 0 } == true) episodes = "${value.toInt()} 集"
            }
            segment in setOf("更新中", "已完结", "完结") -> Unit
            segment.matches(Regex("评分\\s*[^\\s·]{1,8}(?:\\s*分)?")) -> Unit
            else -> break
        }
    }
    return OrbitCoverMetadata(rating, episodes)
}
