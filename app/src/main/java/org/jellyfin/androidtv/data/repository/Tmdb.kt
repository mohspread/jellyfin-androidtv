package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

// Never propagate transport exceptions (including request URLs) or remote error bodies.
internal inline fun safeMetadata(fetch: () -> ResultList): ResultList = try {
	fetch()
} catch (e: CancellationException) {
	throw e
} catch (_: Exception) {
	ResultList(problem = Problem.FAILURE)
}

internal class Tmdb {
	private val client by lazy {
		OkHttpClient.Builder()
			.followRedirects(false)
			.followSslRedirects(false)
			.retryOnConnectionFailure(false)
			.build()
	}
	private val slots = Semaphore(4)

	suspend fun load(items: List<Recommendation>, key: String) = enrichAll(items) { request(it, key) }

	internal suspend fun enrichAll(
		items: List<Recommendation>,
		fetch: suspend (Recommendation) -> ResultList,
	): ResultList = coroutineScope {
		val stop = AtomicReference<Problem?>()
		val failure = AtomicReference<Problem?>()
		val results = items.map { item ->
			async {
				slots.withPermit {
					if (stop.get() != null) return@withPermit item
					val result = safeMetadata { fetch(item) }
					when (result.problem) {
						Problem.KEY -> stop.set(Problem.KEY)
						Problem.LIMITED -> stop.compareAndSet(null, Problem.LIMITED)
						Problem.FAILURE -> failure.set(Problem.FAILURE)
						else -> Unit
					}
					result.items.firstOrNull() ?: item
				}
			}
		}.awaitAll()
		ResultList(results.filter { it.title.isNotBlank() }, stop.get() ?: failure.get())
	}

	/** Every page that could be loaded. */
	suspend fun search(query: String, key: String): List<List<Recommendation>> = coroutineScope {
		(1..2).map { page ->
			async {
				request("search/multi", mapOf("query" to query.take(200), "page" to "$page", "include_adult" to "false"), key) { status, body ->
					searchResponse(key, status, body)
				}.items
			}
		}.awaitAll()
	}

	private suspend fun request(item: Recommendation, key: String) = request(
		"${if (item.series) "tv" else "movie"}/${item.tmdb}", mapOf("append_to_response" to "videos,external_ids"), key,
	) { status, body -> metadataResponse(item, key, status, body) }

	private suspend fun request(
		path: String,
		parameters: Map<String, String>,
		key: String,
		parse: (status: Int, body: () -> String) -> ResultList,
	) = suspendCancellableCoroutine { continuation ->
		val url = HttpUrl.Builder().scheme("https").host("api.themoviedb.org").addPathSegments("3/$path")
		for ((name, value) in parameters) url.addQueryParameter(name, value)
		val request = Request.Builder()
		if (key.any { it.code !in 33..126 }) {
			continuation.resume(ResultList(problem = Problem.KEY))
			return@suspendCancellableCoroutine
		}
		if (key.startsWith("eyJ") && key.contains('.')) request.header("Authorization", "Bearer $key")
		else url.addQueryParameter("api_key", key)
		val call = client.newCall(request.url(url.build()).build())
		continuation.invokeOnCancellation { call.cancel() }
		call.enqueue(object : Callback {
			override fun onFailure(call: Call, e: IOException) {
				continuation.resume(ResultList(problem = Problem.FAILURE))
			}

			override fun onResponse(call: Call, response: Response) {
				continuation.resume(safeMetadata {
					response.use {
						parse(it.code) { it.body!!.string() }
					}
				})
			}
		})
	}
}

internal fun searchResponse(key: String, status: Int, body: () -> String): ResultList = when (status) {
	401 -> ResultList(problem = Problem.KEY)
	429 -> ResultList(problem = Problem.LIMITED)
	200 -> safeMetadata { ResultList(parseSearch(body())) }
	else -> ResultList(problem = Problem.FAILURE)
}

internal fun metadataResponse(item: Recommendation, key: String, status: Int, body: () -> String): ResultList =
	when (status) {
		401 -> ResultList(problem = Problem.KEY)
		// Removed titles stay missing, treating them as a failure would prevent the result from being cached
		404 -> ResultList(listOf(item))
		429 -> ResultList(problem = Problem.LIMITED)
		200 -> safeMetadata {
			val text = body()
			require(!text.contains(key))
			ResultList(listOf(item.enrich(text)))
		}
		else -> ResultList(problem = Problem.FAILURE)
	}
