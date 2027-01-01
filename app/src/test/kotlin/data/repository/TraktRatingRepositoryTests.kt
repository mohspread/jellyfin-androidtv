package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class TraktRatingRepositoryTests : FunSpec({
	val success = """{"added":{"movies":1,"episodes":0},"not_found":{"movies":[]}}"""

	test("only a successful HTTP response with movies added confirms a rating") {
		interpretRating(200, success) shouldBe RatingResult.SUCCESS
		interpretRating(201, """{"added":{"movies":2}}""") shouldBe RatingResult.SUCCESS
		interpretRating(500, success) shouldBe RatingResult.FAILURE
		interpretRating(404, null) shouldBe RatingResult.PLUGIN_MISSING
	}

	test("a series is saved unless the plugin reports it as not found") {
		// The plugin only returns movie and episode counts.
		val saved = """{"added":{"movies":0,"episodes":0},"deleted":null,"updated":null,"not_found":{"movies":[],"shows":[]}}"""
		interpretRating(200, saved, series = true) shouldBe RatingResult.SUCCESS
		interpretRating(200, saved) shouldBe RatingResult.FAILURE
		interpretRating(200, """{"added":{"movies":0},"not_found":{"shows":[{"title":"FROM"}]}}""", series = true) shouldBe RatingResult.FAILURE
		for (body in listOf("{}", "{broken", """{"added":null}""")) interpretRating(200, body, series = true) shouldBe RatingResult.FAILURE
		interpretRating(500, saved, series = true) shouldBe RatingResult.FAILURE
	}

	test("no content indicates no linked account or matching movie") {
		interpretRating(204, null) shouldBe RatingResult.ACCOUNT_NOT_LINKED
		for (body in listOf(null, "", "  ", " null ")) {
			interpretRating(200, body) shouldBe RatingResult.ACCOUNT_NOT_LINKED
		}
	}

	test("unmatched movies, missing counts and malformed responses fail") {
		for (body in listOf(
			"""{"added":{"movies":0},"not_found":{"movies":[{}]}}""",
			"""{"added":null}""",
			"""{"added":{"episodes":1}}""",
			"""{"added":{"movies":null}}""",
			"""{"added":{"movies":"1"}}""",
			"{}", "[]", "{broken",
		)) {
			interpretRating(200, body) shouldBe RatingResult.FAILURE
		}
	}
})
