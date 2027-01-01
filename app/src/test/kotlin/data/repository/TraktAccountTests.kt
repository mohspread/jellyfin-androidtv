package org.jellyfin.androidtv.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okio.Buffer
import java.util.UUID

class TraktAccountTests : FunSpec({
	fun fields(request: okhttp3.Request): JsonObject {
		val buffer = Buffer()
		request.body!!.writeTo(buffer)
		return Json.parseToJsonElement(buffer.readUtf8()).jsonObject
	}
	val client = UUID.randomUUID().toString()
	val initial = Json.encodeToString(Credentials(client, "uri", "old-access", "old-refresh", 0))

	test("one refresh rotates both credentials before concurrent callers resume") {
		var record: String? = initial
		var exchanges = 0
		val account = TraktAccount({ record }, { record = it }) { request ->
			request.url.scheme shouldBe "https"
			if (request.url.host == "auth.trakt.tv") {
				request.header("Authorization") shouldBe null
				request.url.encodedPath shouldBe "/oauth/token"
				val data = fields(request)
				data.keys shouldBe setOf("client_id", "refresh_token", "redirect_uri", "grant_type")
				data.string("grant_type") shouldBe "refresh_token"
				(data.string("client_id") == client) shouldBe true
				exchanges++
				delay(15)
				Reply(200, """{"access_token":"new-access","refresh_token":"new-refresh","created_at":2100000000,"expires_in":604800}""")
			} else {
				request.url.host shouldBe "api.trakt.tv"
				(request.header("trakt-api-key") == client) shouldBe true
				request.header("trakt-api-version") shouldBe "2"
				(request.header("Authorization") == "Bearer new-access") shouldBe true
				(Json.decodeFromString<Credentials>(record!!).refresh == "new-refresh") shouldBe true
				Reply(200, "[]", 2)
			}
		}
		coroutineScope { List(8) { async { account.pages("//example.invalid") } }.awaitAll() }
		exchanges shouldBe 1
		TraktHttp.client.followRedirects shouldBe false
		TraktHttp.client.followSslRedirects shouldBe false
	}

	test("temporary failure retains pair, invalid grant requires sign-in") {
		var record: String? = initial
		val account = TraktAccount({ record }, { record = it }) { Reply(503, "") }
		runCatching { account.api("test") }.isFailure shouldBe true
		(record == initial) shouldBe true
		val invalid = TraktAccount({ record }, { record = it }) { Reply(400, """{"error":"invalid_grant"}""") }
		runCatching { invalid.api("test") }.isFailure shouldBe true
		invalid.state() shouldBe LoginState.INVALID
	}

	test("a brief connection loss keeps waiting for the code") {
		var record: String? = null
		var polls = 0
		val account = TraktAccount({ record }, { record = it }) { request ->
			if (request.url.encodedPath == "/oauth/device/code")
				Reply(200, """{"device_code":"secret-device","user_code":"ABCD","verification_url":"https://auth.trakt.tv/activate","expires_in":30,"interval":1}""")
			else if (++polls == 1) throw java.io.IOException("offline")
			else Reply(200, """{"access_token":"a-token","refresh_token":"r-token","created_at":2100000000,"expires_in":604800}""")
		}
		account.connect(client, "uri") { _, _ -> } shouldBe LoginState.ON
		polls shouldBe 2
	}

	test("device status codes") {
		listOf(200,400,404,409,410,418,429).map { Reply(it, "").deviceState() } shouldBe
			listOf(LoginState.ON,null,LoginState.UNKNOWN,LoginState.USED,LoginState.EXPIRED,LoginState.DENIED,null)
		Reply(403, "application limit").deviceState() shouldBe LoginState.LIMIT
	}

	test("device code is displayed separately from confidential poll code") {
		var record: String? = null
		val account = TraktAccount({ record }, { record = it }) { request ->
			request.url.host shouldBe "auth.trakt.tv"
			request.header("Authorization") shouldBe null
			val keys = fields(request).keys
			keys shouldBe when (request.url.encodedPath) {
				"/oauth/device/code" -> setOf("client_id")
				"/oauth/device/token" -> setOf("client_id", "code")
				else -> setOf("client_id", "token")
			}
			when (request.url.encodedPath) {
				"/oauth/device/code" -> Reply(200, """{"verification_url":"https://auth.trakt.tv/activate","interval":1,"expires_in":10,"user_code":"ABC","device_code":"private-code"}""")
				"/oauth/device/token" -> Reply(200, """{"access_token":"fake-access","refresh_token":"fake-refresh","created_at":2100000000,"expires_in":604800}""")
				"/oauth/revoke" -> Reply(200, "")
				else -> error("Unexpected path")
			}
		}
		account.connect(client, "uri") { url, code ->
			url shouldBe "https://auth.trakt.tv/activate"
			code shouldBe "ABC"
		} shouldBe LoginState.ON
		account.disconnect()
		account.state() shouldBe LoginState.OFF
	}

	test("Back cancels polling and leaves no session") {
		var calls = 0
		val account = TraktAccount({ null }, { error("unexpected write") }) {
			calls++
			Reply(200, """{"verification_url":"https://auth.trakt.tv/activate","interval":1,"expires_in":10,"user_code":"ABC","device_code":"private-code"}""")
		}
		coroutineScope {
			val shown = CompletableDeferred<Unit>()
			val job = launch { account.connect(client, "uri") { _, _ -> shown.complete(Unit) } }
			shown.await()
			job.cancelAndJoin()
		}
		calls shouldBe 1
	}

	test("429 holds later requests even when first caller gives up") {
		var calls = 0
		val account = TraktAccount({ initial }, {}) {
			calls++
			Reply(429, "", retry = 120)
		}
		runCatching { account.api("test") }.isFailure shouldBe true
		withTimeoutOrNull(40) { account.api("another") } shouldBe null
		calls shouldBe 1
	}
})
