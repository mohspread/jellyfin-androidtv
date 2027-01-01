package org.jellyfin.androidtv.util.sdk

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jellyfin.androidtv.data.repository.youtubeId
import org.jellyfin.sdk.model.api.BaseItemDto

object TrailerUtils {
	private const val YOUTUBE_URL = "https://youtube.com/watch?v="
	private const val FRAMEWORK_STUB_PACKAGE = "com.android.tv.frameworkpackagestubs"

	internal fun videoId(src: String): String? {
		val url = src.toHttpUrlOrNull() ?: return null
		val parts = url.pathSegments
		val id = when (url.host) {
			"youtu.be", "www.youtu.be" -> parts.singleOrNull()
			"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "www.youtube-nocookie.com" ->
				when (parts.firstOrNull()) {
					"watch" -> url.queryParameter("v")
					"embed", "shorts", "live", "v" -> parts.getOrNull(1)
					else -> null
				}
			else -> null
		}
		return id?.takeIf { it.matches(youtubeId) }
	}

	internal fun videoIds(item: BaseItemDto) = item.remoteTrailers.orEmpty().mapNotNull { it.url?.let(::videoId) }.distinct()

	@JvmStatic
	fun getExternalTrailerIntent(src: String): Intent {
		val url = videoId(src)?.let { "$YOUTUBE_URL$it" } ?: src
		return Intent(Intent.ACTION_VIEW, url.toUri())
	}

	@JvmStatic
	fun getExternalTrailerIntent(context: Context, item: BaseItemDto): Intent? = item.remoteTrailers.orEmpty()
		.mapNotNull { it.url?.let(::getExternalTrailerIntent) }
		.firstOrNull { hasHandler(context, it) }

	fun youtubeIntent(context: Context, id: String): Intent? {
		if (!id.matches(youtubeId)) return null
		return getExternalTrailerIntent("$YOUTUBE_URL$id").takeIf { hasHandler(context, it) }
	}

	private fun hasHandler(context: Context, intent: Intent): Boolean {
		val component = intent.resolveActivity(context.packageManager)
		return component != null && component.packageName != FRAMEWORK_STUB_PACKAGE
	}

	@JvmStatic
	fun hasPlayableTrailers(context: Context, item: BaseItemDto): Boolean {
		// Local trailer
		if (item.localTrailerCount != null && item.localTrailerCount!! > 0) return true

		// External trailer
		if (videoIds(item).isNotEmpty() || getExternalTrailerIntent(context, item) != null) return true

		// No trailer found
		return false
	}
}
