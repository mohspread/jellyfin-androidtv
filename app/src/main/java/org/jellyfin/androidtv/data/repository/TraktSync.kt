package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*

internal fun syncAccepted(reply: Reply, series: Boolean, rating: Boolean): Boolean = runCatching {
	if (reply.status !in 200..299) return false
	val data = reply.obj()
	val missing = data.getValue("not_found").jsonObject
	if (missing.values.any { it != JsonNull && it.jsonArray.isNotEmpty() }) return false
	val field = if (series && !rating) "episodes" else series.media
	val groups = if (rating) listOf("added", "existing") else listOf("added", "updated", "existing")
	groups.any { group ->
		val count = (data[group] as? JsonObject)?.get(field) as? JsonPrimitive
		count != null && !count.isString && (count.intOrNull ?: 0) > 0
	}
}.getOrDefault(false)

internal suspend fun TraktAccount.sync(item: Recommendation, rating: Int? = null): Boolean {
	require(rating == null || rating in 1..10)
	if (rating == null) {
		// Trakt does not deduplicate history writes, even for identical timestamps.
		val watched = pages("sync/watched/${item.series.media}")
		if (watched.any { it.mediaItem(item.series)?.recommendation(item.series)?.tmdb == item.tmdb }) return true
	}
	val body = buildJsonObject {
		putJsonArray(item.series.media) {
			addJsonObject {
				putJsonObject("ids") { put("tmdb", item.tmdb) }
				if (rating != null) put("rating", rating)
			}
		}
	}
	val reply = api(if (rating == null) "sync/history" else "sync/ratings", body)
	return syncAccepted(reply, item.series, rating != null)
}

internal class OptimisticRemoval {
	val removed = MutableStateFlow(emptySet<String>())

	fun restore(prefix: String) {
		removed.update { ids -> ids.filterNot { it.startsWith(prefix) }.toSet() }
	}

	suspend fun save(id: String, action: suspend () -> Boolean): Boolean {
		removed.update { if (id in it) return false else it + id }
		var saved = false
		try {
			saved = action()
			return saved
		} finally {
			if (!saved) removed.update { it - id }
		}
	}
}
