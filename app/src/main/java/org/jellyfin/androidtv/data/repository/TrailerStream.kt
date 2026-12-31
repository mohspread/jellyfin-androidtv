package org.jellyfin.androidtv.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

internal enum class TrailerSource { LOCAL, PLUGIN, EMBED, EXTERNAL }

internal fun trailerOrder(local: Boolean, youtube: Boolean) = buildList {
	if (local) add(TrailerSource.LOCAL)
	if (youtube) {
		add(TrailerSource.PLUGIN)
		add(TrailerSource.EMBED)
	}
	add(TrailerSource.EXTERNAL)
}

@Serializable
internal data class TrailerTrack(
	val path: String,
	val mimeType: String,
	val codec: String,
	val width: Int? = null,
	val height: Int? = null,
)

@Serializable
internal data class TrailerStream(val title: String, val durationMs: Long, val video: TrailerTrack, val audio: TrailerTrack?)

private val trailerJson = Json { ignoreUnknownKeys = true }

internal fun parseTrailer(body: String): TrailerStream = trailerJson.decodeFromString<TrailerStream>(body).also {
	require(it.durationMs >= 0 && (it.video.width ?: 0) > 0 && (it.video.height ?: 0) > 0)
	for (track in listOfNotNull(it.video, it.audio)) {
		require(track.mimeType.isNotBlank() && track.codec.isNotBlank() && track.path.isNotBlank())
	}
}

private fun HttpUrl.sameOrigin(base: HttpUrl) = scheme == base.scheme && host == base.host && port == base.port &&
	username.isEmpty() && password.isEmpty()

internal fun trailerUrl(base: HttpUrl, path: String): HttpUrl {
	val uri = URI(path)
	require(!uri.isAbsolute && uri.rawAuthority == null && uri.rawFragment == null)
	require(!uri.path.startsWith("//") && '\\' !in uri.path && uri.path.removePrefix("/").isNotBlank())
	require(uri.path.split('/').none { it == "." || it == ".." })
	val root = base.newBuilder().addPathSegment("").build()
	return requireNotNull(root.resolve(path.removePrefix("/"))).also {
		require(it.sameOrigin(base) && it.encodedPath.startsWith(root.encodedPath))
	}
}

// Check the actual outgoing URL too, including seeks and any Media3-generated requests.
internal fun trailerHttp(base: HttpUrl, token: String) = OkHttpClient.Builder()
	.followRedirects(false).followSslRedirects(false).readTimeout(30, TimeUnit.SECONDS)
	.addInterceptor { chain ->
		val request = chain.request()
		if (!request.url.sameOrigin(base)) throw IOException("Invalid trailer origin")
		// Jellyfin's legacy token headers can be disabled on the server, so use the standard one.
		if (request.header("Authorization") != null) return@addInterceptor chain.proceed(request)
		val authorization = "MediaBrowser " + AuthorizationHeaderBuilder.buildParameter("Token", token)
		chain.proceed(request.newBuilder().header("Authorization", authorization).build())
	}.build()

// Only a 404 on the metadata endpoint indicates a missing plugin.
internal suspend fun ApiClient.fetchTrailer(id: String, height: Int, codecs: String): TrailerStream? {
	require(id.matches(youtubeId) && height > 0 && codecs.isNotBlank())
	val response = try {
		request(
			method = HttpMethod.GET,
			pathTemplate = "/TrailerStream/$id",
			queryParameters = mapOf("maxHeight" to height, "codecs" to codecs),
		)
	} catch (e: InvalidStatusException) {
		if (e.status == 404) return null
		throw e
	}
	if (response.status == 404) return null
	require(response.status in 200..299)
	return parseTrailer(response.body.decodeToString())
}
