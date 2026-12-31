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
