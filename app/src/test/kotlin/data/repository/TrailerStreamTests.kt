package org.jellyfin.androidtv.data.repository

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jellyfin.androidtv.data.repository.TrailerSource.*
import org.jellyfin.sdk.api.client.HttpClientOptions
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
			api.fetchTrailer("abcdefghijk", 1080, "h264,vp9") shouldBe null
			shouldThrow<Exception> { api.fetchTrailer("abcdefghijk", 1080, "h264,vp9") }
			hits.get() shouldBe 2
		} finally {
			server.stop(0)
		}
	}

	test("prefer local, skip missing plugin, and retain external fallback") {
		trailerOrder(true, true) shouldBe listOf(LOCAL, PLUGIN, EMBED, EXTERNAL)
		trailerOrder(false, true) shouldBe listOf(PLUGIN, EMBED, EXTERNAL)
		trailerOrder(true, false) shouldBe listOf(LOCAL, EXTERNAL)
	}
})
