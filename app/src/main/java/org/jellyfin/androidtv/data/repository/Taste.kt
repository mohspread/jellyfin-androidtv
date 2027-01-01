package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import kotlin.math.abs

internal val Recommendation.identity get() = "$series:$tmdb"
internal val Boolean.media get() = if (this) "shows" else "movies"

internal data class Seed(val series: Boolean, val id: Int, val title: String, val rating: Int, val date: String) {
	val weight get() = when (rating) {
		10 -> 1.0
		9 -> .85
		8 -> .7
		7 -> .15
		in 1..4 -> -.7
		else -> 0.0
	}
}

internal fun strongest(seeds: List<Seed>) = seeds.filter { it.weight != 0.0 }
	.sortedWith(compareByDescending<Seed> { abs(it.weight) }.thenByDescending { it.date }.thenBy { it.series }.thenBy { it.id })
	.distinctBy { it.series to it.id }.take(30)

@Serializable
internal data class Related(val item: Recommendation, val rating: Double, val votes: Int, val rank: Int)

private class Candidate(val related: Related) {
	var score = (related.rating - 6.5).coerceAtLeast(0.0) * .18
	val positives = mutableMapOf<Seed, Double>()
	val lesser = related.votes in 0 until 5000 && related.rating >= 7
}

internal fun rank(
	lists: Map<Seed, List<Related>>,
	excluded: Set<String>,
	languages: Set<String>,
	library: LibraryIndex?,
): List<Recommendation> {
	val pool = mutableMapOf<String, Candidate>()
	for (seed in strongest(lists.keys.toList())) {
		for (related in lists.getValue(seed).distinctBy { it.item.identity }) {
			val item = related.item
			if (item.identity in excluded || item.language in languages || library?.played(item) == true) continue
			val candidate = pool.getOrPut(item.identity) { Candidate(related) }
			val contribution = seed.weight * (1 - related.rank / 60.0)
			candidate.score += contribution
			if (contribution > 0) candidate.positives[seed] = contribution
		}
	}
	val remaining = pool.values.filter { it.positives.isNotEmpty() && it.score > 0 }
		.sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.related.item.identity }).toMutableList()
	val counts = mutableMapOf<Seed, Int>()
	var rareCount = 0
	return buildList {
		while (size < 20 && remaining.isNotEmpty()) {
			val series = size % 2 == 1
			val group = remaining.filter { it.related.item.series == series }.ifEmpty { remaining }
			val diverse = group.filter { it.positives.keys.any { seed -> counts.getOrDefault(seed, 0) < 3 } }.ifEmpty { group }
			// Reserve a quarter of slots, moving a pick forward if only this type has enough.
			val otherRare = remaining.count { it.related.item.series != series && it.lesser }
			val rare = rareCount < (size + 1) / 4 ||
				rareCount + otherRare + (19 - size) / 2 < 5
			val chosen = diverse.firstOrNull { it.lesser == rare } ?: diverse.first()
			remaining.remove(chosen)
			if (chosen.lesser) rareCount++
			val reasons = chosen.positives.keys.sortedByDescending { chosen.positives[it] }
			val source = reasons.firstOrNull { counts.getOrDefault(it, 0) < 3 } ?: reasons.first()
			counts[source] = counts.getOrDefault(source, 0) + 1
			add(chosen.related.item.copy(reasons = reasons.map { it.title }.distinct().take(2)))
		}
	}
}

@Serializable
private data class RelatedCache(val time: Long, val items: List<Related>)

internal class Taste(private val account: TraktAccount, private val directory: File) {
	private suspend fun related(seed: Seed): List<Related> {
		val file = File(directory, "related-${seed.series.media}-${seed.id}.json")
		val now = System.currentTimeMillis()
		val cache = runCatching { Json.decodeFromString<RelatedCache>(file.readText()) }.getOrNull()
		if (cache != null && now - cache.time in 0 until 604800000L) return cache.items
		val reply = account.api("${seed.series.media}/${seed.id}/related?extended=full&limit=40")
		val items = Json.parseToJsonElement(reply.body).jsonArray.take(40).mapIndexedNotNull { rank, entry ->
			val data = entry.jsonObject
			val item = data.recommendation(seed.series) ?: return@mapIndexedNotNull null
			Related(item, data.text("rating")?.toDoubleOrNull() ?: 0.0, data.text("votes")?.toIntOrNull() ?: -1, rank)
		}
		runCatching { file.writeText(Json.encodeToString(RelatedCache(now, items))) }
		return items
	}

	suspend fun load(excluded: MutableSet<String>, languages: Set<String>, library: LibraryIndex?): List<Recommendation> = coroutineScope {
		val seeds = listOf(false, true).map { series ->
			async {
				val type = series.media
				val ratings = account.pages("users/me/ratings/$type")
				val watched = account.pages("sync/watched/$type")
				val keys = (ratings + watched).mapNotNull { it.mediaItem(series)?.recommendation(series)?.identity }
				val rated = ratings.mapNotNull { row ->
					val media = row.mediaItem(series) ?: return@mapNotNull null
					val id = (media["ids"] as? JsonObject)?.number("trakt") ?: return@mapNotNull null
					Seed(series, id, media.string("title"), row.string("rating").toInt(), row.string("rated_at"))
				}
				keys to rated
			}
		}.awaitAll()
		seeds.forEach { excluded.addAll(it.first) }
		val chosen = strongest(seeds.flatMap { it.second })
		val lists = chosen.map { seed ->
			async {
				try {
					seed to related(seed)
				} catch (e: CancellationException) {
					throw e
				} catch (_: Exception) {
					null
				}
			}
		}.awaitAll().filterNotNull()
		// One unavailable title is harmless. Many failures mean Trakt is unreachable, so keep the previous list.
		check(lists.size * 4 >= chosen.size * 3)
		rank(lists.toMap(), excluded, languages, library)
	}
}

internal fun JsonObject.mediaItem(series: Boolean) = get(if (series) "show" else "movie") as? JsonObject
