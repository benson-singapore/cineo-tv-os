package com.nova.tv

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource

/** Turns a stable `huangguo://` reference into a media request, renewing an expired address. */
@UnstableApi
internal class HuangguoDataSource(
    private val upstream: DataSource,
    private val client: HuangguoClient
) : DataSource by upstream {
    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri.scheme != "huangguo") return upstream.open(dataSpec)
        val reference = dataSpec.uri.toString()
        return openWithFreshAddress(
            resolve = { client.resolvePlayback(reference) },
            open = { (media, headers) -> upstream.open(dataSpec.withUri(Uri.parse(media)).withAdditionalHeaders(headers)) },
            isStale = { it is HttpDataSource.InvalidResponseCodeException && isStaleMediaStatus(it.responseCode) },
            discard = { upstream.close(); client.invalidatePlayback(reference) }
        )
    }

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
}
