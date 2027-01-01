package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.ui.playback.rating.shouldRateMark
import org.jellyfin.sdk.model.api.BaseItemKind
import java.util.UUID

class TraktSyncTests : FunSpec({
	test("history counts episodes for series and ratings count shows") {
		fun accepted(count: String, rating: Boolean = false) =
			syncAccepted(Reply(201, """{"added":{$count},"not_found":{"shows":[]}}"""), true, rating)
		accepted(""""episodes":5""") shouldBe true
		accepted(""""episodes":1""", true) shouldBe false
		accepted(""""shows":1""", true) shouldBe true
		accepted(""""shows":"1"""", true) shouldBe false
		interpretRating(201, """{"added":{"shows":1}}""") shouldBe RatingResult.SUCCESS
	}

	test("check response counts, errors and unmatched ids") {
		fun check(body: String) = syncAccepted(Reply(201, body), false, false)
		check("""{"existing":{"movies":1},"not_found":{}}""") shouldBe true
		check("""{"updated":{"movies":1},"not_found":{}}""") shouldBe true
		check("""{"added":{"movies":1},"not_found":{"movies":[{}]}}""") shouldBe false
		check("""{"added":{"movies":0},"not_found":{}}""") shouldBe false
		check("broken") shouldBe false
	}

	test("watched preflight prevents duplicate history writes") {
		val record = Json.encodeToString(Credentials(UUID.randomUUID().toString(), "uri", "test-access", "test-refresh", 4102444800))
		var calls = 0
		val account = TraktAccount({ record }, {}) {
			calls++
			it.method shouldBe "GET"
			Reply(200, """[{"movie":{"ids":{"tmdb":1}}}]""")
		}
		account.sync(Recommendation(false, 1)) shouldBe true
		calls shouldBe 1
	}

	test("optimistic hide rolls back failures and rejects double submission") {
		val state = OptimisticRemoval()
		state.save("movie") {
			state.removed.value shouldBe setOf("movie")
			state.save("movie") { error("duplicate") } shouldBe false
			false
		} shouldBe false
		state.removed.value shouldBe emptySet()
		runCatching { state.save("movie") { error("failure") } }
		state.removed.value shouldBe emptySet()
		state.save("movie") { true } shouldBe true
		state.removed.value shouldBe setOf("movie")
	}

	test("explicit successful movie and series marks only with prompts enabled") {
		for (type in listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE, BaseItemKind.AUDIO)) {
			shouldRateMark(true, type, true, true) shouldBe (type == BaseItemKind.MOVIE || type == BaseItemKind.SERIES)
			shouldRateMark(false, type, true, true) shouldBe false
			shouldRateMark(true, type, false, true) shouldBe false
			shouldRateMark(true, type, true, false) shouldBe false
		}
	}

	test("whole-series history and rating use show ids with distinct response counts") {
		val record = Json.encodeToString(Credentials(UUID.randomUUID().toString(), "uri", "test-access", "test-refresh", 4102444800))
		val requests = mutableListOf<String>()
		val account = TraktAccount({ record }, {}) { request ->
			requests.add(request.url.encodedPath)
			val buffer = okio.Buffer()
			request.body?.writeTo(buffer)
			when (request.url.encodedPath) {
				"/sync/watched/shows" -> Reply(200, "[]")
				"/sync/history" -> {
					buffer.readUtf8() shouldBe """{"shows":[{"ids":{"tmdb":42}}]}"""
					Reply(201, """{"added":{"episodes":4},"not_found":{"shows":[]}}""")
				}
				"/sync/ratings" -> {
					buffer.readUtf8() shouldBe """{"shows":[{"ids":{"tmdb":42},"rating":8}]}"""
					Reply(201, """{"added":{"shows":1},"not_found":{"shows":[]}}""")
				}
				else -> error("Unexpected request")
			}
		}
		val series = Recommendation(true, 42)
		account.sync(series) shouldBe true
		account.sync(series, 8) shouldBe true
		requests shouldBe listOf("/sync/watched/shows", "/sync/history", "/sync/ratings")
	}
})
