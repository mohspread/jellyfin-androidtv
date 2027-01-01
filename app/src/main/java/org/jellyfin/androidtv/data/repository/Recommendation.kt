package org.jellyfin.androidtv.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable
internal data class Recommendation(
	val series: Boolean,
	val tmdb: Int,
	val title: String = "",
	val year: Int? = null,
	val imdb: String? = null,
	val tvdb: Int? = null,
	val poster: String? = null,
	val backdrop: String? = null,
	val overview: String? = null,
	val trailer: String? = null,
	/** Other trailers for the same title, used when [trailer] is blocked. */
	val otherTrailers: List<String> = emptyList(),
	val language: String? = null,
	val reasons: List<String> = emptyList(),
	/** Minutes for a movie, episodes for a series. */
	val length: Int? = null,
	/** Null until TMDB details were loaded. */
	val genres: List<String>? = null,
) {
	val kind get() = listOfNotNull(if (series) "Series" else "Movie", year).joinToString(" · ")
	val facts get() = listOfNotNull(
		year?.toString(),
		length?.let {
			when {
				series -> if (it == 1) "1 episode" else "$it episodes"
				it < 60 -> "${it}m"
				it % 60 == 0 -> "${it / 60}h"
				else -> "${it / 60}h ${it % 60}m"
			}
		},
		genres?.takeIf { it.isNotEmpty() }?.joinToString(", "),
	).joinToString("  ·  ")
	val because get() = if (reasons.isEmpty()) null else "Because you liked " + reasons.joinToString(" and ")
}

internal enum class Problem { KEY, PLUGIN, LINK, FAILURE, LIMITED }
internal data class ResultList(val items: List<Recommendation> = emptyList(), val problem: Problem? = null)

internal fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
internal fun JsonObject.number(name: String) = text(name)?.toIntOrNull()?.takeIf { it > 0 }

internal fun JsonObject.recommendation(series: Boolean): Recommendation? {
	val ids = get("ids") as? JsonObject ?: return null
	return Recommendation(
		series, ids.number("tmdb") ?: return null, text("title").orEmpty(),
		number("year"), ids.text("imdb"), ids.number("tvdb"), language = text("language")?.lowercase(),
	)
}

internal fun parseTrakt(series: Boolean, status: Int, body: String?): ResultList = when {
	status == 404 -> ResultList(problem = Problem.PLUGIN)
	status !in 200..299 -> ResultList(problem = Problem.FAILURE)
	status == 204 || body.isNullOrBlank() || body.trim() == "null" -> ResultList(problem = Problem.LINK)
	else -> try {
		ResultList(Json.parseToJsonElement(body).jsonArray.mapNotNull {
			(it as? JsonObject)?.recommendation(series)
		})
	} catch (_: IllegalArgumentException) {
		ResultList(problem = Problem.FAILURE)
	}
}

internal fun interleave(movies: List<Recommendation>, shows: List<Recommendation>) = sequence {
	for (i in 0 until maxOf(movies.size, shows.size)) {
		movies.getOrNull(i)?.let { yield(it) }
		shows.getOrNull(i)?.let { yield(it) }
	}
}.distinctBy { it.series to it.tmdb }.take(20).toList()

internal val youtubeId = Regex("[A-Za-z0-9_-]{11}")
private val imagePath = Regex("/[A-Za-z0-9_-]+\\.(jpg|png|webp)")

internal fun Recommendation.enrich(body: String): Recommendation {
	val data = Json.parseToJsonElement(body).jsonObject
	val videos = (data["videos"] as? JsonObject)?.get("results") as? JsonArray
	val trailers = videos?.filterIsInstance<JsonObject>()?.filter {
		it.text("site") == "YouTube" && it.text("key")?.matches(youtubeId) == true &&
			it.text("type") in listOf("Trailer", "Teaser")
	}?.sortedBy {
		when {
			it.text("type") == "Teaser" -> 2
			it.text("official") == "true" -> 0
			else -> 1
		}
	}.orEmpty().mapNotNull { it.text("key") }.distinct()
	return copy(
		language = language ?: data.text("original_language")?.lowercase(),
		imdb = imdb?.takeIf(imdbId::matches) ?: (data["external_ids"] as? JsonObject)?.text("imdb_id")?.takeIf(imdbId::matches),
		title = data.text(if (series) "name" else "title") ?: title,
		year = year ?: data.text(if (series) "first_air_date" else "release_date")?.take(4)?.toIntOrNull(),
		poster = data.text("poster_path")?.takeIf(imagePath::matches),
		backdrop = data.text("backdrop_path")?.takeIf(imagePath::matches),
		overview = data.text("overview"),
		trailer = trailers.firstOrNull(),
		otherTrailers = trailers.drop(1).take(2),
		length = data.number(if (series) "number_of_episodes" else "runtime"),
		genres = (data["genres"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("name") }.take(3),
	)
}

/** Movies and series from a TMDB search, best match first. Other kinds of results are left out. */
internal fun parseSearch(body: String): List<Recommendation> =
	(Json.parseToJsonElement(body).jsonObject["results"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull {
		val series = when (it.text("media_type")) {
			"movie" -> false
			"tv" -> true
			else -> return@mapNotNull null
		}
		Recommendation(
			series = series,
			tmdb = it.number("id") ?: return@mapNotNull null,
			title = it.text(if (series) "name" else "title") ?: return@mapNotNull null,
			year = it.text(if (series) "first_air_date" else "release_date")?.take(4)?.toIntOrNull(),
			poster = it.text("poster_path")?.takeIf(imagePath::matches),
			backdrop = it.text("backdrop_path")?.takeIf(imagePath::matches),
			overview = it.text("overview"),
			language = it.text("original_language")?.lowercase(),
		).takeIf { _ -> it.text("adult") != "true" }
	}

/** Combine pages of results into one row. Titles without a poster are usually obscure, so they come last. */
internal fun outsideLibrary(pages: List<List<Recommendation>>, library: LibraryIndex) = pages.flatten()
	.distinctBy { it.identity }
	.filter { library.find(it) == null }
	.sortedBy { it.poster == null }
	.take(20)

internal class LibraryIndex {
	private val ids = HashMap<String, UUID>()

	private val watched = mutableSetOf<UUID>()

	fun played(item: Recommendation) = find(item) in watched

	fun add(series: Boolean, item: UUID, providers: Map<String, String?>, played: Boolean = false) {
		if (played) watched.add(item)
		for ((provider, value) in providers) {
			if (value.isNullOrBlank()) continue
			val name = provider.lowercase()
			if (name == "tmdb" || name == "imdb" || (series && name == "tvdb")) {
				ids["$series:$name:$value"] = item
			}
		}
	}

	fun find(item: Recommendation): UUID? = with(item) {
		ids["$series:tmdb:$tmdb"] ?: imdb?.let { ids["$series:imdb:$it"] }
			?: tvdb?.takeIf { series }?.let { ids["true:tvdb:$it"] }
	}
}

internal data class Match(val id: UUID?)
internal fun LibraryIndex?.match(item: Recommendation) = this?.let { Match(it.find(item)) }

@Serializable
internal data class RecommendationCache(val time: Long, val items: List<Recommendation>) {
	fun fresh(now: Long) = now - time in 0 until 12 * 60 * 60 * 1000L
}

internal fun cacheName(server: UUID, user: UUID, revision: String) = "recommendations-$server-$user-$revision.json"
