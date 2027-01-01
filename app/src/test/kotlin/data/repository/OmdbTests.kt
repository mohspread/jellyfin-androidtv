package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

class OmdbTests : FunSpec({
	fun parse(imdb: String, rt: String) = omdbResponse(200, """{"Response":"True","imdbRating":"$imdb",
		"Ratings":[{"Source":"Other","Value":"50%"},{"Source":"Rotten Tomatoes","Value":"$rt"}]}""").ratings

	test("scores are independent and must match the entire value") {
		parse("8.1", "87%") shouldBe Ratings("8.1", "87%")
		parse("0.1", "0%") shouldBe Ratings("0.1", "0%")
		parse("10", "100%") shouldBe Ratings("10", "100%")
		parse("N/A", "87%") shouldBe Ratings(null, "87%")
		parse("10.0", "N/A") shouldBe Ratings("10.0")
		for (value in listOf("N/A", "0.0", "-1", "10.1", "NaN", "1e0", "8.1x")) parse(value, "101%") shouldBe Ratings()
		for (value in listOf("87", "8.1%", "-1%", "99%%")) parse("0", value) shouldBe Ratings()
		omdbResponse(200, """{"Response":"True","imdbRating":"8.1"}""").ratings shouldBe Ratings("8.1")
	}

	test("cache definitive misses only and stop on key or quota failures") {
		fun failure(error: String) = omdbResponse(200, """{"Response":"False","Error":"$error"}""")
		failure("Movie not found!") shouldBe OmdbResult(Ratings())
		failure("Server error") shouldBe OmdbResult()
		failure("Invalid API key!") shouldBe OmdbResult(stop = true)
		failure("Request limit reached!") shouldBe OmdbResult(stop = true)
		for (code in listOf(401, 429)) omdbResponse(code, "") shouldBe OmdbResult(stop = true)
		for (code in listOf(200, 302, 500)) omdbResponse(code, "{") shouldBe OmdbResult()
	}

	test("old recommendations load and TMDB fills absent IDs without replacing Trakt IDs") {
		val old = Json.decodeFromString<RecommendationCache>("""{"time":1,"items":[{"series":true,"tmdb":42,"title":"Old"}]}""")
		val item = old.items.single()
		item.imdb shouldBe null
		val body = """{"external_ids":{"imdb_id":"tt123"}}"""
		item.enrich(body).imdb shouldBe "tt123"
		item.copy(imdb = "tt456").enrich(body).imdb shouldBe "tt456"
		item.enrich("{}").imdb shouldBe null
	}

	test("seven days including empty results") {
		val entry = CachedRatings(1, Ratings())
		entry.fresh(0) shouldBe false
		entry.fresh(604800000L) shouldBe true
		entry.fresh(604800001L) shouldBe false
		Json.decodeFromString<CachedRatings>(Json.encodeToString(entry)) shouldBe entry
	}

	test("fixed HTTPS origin with encoded parameters and no redirects") {
		val service = Omdb()
		val url = service.request("//other.invalid/?a=1", "dummy&b=2").url
		url.scheme shouldBe "https"
		url.host shouldBe "www.omdbapi.com"
		url.queryParameterNames shouldBe setOf("i", "apikey")
		service.client.followRedirects shouldBe false
		service.client.followSslRedirects shouldBe false
	}

	test("skip absent IDs and blank keys, deduplicate, cache misses and retry failures") {
		val dir = createTempDirectory().toFile()
		try {
			val service = Omdb()
			val calls = AtomicInteger()
			suspend fun batch(key: String) = service.load(dir, listOf("", "invalid", "tt1", "tt1", "tt2"), key) { id, _ ->
				calls.incrementAndGet()
				if (id == "tt1") OmdbResult(Ratings()) else OmdbResult()
			}.toList()
			batch("") shouldBe emptyList()
			repeat(2) { batch("dummy") shouldBe listOf("tt1" to Ratings()) }
			calls.get() shouldBe 3
		} finally {
			dir.deleteRecursively()
		}
	}

	test("row and details share successful lookups and clearing the key hides cached scores") {
		val dir = createTempDirectory().toFile()
		try {
			val service = Omdb()
			val calls = AtomicInteger()
			suspend fun load(key: String) = service.load(dir, listOf("tt42"), key) { _, _ ->
				calls.incrementAndGet()
				delay(20)
				OmdbResult(Ratings("8.1"))
			}.toList()
			coroutineScope {
				val row = async { load("dummy") }
				load("dummy") shouldBe listOf("tt42" to Ratings("8.1"))
				row.await() shouldBe listOf("tt42" to Ratings("8.1"))
			}
			load("") shouldBe emptyList()
			calls.get() shouldBe 1
		} finally {
			dir.deleteRecursively()
		}
	}

	test("at most three concurrent requests and no queued work after a quota failure") {
		val dir = createTempDirectory().toFile()
		try {
			val calls = AtomicInteger()
			Omdb().load(dir, (1..20).map { "tt$it" }, "dummy") { _, _ ->
				calls.incrementAndGet()
				delay(30)
				OmdbResult(stop = true)
			}.toList()
			(calls.get() in 1..3) shouldBe true
		} finally {
			dir.deleteRecursively()
		}
	}
})
