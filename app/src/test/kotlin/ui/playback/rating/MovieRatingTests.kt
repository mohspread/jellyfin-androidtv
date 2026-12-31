package org.jellyfin.androidtv.ui.playback.rating

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.sdk.model.api.BaseItemKind

class MovieRatingTests : FunSpec({
	val movie = BaseItemKind.MOVIE

	test("completion qualifies even without a known duration") {
		shouldRateMovie(true, movie, true, 0, 0) shouldBe true
	}

	test("early exit requires at least 90 percent of a positive duration") {
		shouldRateMovie(true, movie, false, 89, 100) shouldBe false
		shouldRateMovie(true, movie, false, 90, 100) shouldBe true
		shouldRateMovie(true, movie, false, 90, 101) shouldBe false
		shouldRateMovie(true, movie, false, 91, 101) shouldBe true
		shouldRateMovie(true, movie, false, 100, 0) shouldBe false
		shouldRateMovie(true, movie, false, 100, -1) shouldBe false
	}

	test("disabled setting excludes completion and deliberate exit") {
		shouldRateMovie(false, movie, true, 100, 100) shouldBe false
		shouldRateMovie(false, movie, false, 100, 100) shouldBe false
	}

	for (type in BaseItemKind.entries.filterNot { it == movie }) {
		test("exclude $type on completion and deliberate exit") {
			shouldRateMovie(true, type, true, 100, 100) shouldBe false
			shouldRateMovie(true, type, false, 100, 100) shouldBe false
		}
	}
})
