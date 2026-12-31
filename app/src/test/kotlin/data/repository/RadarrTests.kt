package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import okhttp3.Request
import okio.Buffer
import org.jellyfin.androidtv.R
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import com.sun.net.httpserver.HttpServer

class RadarrTests : FunSpec({
	val address = "http://192.168.1.10:7878/radarr"
	val base = requireNotNull(radarrAddress(address))
	val secret = "never-print-this-value"
	val movie = """{"tmdbId":42,"title":"Example","qualityProfileId":5}"""

	test("validate a server and preserve its base path") {
		radarrAddress(" $address/ ") shouldBe base
		radarrAddress("https://example.org")?.host shouldBe "example.org"
		for (bad in listOf("", "example.org", "ftp://host", "https:///path", "http://@host",
			"http://user:pass@host", "http://host:65536", "$address?", "$address#frag", "$address?key=1",
			"http://host\\@other", "http://host:bad")) radarrAddress(bad) shouldBe null
	}

	test("connection test loads both pickers with the secret only in the header") {
		val calls = mutableListOf<Request>()
		val api = Radarr(base, secret) {
			calls.add(it)
			200 to when (calls.size) {
				1 -> "{}"
				2 -> """[{"id":7,"name":"HD"}]"""
				else -> """[{"path":"/media"}]"""
			}
		}
		api.test() shouldBe RadarrChoices(mapOf(7 to "HD"), listOf("/media"))
		calls.map { it.url.toString() } shouldBe listOf("system/status", "qualityprofile", "rootfolder").map { "$address/api/v3/$it" }
		for (request in calls) {
			request.method shouldBe "GET"
			request.headers.names() shouldBe setOf("X-Api-Key")
			(request.header("X-Api-Key") == secret) shouldBe true
		}
	}

	test("verify the lookup and post exactly once with search enabled") {
		val calls = mutableListOf<Request>()
		val api = Radarr(base, secret) {
			calls.add(it)
			if (calls.size == 1) 200 to "[]" else 201 to movie
		}
		api.add(42, 7, "/media") shouldBe R.string.radarr_added
		calls.map { it.method } shouldBe listOf("GET", "GET", "POST")
		calls.map { it.url.toString() } shouldBe listOf("movie?tmdbId=42", "movie/lookup/tmdb?tmdbId=42", "movie").map { "$address/api/v3/$it" }
		val body = requireNotNull(calls.last().body)
		body.isOneShot() shouldBe true
		val buffer = Buffer()
		body.writeTo(buffer)
		Json.parseToJsonElement(buffer.readUtf8()) shouldBe Json.parseToJsonElement("""
			{"title":"Example","tmdbId":42,"qualityProfileId":7,"rootFolderPath":"/media",
			 "monitored":true,"minimumAvailability":"released","addOptions":{"searchForMovie":true}}
		""")
	}

	test("already present and lookup mismatch stop before POST") {
		for ((first, expected) in listOf("[$movie]" to R.string.radarr_exists, "[]" to R.string.radarr_rejected)) {
			var calls = 0
			val api = Radarr(base, secret) {
				calls++
				200 to if (calls == 1) first else """{"tmdbId":43}"""
			}
			radarrResult { api.add(42, 7, "/media") } shouldBe expected
			calls shouldBe if (first == "[]") 2 else 1
		}
	}

	test("POST requires matching success and maps failures without exposing body or exception") {
		for ((response, expected) in listOf(
			(200 to """{"tmdbId":43}""") to R.string.radarr_rejected,
			(204 to "") to R.string.radarr_rejected,
			(400 to "Movie already exists") to R.string.radarr_exists,
			(409 to "MovieExistsValidator") to R.string.radarr_exists,
			(401 to secret) to R.string.radarr_auth,
			(302 to movie) to R.string.radarr_rejected,
			(503 to secret) to R.string.radarr_rejected,
			(200 to secret) to R.string.radarr_rejected,
			null to R.string.radarr_unreachable,
		)) {
			var calls = 0
			val api = Radarr(base, secret) {
				when (++calls) {
					1 -> 200 to "[]"
					2 -> 200 to movie
					else -> response ?: throw IOException(secret)
				}
			}
			radarrResult { api.add(42, 7, "/media") } shouldBe expected
			calls shouldBe 3
		}
	}

	test("the real client refuses redirects and never retries a 503 POST") {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val posts = AtomicInteger()
		val redirects = AtomicInteger()
		server.createContext("/") { exchange ->
			exchange.use {
				it.requestBody.readBytes()
				val status = when {
					it.requestURI.path == "/redirected" -> {
						redirects.incrementAndGet()
						200
					}
					it.requestURI.path.endsWith("/system/status") -> {
						it.responseHeaders.add("Location", "/redirected")
						302
					}
					it.requestMethod == "POST" -> {
						posts.incrementAndGet()
						it.responseHeaders.add("Retry-After", "0")
						503
					}
					else -> 200
				}
				val body = if (it.requestURI.path.endsWith("/movie")) "[]" else movie
				val bytes = body.toByteArray()
				it.sendResponseHeaders(status, bytes.size.toLong())
				it.responseBody.write(bytes)
			}
		}
		server.start()
		try {
			val url = requireNotNull(radarrAddress("http://127.0.0.1:${server.address.port}"))
			val api = Radarr(url, secret)
			radarrResult { api.test(); R.string.radarr_connected } shouldBe R.string.radarr_rejected
			redirects.get() shouldBe 0
			radarrResult { api.add(42, 7, "/media") } shouldBe R.string.radarr_rejected
			posts.get() shouldBe 1
		} finally {
			server.stop(0)
		}
	}

	test("do not display a secret echoed by a server in a picker label") {
		val api = Radarr(base, secret) {
			if (it.url.encodedPath.endsWith("/status")) 200 to "{}"
			else 200 to """[{"id":1,"name":"$secret"}]"""
		}
		radarrResult { api.test(); R.string.radarr_connected } shouldBe R.string.radarr_rejected
	}
})
