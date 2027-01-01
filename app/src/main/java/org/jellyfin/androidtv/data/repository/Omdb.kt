package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

internal val imdbId = Regex("tt[0-9]+")
private val score = Regex("(?:[1-9](?:\\.[0-9])?|0\\.[1-9]|10(?:\\.0)?)")
private val percent = Regex("(?:[0-9]|[1-9][0-9]|100)%")

@Serializable
internal data class Ratings(val imdb: String? = null, val tomatoes: String? = null) {
	init {
		require(imdb == null || score.matches(imdb))
		require(tomatoes == null || percent.matches(tomatoes))
	}
}

@Serializable
internal data class CachedRatings(val time: Long, val ratings: Ratings) {
	fun fresh(now: Long) = now - time in 0 until TimeUnit.DAYS.toMillis(7)
}

internal data class OmdbResult(val ratings: Ratings? = null, val stop: Boolean = false)

internal fun omdbResponse(status: Int, body: String): OmdbResult {
	if (status != 200) return OmdbResult(stop = status == 401 || status == 429)
	val data = try {
		Json.parseToJsonElement(body).jsonObject
	} catch (_: IllegalArgumentException) {
		return OmdbResult()
	}
	fun JsonObject.field(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
	if (data.field("Response") != "True") {
		val error = data.field("Error").orEmpty()
		return when {
			error.equals("Movie not found!", ignoreCase = true) -> OmdbResult(Ratings())
			else -> OmdbResult(stop = error.contains("limit", true) || error.contains("api key", true))
		}
	}
	val rt = (data["Ratings"] as? JsonArray)?.filterIsInstance<JsonObject>()
		?.firstOrNull { it.field("Source") == "Rotten Tomatoes" }?.field("Value")
	return OmdbResult(Ratings(data.field("imdbRating")?.takeIf(score::matches), rt?.takeIf(percent::matches)))
}

internal class Omdb {
	internal val client by lazy {
		OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
			.retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()
	}
	private val slots = Semaphore(3)

	internal fun request(id: String, key: String): Request {
		val url = HttpUrl.Builder().scheme("https").host("www.omdbapi.com")
			.addQueryParameter("i", id).addQueryParameter("apikey", key).build()
		return Request.Builder().url(url).build()
	}

	private suspend fun fetch(id: String, key: String) = suspendCancellableCoroutine { continuation ->
		val call = client.newCall(request(id, key))
		continuation.invokeOnCancellation { call.cancel() }
		call.enqueue(object : Callback {
			override fun onFailure(call: Call, e: IOException) {
				// Transport errors can include the credential-bearing URL.
				continuation.resume(OmdbResult())
			}

			override fun onResponse(call: Call, response: Response) {
				val result = try {
					response.use {
						val body = if (it.code == 200) it.body!!.string() else ""
						val parsed = omdbResponse(it.code, body)
						if (parsed.ratings != null && body.contains(key)) OmdbResult() else parsed
					}
				} catch (_: Exception) {
					OmdbResult()
				}
				continuation.resume(result)
			}
		})
	}

	// Serialize concurrent row and details lookups for the same ID, with bounded lock storage.
	private val locks = Array(64) { Mutex() }

	fun load(
		directory: File,
		ids: List<String>,
		key: String,
		lookup: suspend (String, String) -> OmdbResult = ::fetch,
	) = channelFlow {
		if (key.isBlank()) return@channelFlow
		val stopped = AtomicBoolean()
		for (id in ids.distinct().filter(imdbId::matches)) launch {
			locks[id.hashCode() and locks.lastIndex].withLock {
				val file = File(directory, "omdb-$id.json")
				val cached = runCatching { Json.decodeFromString<CachedRatings>(file.readText()) }.getOrNull()
				if (cached != null && cached.fresh(System.currentTimeMillis())) {
					send(id to cached.ratings)
					return@withLock
				}
				val ratings = slots.withPermit {
					ensureActive()
					if (stopped.get()) return@withLock
					val result = lookup(id, key)
					if (result.stop) stopped.set(true)
					result.ratings
				} ?: return@withLock
				// A partial or evicted cache file is treated as a miss on the next read.
				try {
					file.writeText(Json.encodeToString(CachedRatings(System.currentTimeMillis(), ratings)))
				} catch (_: IOException) {
					// Still show the result when storage is full.
				}
				send(id to ratings)
			}
		}
	}.flowOn(Dispatchers.IO)
}
