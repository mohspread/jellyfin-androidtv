package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlin.io.path.createTempDirectory

class TasteTests : FunSpec({
	fun seed(id: Int, rating: Int = 10, series: Boolean = false) = Seed(series, id, "Title $id", rating, id.toString().padStart(3, '0'))
	fun related(id: Int, series: Boolean = false, votes: Int = 6000, language: String = "en") =
		Related(Recommendation(series, id, language = language), 7.0, votes, id % 40)

	test("seed weights, absolute strength and recency") {
		(1..10).map { seed(1, it).weight } shouldBe listOf(-.7,-.7,-.7,-.7,0.0,0.0,.15,.7,.85,1.0)
		strongest((1..35).map { seed(it) } + seed(99, 9)).map { it.id } shouldBe (35 downTo 6).toList()
	}

	test("negative evidence changes order without becoming a reason") {
		val entries = listOf(related(1), related(2))
		val lists = mapOf(seed(1) to entries, seed(2,9) to entries, seed(3,8) to entries,
			seed(4,1) to listOf(related(1), related(3)))
		val result = rank(lists, emptySet(), emptySet(), null)
		result.map { it.tmdb } shouldBe listOf(2,1)
		result.last().reasons shouldBe listOf("Title 1","Title 2")
	}

	test("exclude rated watched hidden played and excluded languages, retain unplayed library") {
		val library = LibraryIndex()
		for (i in 4..5) library.add(false, UUID.randomUUID(), mapOf("Tmdb" to "$i"), i == 4)
		val list = (1..5).map { related(it) } + related(6, language = "hi")
		rank(mapOf(seed(1) to list), setOf("false:1","false:2","false:3"), setOf("hi"), library).single().tmdb shouldBe 5
	}

	test("alternate types and reserve five lesser known slots even if only movies have them") {
		val lists = listOf(true,false).associate { series ->
			seed(1, series = series) to (1..30).map { related(it, series, if (!series && it > 20) 4999 else 5000) }
		}
		val items = rank(lists, emptySet(), emptySet(), null)
		items.map { it.series } shouldBe List(20) { it % 2 == 1 }
		items.count { it.tmdb > 20 } shouldBe 5
		rank(lists.entries.reversed().associate { it.toPair() }, emptySet(), emptySet(), null) shouldBe items
	}

	test("give another seed a turn after three") {
		val lists = mapOf(seed(1) to (1..6).map { related(it) }, seed(2,7) to listOf(related(12)))
		rank(lists, emptySet(), emptySet(), null)[3].tmdb shouldBe 12
	}

	test("profile pages and watched exclusions are refreshed while related lists are cached") {
		val directory = createTempDirectory().toFile()
		val record = Json.encodeToString(Credentials(UUID.randomUUID().toString(), "uri", "test-access", "test-refresh", 4102444800))
		var relatedCalls = 0
		var profileCalls = 0
		val account = TraktAccount({ record }, {}) { request ->
			when (request.url.encodedPath) {
				"/users/me/ratings/movies" -> {
					profileCalls++
					if (request.url.queryParameter("page") == "1")
						Reply(200, """[{"rated_at":"2026-01-01","rating":10,"movie":{"title":"One","ids":{"trakt":11,"tmdb":1}}}]""", 2)
					else Reply(200, """[{"rated_at":"2026-01-02","rating":5,"movie":{"title":"Two","ids":{"trakt":12,"tmdb":2}}}]""", 2)
				}
				"/sync/watched/movies" -> Reply(200, """[{"movie":{"ids":{"tmdb":3}}}]""")
				"/movies/11/related" -> {
					relatedCalls++
					request.url.queryParameter("limit") shouldBe "40"
					request.url.queryParameter("extended") shouldBe "full"
					Reply(200, (1..5).joinToString(",", "[", "]") {
						"""{"title":"Item $it","ids":{"tmdb":$it},"language":"en","votes":300,"rating":8.2}"""
					})
				}
				else -> Reply(200, "[]")
			}
		}
		try {
			repeat(2) {
				val items = Taste(account, directory).load(mutableSetOf("false:4"), emptySet(), null)
				items.single().tmdb shouldBe 5
				items.single().reasons shouldBe listOf("One")
			}
			relatedCalls shouldBe 1
			profileCalls shouldBe 4
		} finally {
			directory.deleteRecursively()
		}
	}

	fun account(failing: Set<String>) = TraktAccount(
		{ Json.encodeToString(Credentials("client-id", "uri", "access-token", "refresh-token", 4000000000)) }, {},
	) { request ->
		val path = request.url.encodedPath
		when {
			path == "/users/me/ratings/movies" -> Reply(200, (1..4).joinToString(",", "[", "]") {
				"""{"rating":10,"rated_at":"2026-12-0$it","movie":{"title":"Seed $it","ids":{"trakt":$it,"tmdb":$it}}}"""
			})
			path.endsWith("/related") -> {
				val id = path.split('/')[2]
				if (id in failing) Reply(404, "")
				else Reply(200, """[{"title":"Pick $id","rating":8,"votes":9000,"ids":{"trakt":10$id,"tmdb":10$id}}]""")
			}
			else -> Reply(200, "[]")
		}
	}
	suspend fun picks(failing: Set<String>): List<String> {
		val directory = java.nio.file.Files.createTempDirectory("taste").toFile()
		return try {
			Taste(account(failing), directory).load(mutableSetOf(), emptySet(), null).map { it.title }
		} finally {
			directory.deleteRecursively()
		}
	}

	test("one unavailable title does not block the other picks") {
		picks(setOf("2")).toSet() shouldBe setOf("Pick 1", "Pick 3", "Pick 4")
	}

	test("many failures keep the previous list") {
		runCatching { picks(setOf("1", "2")) }.isFailure shouldBe true
	}
})
