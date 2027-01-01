package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID

class RecommendationTests : FunSpec({
	val movie = Recommendation(false, 1, "Film", 2024, "tt1", 42)
	val show = movie.copy(series = true)

	test("keep other trailers, official ones first") {
		fun video(key: String, type: String, official: Boolean) = """{"site":"YouTube","key":"$key","type":"$type","official":$official}"""
		val videos = listOf(video("teaser00000", "Teaser", true), video("plain000000", "Trailer", false), video("official000", "Trailer", true),
			video("clip0000000", "Clip", true), video("plain111111", "Trailer", false))
		movie.enrich("""{"videos":{"results":$videos}}""").run {
			trailer shouldBe "official000"
			otherTrailers shouldBe listOf("plain000000", "plain111111")
		}
		movie.enrich("{}").run { trailer to otherTrailers } shouldBe (null to emptyList<String>())
	}

	test("search finds movies and series, not people, adult titles or broken entries") {
		val found = parseSearch("""{"results":[
			{"id":1,"media_type":"movie","title":"Heat","release_date":"1995-12-15","poster_path":"/a.jpg","original_language":"EN","overview":"Text"},
			{"id":1,"media_type":"tv","name":"Heat","first_air_date":"","poster_path":"/../a.jpg"},
			{"id":2,"media_type":"person","name":"Heat"},{"id":3,"media_type":"movie","title":"X","adult":true},
			{"media_type":"movie","title":"No id"},{"id":4,"media_type":"movie","title":""},null]}""")
		found shouldBe listOf(
			Recommendation(false, 1, "Heat", 1995, poster = "/a.jpg", overview = "Text", language = "en"),
			Recommendation(true, 1, "Heat"),
		)
		parseSearch("{}") shouldBe emptyList()
		searchResponse("key", 200) { "broken" } shouldBe ResultList(problem = Problem.FAILURE)
		searchResponse("key", 401) { error("unexpected read") } shouldBe ResultList(problem = Problem.KEY)
	}

	test("the search row leaves out owned titles and repeats, and ends with titles without a poster") {
		val library = LibraryIndex().apply {
			add(false, UUID.randomUUID(), mapOf("Tmdb" to "1"))
			add(false, UUID.randomUUID(), mapOf("Imdb" to "tt2"))
		}
		fun title(id: Int, series: Boolean = false, poster: String? = "/a.jpg", imdb: String? = null) =
			Recommendation(series, id, "Title", poster = poster, imdb = imdb)
		val first = listOf(title(1), title(1, series = true), title(5, poster = null), title(2))
		outsideLibrary(listOf(first, listOf(title(2), title(3))), library) shouldBe
			listOf(title(1, series = true), title(2), title(3), title(5, poster = null))
		// Details reveal the IMDb id, which the library may have instead of the TMDB id.
		outsideLibrary(listOf(listOf(title(2, imdb = "tt2"))), library) shouldBe emptyList()
		outsideLibrary(listOf((10..50).map(::title)), library).size shouldBe 20
	}

	test("read length and genres from TMDB") {
		val list = """"genres":[{"id":1,"name":"Crime"},{"id":2},{"name":"Drama"},{"name":"War"},{"name":"Extra"}]"""
		movie.enrich("""{"runtime":112,$list}""").facts shouldBe "2024  ·  1h 52m  ·  Crime, Drama, War"
		movie.enrich("""{"runtime":120}""").facts shouldBe "2024  ·  2h"
		movie.enrich("""{"runtime":45}""").facts shouldBe "2024  ·  45m"
		show.enrich("""{"number_of_episodes":30,"runtime":5}""").facts shouldBe "2024  ·  30 episodes"
		movie.enrich("""{"runtime":0,"genres":null}""").run {
			facts shouldBe "2024"
			genres shouldBe emptyList<String>()
		}
		movie.genres shouldBe null
	}

	test("label titles as movie or series, with or without a year") {
		movie.kind shouldBe "Movie · 2024"
		show.kind shouldBe "Series · 2024"
		show.copy(year = null).kind shouldBe "Series"
	}

	test("parse optional and unknown Trakt fields, dropping missing ids") {
		val body = """[null,{},{"ids":null},{"ids":{"tmdb":null}},
			{"title":null,"year":null,"ids":{"tmdb":1,"slug":"x","imdb":null},"extra":true}]"""
		parseTrakt(true, 200, body).items shouldBe listOf(Recommendation(true, 1))
		parseTrakt(false, 200, "[]") shouldBe ResultList()
		for (body in listOf(null, "", " ", " null ")) {
			parseTrakt(false, 200, body).problem shouldBe Problem.LINK
		}
		parseTrakt(false, 204, "[]").problem shouldBe Problem.LINK
		parseTrakt(false, 404, null).problem shouldBe Problem.PLUGIN
		for (bad in listOf("[", "{}", "garbage")) parseTrakt(false, 200, bad).problem shouldBe Problem.FAILURE
	}

	test("alternate, keep separate id spaces, deduplicate and cap even when one list fails") {
		val movies = (1..30).map { movie.copy(tmdb = it) }
		val result = interleave(listOf(movie) + movies, listOf(show, show))
		result.size shouldBe 20
		result.take(3) shouldBe listOf(movie, show, movies[1])
		interleave(parseTrakt(false, 500, null).items, listOf(show)) shouldBe listOf(show)
	}

	test("unknown differs from a negative match, provider names are case insensitive and type matters") {
		val index = LibraryIndex()
		val first = UUID.randomUUID()
		val second = UUID.randomUUID()
		val third = UUID.randomUUID()
		null.match(movie) shouldBe null
		index.match(movie) shouldBe Match(null)
		index.add(false, first, mapOf("Tmdb" to "1", "Tvdb" to "42"))
		index.match(show) shouldBe Match(null)
		index.find(movie.copy(tmdb = 2)) shouldBe null
		index.add(true, second, mapOf("IMDB" to "tt1"))
		index.add(true, third, mapOf("TVdb" to "42"))
		index.find(show) shouldBe second
		index.find(show.copy(imdb = null)) shouldBe third
		index.add(true, first, mapOf("TMDB" to "1"))
		index.find(show) shouldBe first
	}

	test("only valid YouTube ids qualify, official trailers win over trailers and teasers") {
		fun video(type: String, id: String, official: Boolean = false, site: String = "YouTube") =
			"""{"site":"$site","type":"$type","key":"$id","official":$official}"""
		fun choose(vararg videos: String) = movie.enrich("""{"videos":{"results":[${videos.joinToString()}]}}""").trailer
		val teaser = video("Teaser", "abc_123-xyz", true)
		val trailer = video("Trailer", "01234567890")
		choose(teaser, trailer, video("Trailer", "ABCDEFGHIJK", true)) shouldBe "ABCDEFGHIJK"
		choose(teaser, trailer) shouldBe "01234567890"
		choose(teaser, video("Trailer", "ABCDEFGHIJK", true, "Vimeo")) shouldBe "abc_123-xyz"
		for (bad in listOf("short", "123456789012", "1234567890&", "1234567890/")) choose(video("Trailer", bad)) shouldBe null
	}

	test("cache boundary, serialization and isolation by server, user and key revision") {
		val server = UUID.randomUUID()
		val user = UUID.randomUUID()
		val name = cacheName(server, user, "v1")
		(name == cacheName(user, user, "v1")) shouldBe false
		(name == cacheName(server, server, "v1")) shouldBe false
		(name == cacheName(server, user, "v2")) shouldBe false
		val cache = RecommendationCache(10, listOf(movie, show))
		Json.decodeFromString<RecommendationCache>(Json.encodeToString(cache)) shouldBe cache
		cache.fresh(9) shouldBe false
		cache.fresh(10 + 43_200_000L - 1) shouldBe true
		cache.fresh(10 + 43_200_000L) shouldBe false
	}

	test("transport and parsing errors cannot expose the credential") {
		val secret = UUID.randomUUID().toString()
		val failure = safeMetadata { throw IOException("url?api_key=$secret") }
		failure shouldBe ResultList(problem = Problem.FAILURE)
		safeMetadata { ResultList(listOf(movie.enrich("invalid $secret"))) } shouldBe failure
		failure.toString().contains(secret) shouldBe false
	}

	test("401 and 429 ignore response bodies and stop queued metadata requests") {
		val secret = UUID.randomUUID().toString()
		for ((code, expected) in listOf(401 to Problem.KEY, 429 to Problem.LIMITED)) {
			val requests = AtomicInteger()
			val result = Tmdb().enrichAll((1..20).map { movie.copy(tmdb = it) }) {
				requests.incrementAndGet()
				delay(10)
				metadataResponse(it, secret, code) { error("unexpected read") }
			}
			result.problem shouldBe expected
			(requests.get() in 1..4) shouldBe true
			result.toString().contains(secret) shouldBe false
		}
		metadataResponse(movie, secret, 200) { """{"overview":"$secret"}""" }.problem shouldBe Problem.FAILURE
	}

	test("metadata fan-out is bounded and preserves Trakt order on partial failure") {
		val active = AtomicInteger()
		val max = AtomicInteger()
		val items = (1..20).map { movie.copy(tmdb = it) }
		val result = Tmdb().enrichAll(items) { item ->
			max.accumulateAndGet(active.incrementAndGet(), ::maxOf)
			delay(5)
			active.decrementAndGet()
			if (item.tmdb == 4) throw IOException()
			ResultList(listOf(item.copy(overview = "ok")))
		}
		(max.get() in 1..4) shouldBe true
		result.items.map { it.tmdb } shouldBe items.map { it.tmdb }
		result.items.count { it.overview != null } shouldBe 19
	}

	test("a title missing from TMDB is kept without failing the whole refresh") {
		val item = Recommendation(series = false, tmdb = 1, title = "Movie")
		metadataResponse(item, "secret", 404) { error("body should not be read") } shouldBe ResultList(listOf(item))
	}
})
