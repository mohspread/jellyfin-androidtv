package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.jellyfin.androidtv.R
import java.io.IOException

class SonarrTests : FunSpec({
	val base = requireNotNull(radarrAddress("https://example.org:8989/sonarr"))
	val key = "secret-test-value"
	val series = """{"tvdbId":12,"tmdbId":34,"title":"Test","languageProfileId":1}"""

	for ((choice, monitor) in listOf(SeasonChoice.ALL to "all", SeasonChoice.FIRST to "firstSeason", SeasonChoice.LAST to "lastSeason")) {
		test("TVDB lookup and one search POST for $monitor") {
			val calls = mutableListOf<Request>()
			val client = Radarr(base, key) {
				calls.add(it)
				200 to when (calls.size) {
					1 -> "[]"
					2 -> """[{"tvdbId":99},$series]"""
					3 -> """{"version":"4.0.0"}"""
					else -> series
				}
			}
			client.addSeries(34, 12, 7, "/tv", choice) shouldBe R.string.radarr_added
			calls.map { it.method } shouldBe listOf("GET", "GET", "GET", "POST")
			calls.map { it.url.encodedPath } shouldBe listOf("series", "series/lookup", "system/status", "series").map { "/sonarr/api/v3/$it" }
			calls.first().url.queryParameter("tvdbId") shouldBe "12"
			calls[1].url.queryParameter("term") shouldBe "tvdb:12"
			calls.all { it.header("X-Api-Key") == key && key !in it.url.toString() } shouldBe true
			val body = requireNotNull(calls.last().body)
			body.isOneShot() shouldBe true
			val buffer = Buffer()
			body.writeTo(buffer)
			Json.parseToJsonElement(buffer.readUtf8()) shouldBe Json.parseToJsonElement("""
				{"tvdbId":12,"tmdbId":34,"title":"Test","qualityProfileId":7,"rootFolderPath":"/tv",
				"monitored":true,"seasonFolder":true,"addOptions":{"monitor":"$monitor","searchForMissingEpisodes":true}}
			""")
		}
	}

	test("TMDB fallback checks resolved TVDB id and selects a valid v3 language profile") {
		val calls = mutableListOf<Request>()
		val client = Radarr(base, key) {
			calls.add(it)
			200 to when (calls.size) {
				1 -> """[{"tmdbId":35,"tvdbId":98},$series]"""
				2 -> "[]"
				3 -> """{"version":"3.0.10"}"""
				4 -> """[{"id":8}]"""
				else -> series
			}
		}
		client.addSeries(34, null, 7, "/tv", SeasonChoice.FIRST) shouldBe R.string.radarr_added
		calls.first().url.queryParameter("term") shouldBe "tmdb:34"
		calls[1].url.queryParameter("tvdbId") shouldBe "12"
		calls[3].url.encodedPath shouldBe "/sonarr/api/v3/languageprofile"
		val buffer = Buffer()
		requireNotNull(calls.last().body).writeTo(buffer)
		Json.parseToJsonElement(buffer.readUtf8()).jsonObject["languageProfileId"] shouldBe JsonPrimitive(8)
	}

	test("ambiguous or conflicting ids never cause a POST") {
		for (tvdb in listOf(null, 12)) {
			for (result in listOf("[]", "[$series,$series]", """[{"tmdbId":35,"tvdbId":12}]""", """[{"tmdbId":34}]""")) {
				val calls = mutableListOf<Request>()
				val client = Radarr(base, key) {
					calls.add(it)
					200 to if (it.url.encodedPath.endsWith("lookup")) result else "[]"
				}
				radarrResult { client.addSeries(34, tvdb, 7, "/tv", SeasonChoice.ALL) } shouldBe R.string.sonarr_missing
				calls.all { it.method == "GET" } shouldBe true
			}
		}
	}

	test("existing series short circuits both lookup paths") {
		for (tvdb in listOf(null, 12)) {
			var count = 0
			val client = Radarr(base, key) { count++; 200 to "[$series]" }
			client.addSeries(34, tvdb, 7, "/tv", SeasonChoice.LAST) shouldBe R.string.radarr_exists
			count shouldBe if (tvdb == null) 2 else 1
		}
	}

	test("POST errors expose only fixed messages and verify both ids") {
		for ((response, expected) in listOf(
			(201 to """{"tvdbId":13,"tmdbId":34}""") to R.string.radarr_rejected,
			(201 to """{"tvdbId":12,"tmdbId":35}""") to R.string.radarr_rejected,
			(409 to "SeriesExistsValidator $key") to R.string.radarr_exists,
			(401 to key) to R.string.radarr_auth,
			(500 to key) to R.string.radarr_rejected,
			null to R.string.radarr_unreachable,
		)) {
			var calls = 0
			val client = Radarr(base, key) {
				when (++calls) {
					1 -> 200 to "[]"
					2 -> 200 to "[$series]"
					3 -> 200 to """{"version":"4.0"}"""
					else -> response ?: throw IOException(key)
				}
			}
			radarrResult { client.addSeries(34, 12, 7, "/tv", SeasonChoice.ALL) } shouldBe expected
			calls shouldBe 4
		}
	}
})
