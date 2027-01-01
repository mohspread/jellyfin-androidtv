package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private const val SUBTITLE_PORT = 8787
private const val ANSWER_LIMIT = 4096L
private const val REMEMBER_MILLIS = 60_000L

internal enum class SubtitleState { READY, CHECKING, NONE }

/** The name of the video file without its folder, from a server path of either kind. */
internal fun videoFileName(path: String?): String? {
	// A streamed source is an address, which can carry a token and is not a file the helper knows.
	if (path == null || "://" in path) return null
	return path.substringAfterLast('/').substringAfterLast('\\').takeIf { it.isNotBlank() }
}

/** Only names and addresses that stay on the home network. */
internal fun homeHost(host: String): Boolean {
	val name = host.lowercase().removeSuffix(".")
	if (':' in name) {
		val first = name.substringBefore(':').toIntOrNull(16) ?: return false
		// Unique local and link-local
		return first in 0xfc00..0xfdff || first in 0xfe80..0xfebf
	}
	val numbers = name.split('.').map { it.toIntOrNull() }
	if (numbers.size == 4 && numbers.all { it != null && it in 0..255 }) {
		val (a, b) = numbers.filterNotNull()
		return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
	}
	if (name.endsWith(".local") || name.endsWith(".lan")) return true
	// A single label, but not an address written as one number.
	return name.isNotEmpty() && '.' !in name && !Regex("[0-9]+|0x[0-9a-f]*").matches(name)
}

/** An address typed in settings. The scheme and port can be left out. */
internal fun typedSubtitleAddress(input: String): HttpUrl? {
	val typed = input.trim()
	val full = if ("://" in typed) typed else "http://$typed"
	val address = radarrAddress(full) ?: return null
	val port = runCatching { URI(full).port }.getOrNull() ?: return null
	return if (port == -1) address.newBuilder().port(SUBTITLE_PORT).build() else address
}

/** Where to ask: the typed address, or else the Jellyfin server's host. Null when it is not on the home network. */
internal fun subtitleAddress(typed: String, server: String?): HttpUrl? {
	val address = if (typed.isNotBlank()) typedSubtitleAddress(typed)
	else server?.toHttpUrlOrNull()?.let { HttpUrl.Builder().scheme("http").host(it.host).port(SUBTITLE_PORT).build() }
	return address?.takeIf { homeHost(it.host) }
}

internal fun subtitleState(status: Int, body: String): SubtitleState? {
	if (status != 200) return null
	val data = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
	val version = data["version"] as? JsonPrimitive ?: return null
	if (version.isString || version.intOrNull != 1) return null
	val state = data["state"] as? JsonPrimitive ?: return null
	if (!state.isString) return null
	return when (state.content) {
		"ready" -> SubtitleState.READY
		"checking" -> SubtitleState.CHECKING
		"none" -> SubtitleState.NONE
		else -> null
	}
}

/** A plain client of its own: no Jellyfin headers or token ever go to the helper. */
internal val subtitleClient by lazy {
	OkHttpClient.Builder()
		.followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
		.proxy(Proxy.NO_PROXY)
		.connectTimeout(2, TimeUnit.SECONDS).callTimeout(2, TimeUnit.SECONDS).build()
}

private suspend fun fetchSubtitleState(request: Request) = suspendCancellableCoroutine { continuation ->
	val call = subtitleClient.newCall(request)
	continuation.invokeOnCancellation { call.cancel() }
	call.enqueue(object : Callback {
		override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

		override fun onResponse(call: Call, response: Response) {
			val state = try {
				response.use {
					val source = it.body!!.source()
					if (source.request(ANSWER_LIMIT + 1)) null else subtitleState(it.code, source.readUtf8())
				}
			} catch (_: Exception) {
				null
			}
			continuation.resume(state)
		}
	})
}

/** Asks the subtitle helper on the home server about a video. Every failure simply means no answer. */
internal class SubtitleStatus(
	private val send: suspend (Request) -> SubtitleState? = ::fetchSubtitleState,
	private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
	private data class Answer(val time: Long, val state: SubtitleState?)
	private val answers = ConcurrentHashMap<HttpUrl, Answer>()

	suspend fun state(address: HttpUrl, name: String): SubtitleState? {
		val url = address.newBuilder().addPathSegment("status").addQueryParameter("name", name).build()
		answers[url]?.takeIf { now() - it.time < REMEMBER_MILLIS }?.let { return it.state }
		val state = try {
			withContext(Dispatchers.IO) { send(Request.Builder().url(url).build()) }
		} catch (e: CancellationException) {
			throw e
		} catch (_: Exception) {
			null
		}
		if (answers.size >= 100) answers.clear()
		answers[url] = Answer(now(), state)
		return state
	}
}
