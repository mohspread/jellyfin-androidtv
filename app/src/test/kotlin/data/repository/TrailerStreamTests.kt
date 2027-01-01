package org.jellyfin.androidtv.data.repository

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jellyfin.androidtv.data.repository.TrailerSource.*
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class TrailerStreamTests : FunSpec({
	test("parse muxed and separate streams") {
		val video = """{"path":"/video","mimeType":"video/mp4","codec":"avc1","width":1280,"height":720}"""
		val audio = """{"path":"sound","mimeType":"audio/webm","codec":"opus"}"""
		fun body(sound: String) = """{"title":"Trailer","durationMs":4000,"video":$video,"audio":$sound,"extra":1}"""
		parseTrailer(body("null")).audio shouldBe null
		val stream = parseTrailer(body(audio))
		stream.audio?.codec shouldBe "opus"
		stream.video.height shouldBe 720
		stream.durationMs shouldBe 4000L
		for (invalid in listOf("{}", body("{}"), body("null").replace("720", "0"), body("null").replace("/video", ""))) {
			shouldThrow<IllegalArgumentException> { parseTrailer(invalid) }
		}
	}

	test("preserve server prefix and reject absolute, network, traversal and malformed references") {
		val base = "https://example.org:8920/jellyfin".toHttpUrl()
		for (path in listOf("stream?a=b", "/stream?a=b")) trailerUrl(base, path).toString() shouldBe "$base/stream?a=b"
		for (bad in listOf("", "/", "?a=b", "#fragment", "https://example.org:8920/video", "https://evil.test",
			"http:evil", "//evil.test", "///evil", "/\\evil", "%2f%2fevil", "/%5cevil", "../evil", "/%2e%2e/evil",
			"file:///video", "content://video", " javascript:bad", "//user@host", "//example.org:80/video")) {
			shouldThrow<Exception> { trailerUrl(base, bad) }
		}
	}

	test("even a direct foreign request or a redirect cannot send the token to a second origin") {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val hits = AtomicInteger()
		val foreign = "http://127.0.0.1:${other.address.port}/"
		other.createContext("/") { hits.incrementAndGet(); it.close() }
		server.createContext("/") {
			it.use { exchange ->
				exchange.responseHeaders.add("Location", foreign)
				exchange.sendResponseHeaders(if (exchange.requestHeaders.getFirst("Authorization").orEmpty().contains("Token=\"secret\"")) 302 else 401, -1)
			}
		}
		server.start()
		other.start()
		try {
			val base = "http://127.0.0.1:${server.address.port}".toHttpUrl()
			val http = trailerHttp(base, "secret")
			http.newCall(Request.Builder().url(base).build()).execute().use { it.code shouldBe 302 }
			shouldThrow<IOException> { http.newCall(Request.Builder().url(foreign).build()).execute().close() }
			hits.get() shouldBe 0
		} finally {
			server.stop(0)
			other.stop(0)
		}
	}

	test("authenticated SDK preserves server prefix, sends constraints and distinguishes 404 from other failures") {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val hits = AtomicInteger()
		server.createContext("/jf/TrailerStream/abcdefghijk") {
			it.use { exchange ->
				val query = exchange.requestURI.query.split("&").toSet()
				val valid = exchange.requestMethod == "GET" && query == setOf("maxHeight=1080", "codecs=h264,vp9") &&
					exchange.requestHeaders.getFirst("Authorization").orEmpty().contains("Token=\"secret\"")
				val status = if (!valid) 400 else if (hits.incrementAndGet() == 1) 404 else 500
				exchange.sendResponseHeaders(status, -1)
			}
		}
		server.start()
		try {
			val base = "http://127.0.0.1:${server.address.port}/jf".toHttpUrl()
			val factory = OkHttpFactory(trailerHttp(base, "secret"))
			val api = factory.create(
				base.toString(), "secret", ClientInfo("test", "1"), DeviceInfo("id", "TV"),
				HttpClientOptions(followRedirects = false), factory,
			)
			for (status in listOf(404, 500)) {
				shouldThrow<InvalidStatusException> { api.fetchTrailer("abcdefghijk", 1080, "h264,vp9") }.status shouldBe status
			}
			hits.get() shouldBe 2
		} finally {
			server.stop(0)
		}
	}

	test("ask the server for other copies, leaving out an unknown year") {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val queries = mutableListOf<String>()
		server.createContext("/jf/TrailerStream/search") {
			it.use { exchange ->
				queries += exchange.requestURI.query
				val body = """{"ids":["abcdefghijk","bad/id"],"extra":1}""".toByteArray()
				exchange.sendResponseHeaders(200, body.size.toLong())
				exchange.responseBody.write(body)
			}
		}
		server.start()
		try {
			val base = "http://127.0.0.1:${server.address.port}/jf".toHttpUrl()
			val factory = OkHttpFactory(trailerHttp(base, "secret"))
			val api = factory.create(
				base.toString(), "secret", ClientInfo("test", "1"), DeviceInfo("id", "TV"),
				HttpClientOptions(followRedirects = false), factory,
			)
			api.findTrailers(TrailerSearch("Fast & Furious", 2009, false)) shouldBe listOf("abcdefghijk")
			api.findTrailers(TrailerSearch("Heat", null, true))
			queries shouldBe listOf("name=Fast & Furious&year=2009&series=false", "name=Heat&series=true")
		} finally {
			server.stop(0)
		}
	}

	test("prefer local, skip missing plugin, and retain external fallback") {
		trailerOrder(true, true) shouldBe listOf(LOCAL, PLUGIN, YOUTUBE, NONE)
		trailerOrder(false, true) shouldBe listOf(PLUGIN, YOUTUBE, NONE)
		trailerOrder(true, false) shouldBe listOf(LOCAL, NONE)
	}

	test("try known copies, then search once, and stop when no other copy can help") {
		fun id(n: Int) = "$n".padStart(11, 'a')
		suspend fun run(known: Int, found: List<Int>, works: Int? = null, status: Int = 502, attempts: Int = 99): Pair<Boolean, List<Int>> {
			val played = mutableListOf<Int>()
			val result = playFirstCopy((1..known).map(::id), { played.size < attempts }, { played += 0; found.map(::id) + "bad" }) { copy ->
				val n = copy.trimStart('a').toInt()
				played += n
				if (n != works) throw InvalidStatusException(status)
				true
			}
			return result to played
		}
		run(3, listOf(8), works = 1) shouldBe (true to listOf(1))
		run(2, listOf(8), works = 2) shouldBe (true to listOf(1, 2))
		// At most three per list, without repeating a copy.
		run(5, listOf(2, 7, 7, 8, 9, 10)) shouldBe (false to listOf(1, 2, 3, 0, 7, 8, 9))
		run(1, listOf(1, 8), works = 8, status = 422) shouldBe (true to listOf(1, 0, 8))
		run(3, listOf(8), attempts = 2) shouldBe (false to listOf(1, 2))
		for (status in listOf(401, 404, 503, 504)) shouldThrow<InvalidStatusException> { run(3, listOf(8), status = status) }.status shouldBe status
	}
})
