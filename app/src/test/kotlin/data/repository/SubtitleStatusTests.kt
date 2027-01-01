package org.jellyfin.androidtv.data.repository

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress

class SubtitleStatusTests : FunSpec({
	val address = requireNotNull(subtitleAddress("", "http://192.168.1.10:8096"))
	fun answer(state: String) = """{"version":1,"state":"$state","text":"Timing fixed"}"""

	test("video file names without their folders") {
		videoFileName("/media/Movies/The Bank Job (2008)/The Bank Job.mkv") shouldBe "The Bank Job.mkv"
		videoFileName("D:\\Shows\\Season 1\\Episode 2.mp4") shouldBe "Episode 2.mp4"
		videoFileName("\\\\nas\\share/mixed\\فيلم.mkv") shouldBe "فيلم.mkv"
		videoFileName("plain.mkv") shouldBe "plain.mkv"
		for (path in listOf(null, "", "  ", "/media/folder/", "https://example.org/video.mkv?api_key=x")) videoFileName(path) shouldBe null
	}

	test("the Jellyfin host is asked on the helper's port") {
		for ((server, expected) in listOf(
			"http://192.168.1.10:8096" to "http://192.168.1.10:8787/",
			"https://10.0.0.2/jellyfin" to "http://10.0.0.2:8787/",
			"http://172.16.0.1:8096" to "http://172.16.0.1:8787/",
			"http://172.31.255.1" to "http://172.31.255.1:8787/",
			"http://169.254.3.4:8096" to "http://169.254.3.4:8787/",
			"http://nas:8096" to "http://nas:8787/",
			"http://Media.local:8096" to "http://media.local:8787/",
			"http://box.lan" to "http://box.lan:8787/",
			"http://[fd12:3456::1]:8096" to "http://[fd12:3456::1]:8787/",
			"http://[fe80::1]:8096" to "http://[fe80::1]:8787/",
		)) subtitleAddress("", server)?.toString() shouldBe expected
	}

	test("public addresses are never asked") {
		for (server in listOf(
			null, "", "not an address", "https://jellyfin.example.com", "http://8.8.8.8:8096", "http://172.32.0.1",
			"http://172.15.0.1", "http://192.169.1.1", "http://100.64.0.1", "http://192.168.1.10.example.com",
			"http://134744072", "http://0x08080808", "http://nas.local.example.org", "http://[2001:db8::1]",
			"http://[fd::1]", "http://[::ffff:8.8.8.8]",
		)) subtitleAddress("", server) shouldBe null
	}

	test("a typed address replaces the server's, and must be at home too") {
		val public = "https://jellyfin.example.com"
		for ((typed, expected) in listOf(
			"192.168.1.20" to "http://192.168.1.20:8787/",
			" nas.local:9000 " to "http://nas.local:9000/",
			"http://10.0.0.5/helper/" to "http://10.0.0.5:8787/helper",
			"http://10.0.0.5:80" to "http://10.0.0.5/",
			"https://helper.lan:443" to "https://helper.lan/",
		)) subtitleAddress(typed, public)?.toString() shouldBe expected
		for (typed in listOf("example.com", "8.8.8.8:8787", "http://user:pass@192.168.1.2", "192.168.1.2?a=b", "ftp://nas", "nas:", "a b")) {
			subtitleAddress(typed, "http://192.168.1.10") shouldBe null
		}
	}

	test("every state, and nothing for an odd answer") {
		subtitleState(200, answer("ready")) shouldBe SubtitleState.READY
		subtitleState(200, answer("checking")) shouldBe SubtitleState.CHECKING
		subtitleState(200, answer("none")) shouldBe SubtitleState.NONE
		subtitleState(200, """{"version":1,"state":"ready"}""") shouldBe SubtitleState.READY
		for (code in listOf(201, 204, 302, 404, 500)) subtitleState(code, answer("ready")) shouldBe null
		for (body in listOf(
			"", "ready", "[]", "null", "{", "{}", answer("READY"), answer("unknown"),
			"""{"state":"ready"}""", """{"version":2,"state":"ready"}""", """{"version":"1","state":"ready"}""",
			"""{"version":1,"state":null}""", """{"version":1,"state":["ready"]}""", """{"version":{},"state":"ready"}""",
		)) subtitleState(200, body) shouldBe null
	}

	test("the name is encoded and no credential is sent") {
		val calls = mutableListOf<Request>()
		val status = SubtitleStatus({ calls.add(it); SubtitleState.READY })
		status.state(address, "A & B + #1?.mkv") shouldBe SubtitleState.READY
		val url = calls.single().url
		url.encodedPath shouldBe "/status"
		url.queryParameterNames shouldBe setOf("name")
		url.queryParameter("name") shouldBe "A & B + #1?.mkv"
		calls.single().method shouldBe "GET"
		calls.single().headers.size shouldBe 0
	}

	test("answers are remembered for a minute, missing ones too") {
		var time = 0L
		var calls = 0
		var next: SubtitleState? = SubtitleState.CHECKING
		val status = SubtitleStatus({ calls++; next }, { time })
		status.state(address, "a.mkv") shouldBe SubtitleState.CHECKING
		next = null
		time = 59_999
		status.state(address, "a.mkv") shouldBe SubtitleState.CHECKING
		calls shouldBe 1
		time = 60_000
		status.state(address, "a.mkv") shouldBe null
		next = SubtitleState.READY
		status.state(address, "a.mkv") shouldBe null
		status.state(address, "b.mkv") shouldBe SubtitleState.READY
		time = 120_000
		status.state(address, "a.mkv") shouldBe SubtitleState.READY
		calls shouldBe 4
	}

	test("a failure means no badge") {
		SubtitleStatus({ throw IOException() }).state(address, "a.mkv") shouldBe null
		SubtitleStatus({ error("odd") }).state(address, "a.mkv") shouldBe null
	}

	test("a cancelled question is not remembered") {
		var calls = 0
		val status = SubtitleStatus({ if (calls++ == 0) awaitCancellation() else SubtitleState.READY })
		coroutineScope {
			val first = launch { status.state(address, "a.mkv") }
			while (calls == 0) delay(5)
			first.cancelAndJoin()
		}
		status.state(address, "a.mkv") shouldBe SubtitleState.READY
	}

	test("the real client limits size and time and does not follow redirects") {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		var followed = false
		var headers = emptySet<String>()
		server.createContext("/status") { exchange ->
			headers = exchange.requestHeaders.keys.map { it.lowercase() }.toSet()
			val name = exchange.requestURI.query.removePrefix("name=")
			if (name == "slow") Thread.sleep(3000)
			if (name == "moved") exchange.responseHeaders.add("Location", "/elsewhere")
			val body = when (name) {
				"large" -> answer("ready") + " ".repeat(5000)
				else -> answer("ready")
			}.toByteArray()
			val code = when (name) {
				"moved" -> 302
				"unknown" -> 404
				else -> 200
			}
			// A length of zero sends the large answer in chunks, without saying its size first.
			exchange.sendResponseHeaders(code, if (name == "large") 0L else body.size.toLong())
			runCatching { exchange.responseBody.use { it.write(body) } }
		}
		server.createContext("/elsewhere") { exchange ->
			followed = true
			exchange.sendResponseHeaders(404, -1)
			exchange.close()
		}
		server.start()
		try {
			val local = HttpUrl.Builder().scheme("http").host("127.0.0.1").port(server.address.port).build()
			val status = SubtitleStatus()
			status.state(local, "good") shouldBe SubtitleState.READY
			headers shouldBe setOf("host", "connection", "accept-encoding", "user-agent")
			for (name in listOf("large", "moved", "unknown")) status.state(local, name) shouldBe null
			followed shouldBe false
			val start = System.nanoTime()
			status.state(local, "slow") shouldBe null
			((System.nanoTime() - start) / 1_000_000 < 2900) shouldBe true
		} finally {
			server.stop(0)
		}
		val closed = HttpUrl.Builder().scheme("http").host("127.0.0.1").port(server.address.port).build()
		SubtitleStatus().state(closed, "good") shouldBe null
	}
})
