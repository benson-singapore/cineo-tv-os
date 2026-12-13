package com.nova.tv

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.util.concurrent.ConcurrentHashMap

/**
 * The resolution the viewer picked for 红果 playback, per series (the id the service calls a series;
 * each season has its own). It applies only to that series and lives in memory, so a restart
 * goes back to the highest available resolution.
 */
internal object HuangguoPlaybackQuality {
    private val picks = ConcurrentHashMap<String, String>()

    fun preferred(seriesId: String): String? = picks[seriesId]

    /** A null [name] clears the pick for the series. */
    fun choose(seriesId: String, name: String?) {
        if (name == null) picks.remove(seriesId) else picks[seriesId] = name
    }
}

/** Turns a stable `huangguo://` reference into a media request, renewing an expired address. */
@UnstableApi
internal class HuangguoDataSource(
    private val upstream: DataSource,
    private val client: HuangguoClient,
    private val quality: (seriesId: String) -> String? = { HuangguoPlaybackQuality.preferred(it) }
) : DataSource by upstream {
    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri.scheme != "huangguo") return upstream.open(dataSpec)
        val reference = dataSpec.uri.toString()
        val seriesId = huangguoEpisodeIds(reference)?.first
        return openWithFreshAddress(
            resolve = { client.resolvePlayback(reference, seriesId?.let(quality)) },
            open = { (media, headers) -> upstream.open(dataSpec.withUri(Uri.parse(media)).withAdditionalHeaders(headers)) },
            isStale = { it is HttpDataSource.InvalidResponseCodeException && isStaleMediaStatus(it.responseCode) },
            discard = { upstream.close(); client.invalidatePlayback(reference) }
        )
    }

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
}
