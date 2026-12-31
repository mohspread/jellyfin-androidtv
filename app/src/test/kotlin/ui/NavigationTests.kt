package org.jellyfin.androidtv.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import org.jellyfin.androidtv.data.repository.youtubeId
import org.jellyfin.androidtv.data.service.BackgroundSelection
import org.jellyfin.androidtv.preference.constant.WatchedIndicatorBehavior.*
import org.jellyfin.androidtv.ui.itemhandling.BaseRowType
import org.jellyfin.androidtv.ui.presentation.*
import org.jellyfin.androidtv.util.sdk.TrailerUtils
import org.jellyfin.sdk.model.api.BaseItemKind.*
import org.jellyfin.sdk.model.api.MediaType

class NavigationTests : FunSpec({
	test("embed only exact YouTube ids on trusted hosts") {
		val id = "aB1234567-_"
		for (url in listOf("https://youtu.be/$id", "https://www.youtube.com/watch?v=$id&t=30", "https://youtube.com/embed/$id"))
			TrailerUtils.videoId(url) shouldBe id
		TrailerUtils.videoId("https://notyoutube.com/watch?v=$id") shouldBe null
		for (bad in listOf("1234567890", "12345678901'", "1234567890/", "$id\n")) bad.matches(youtubeId) shouldBe false
	}

	test("player errors including blocked embeds fall back") {
		trailerState(null) shouldBe TrailerState.LOADING
		trailerState(0) shouldBe TrailerState.LOADING
		trailerState(-1) shouldBe TrailerState.READY
		for (code in listOf(2, 5, 100, 101, 150, 153, 999)) trailerState(code) shouldBe TrailerState.ERROR
	}

	test("new focus and clear cancel deferred and in-flight work") {
		coroutineScope {
			val selection = BackgroundSelection(this)
			val events = mutableListOf<String>()
			selection.replace(300) { events.add("old") }
			yield()
			events.isEmpty() shouldBe true
			val started = CompletableDeferred<Unit>()
			selection.replace(1) {
				started.complete(Unit)
				awaitCancellation()
			}
			started.await()
			selection.clear()
			selection.replace(300) { events.add("cleared") }
			selection.clear()
			selection.replace(0) { events.add("latest") }
			yield()
			events shouldBe listOf("latest")
		}
	}

	test("native cards are limited to common library rows") {
		for (kind in listOf(MOVIE, SERIES, SEASON, EPISODE, VIDEO, COLLECTION_FOLDER, USER_VIEW, BOX_SET))
			nativeCard(BaseRowType.BaseItem, kind) shouldBe true
		for (kind in listOf(AUDIO, MUSIC_ALBUM, PERSON, LIVE_TV_PROGRAM, null))
			nativeCard(BaseRowType.BaseItem, kind) shouldBe false
		for (row in BaseRowType.entries.filter { it != BaseRowType.BaseItem }) nativeCard(row, MOVIE) shouldBe false
	}

	test("watch preferences, watched precedence and clamped video and book progress") {
		watchBadge(NEVER, true, true, 3) shouldBe null
		watchBadge(EPISODES_ONLY, false, true, 3) shouldBe null
		watchBadge(EPISODES_ONLY, true, true, 3) shouldBe WatchBadge.Watched
		watchBadge(HIDE_UNWATCHED, false, false, 3) shouldBe null
		watchBadge(HIDE_UNWATCHED, false, true, 3) shouldBe WatchBadge.Watched
		watchBadge(ALWAYS, false, false, 3) shouldBe WatchBadge.Count(3)
		watchBadge(ALWAYS, false, false, 0) shouldBe null
		cardProgress(MediaType.AUDIO, 30f) shouldBe null
		cardProgress(MediaType.BOOK, -10f) shouldBe 0f
		cardProgress(MediaType.VIDEO, 25f) shouldBe .25f
		cardProgress(MediaType.VIDEO, 120f) shouldBe 1f
		cardProgress(MediaType.VIDEO, null) shouldBe null
	}
})
