package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
internal class Credentials(val client: String, val redirect: String, val access: String, val refresh: String, val expires: Long)

internal class Reply(val status: Int, val body: String, val pages: Int = 1, val retry: Long = 0) {
	fun obj() = Json.parseToJsonElement(body).jsonObject
}

internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() } ?: error("Missing field")

internal object TraktHttp {
	val client by lazy {
		OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
			.retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()
	}
	val slots = Semaphore(2)

	fun send(request: Request) = client.newCall(request).execute().use {
		Reply(it.code, it.body?.string().orEmpty(), it.header("X-Pagination-Page-Count")?.toIntOrNull() ?: 1,
			it.header("Retry-After")?.toLongOrNull() ?: 0)
	}
}

internal enum class LoginState(val message: String) {
	OFF("Disconnected"), ON("Connected"), INVALID("Sign in again"), EXPIRED("Code expired. Connect again."),
	USED("Code already used. Connect again."), UNKNOWN("Invalid device code. Connect again."),
	DENIED("Request denied. Check your connected-app limit in Trakt settings."),
	LIMIT("Connected-app limit reached. Disconnect an app in Trakt settings and retry."),
	ERROR("Could not connect to Trakt. Check your Client ID and try again.")
}

internal fun Reply.deviceState(): LoginState? = when {
	status == 200 -> LoginState.ON
	body.contains("limit", true) && status != 429 -> LoginState.LIMIT
	body.contains("access_denied", true) -> LoginState.DENIED
	status == 400 || status == 429 -> null
	status == 404 -> LoginState.UNKNOWN
	status == 409 -> LoginState.USED
	status == 410 -> LoginState.EXPIRED
	status == 418 || status == 403 -> LoginState.DENIED
	else -> LoginState.ERROR
}

// Store one serialized record per server/user. Never expose network exceptions or raw responses to UI.
internal class TraktAccount(
	private val read: () -> String?,
	private val write: (String?) -> Unit,
	private val send: suspend (Request) -> Reply = { TraktHttp.send(it) },
) {
	private val lock = Mutex()
	private val throttle = Mutex()
	private var resumeAt = 0L
	private fun credentials() = read()?.takeIf { it.isNotEmpty() }?.let { Json.decodeFromString<Credentials>(it) }
	fun state() = when (read()) {
		null -> LoginState.OFF
		"" -> LoginState.INVALID
		else -> LoginState.ON
	}

	private suspend fun exchange(path: String, body: JsonObject?, auth: Credentials? = null): Reply {
		val host = if (auth == null) "auth.trakt.tv" else "api.trakt.tv"
		val builder = Request.Builder().url("https://$host/$path").header("Content-Type", "application/json")
			.header("User-Agent", "JellyfinTraktTV/1.0")
		if (auth != null) builder.header("trakt-api-version", "2").header("trakt-api-key", auth.client)
			.header("Authorization", "Bearer ${auth.access}")
		if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
		val request = builder.build()
		check(request.url.host == host)
		var retried = false
		while (true) {
			delay(throttle.withLock { resumeAt - System.currentTimeMillis() })
			val reply = TraktHttp.slots.withPermit {
				// Check after admission so queued requests also observe a new rate limit.
				if (throttle.withLock { resumeAt > System.currentTimeMillis() }) return@withPermit null
				currentCoroutineContext().ensureActive()
				if (auth != null) check(credentials()?.client == auth.client)
				val result = send(request)
				if (result.status == 429) throttle.withLock {
					resumeAt = maxOf(resumeAt, System.currentTimeMillis() + result.retry.coerceAtLeast(5) * 1000)
				}
				result
			} ?: continue
			if (reply.status != 429) return reply
			if (path == "oauth/device/token") return reply
			if (retried || reply.retry > 60) return reply
			retried = true
		}
	}

	private suspend fun oauth(endpoint: String, client: String, fields: JsonObjectBuilder.() -> Unit = {}) =
		exchange("oauth/$endpoint", buildJsonObject { put("client_id", client); fields() })

	private fun persist(client: String, redirect: String, data: JsonObject): Credentials {
		val expires = data.string("created_at").toLong() + data.string("expires_in").toLong()
		val next = Credentials(client, redirect, data.string("access_token"), data.string("refresh_token"), expires)
		write(Json.encodeToString(next))
		return next
	}

	suspend fun connect(client: String, redirect: String, show: suspend (String, String) -> Unit): LoginState {
		require(client.isNotBlank() && client.all { it.code in 33..126 })
		val start = oauth("device/code", client)
		if (start.status != 200) return start.deviceState() ?: LoginState.ERROR
		val code = start.obj()
		val secret = code.string("device_code")
		var interval = code.string("interval").toLong().coerceAtLeast(1)
		return withTimeoutOrNull<LoginState>(code.string("expires_in").toLong() * 1000) {
			val url = code.string("verification_url")
			val user = code.string("user_code")
			require(listOf(client, secret).none { url.contains(it) || user.contains(it) })
			show(url, user)
			while (isActive) {
				delay(interval * 1000)
				val reply = try {
					oauth("device/token", client) { put("code", secret) }
				} catch (_: IOException) {
					// A brief connection loss must not discard a code the user may be entering.
					continue
				}
				ensureActive()
				when (val result = reply.deviceState()) {
					null -> if (reply.status == 429) interval += 5
					LoginState.ON -> {
						lock.withLock { persist(client, redirect, reply.obj()) }
						return@withTimeoutOrNull result
					}
					else -> return@withTimeoutOrNull result
				}
			}
			LoginState.EXPIRED
		} ?: LoginState.EXPIRED
	}

	suspend fun disconnect() {
		val old = lock.withLock { credentials().also { write(null) } } ?: return
		withTimeoutOrNull(25000) {
			runCatching { oauth("revoke", old.client) { put("token", old.access) } }
		}
	}

	private suspend fun token(rejected: String? = null) = lock.withLock {
		val old = checkNotNull(credentials())
		if (old.expires > System.currentTimeMillis() / 1000 + 60 && old.access != rejected) return@withLock old
		val reply = oauth("token", old.client) {
			put("redirect_uri", old.redirect)
			put("refresh_token", old.refresh)
			put("grant_type", "refresh_token")
		}
		if (reply.status in listOf(400, 401) && reply.obj()["error"]?.jsonPrimitive?.content == "invalid_grant") write("")
		check(reply.status == 200)
		persist(old.client, old.redirect, reply.obj())
	}

	suspend fun api(path: String, body: JsonObject? = null): Reply {
		val first = token()
		val result = exchange(path, body, first)
		val retry = if (result.status == 401) token(first.access) else null
		val reply = if (retry != null) exchange(path, body, retry) else result
		check(reply.status in 200..299)
		val current = checkNotNull(credentials())
		check(current.client == first.client)
		check(listOfNotNull(first, retry, current).none { reply.body.contains(it.access) || reply.body.contains(it.refresh) || reply.body.contains(it.client) })
		return reply
	}

	suspend fun pages(path: String): List<JsonObject> = buildList {
		var page = 1
		do {
			val result = api("$path?page=$page&limit=100")
			addAll(Json.parseToJsonElement(result.body).jsonArray.map { it.jsonObject })
		} while (page++ < result.pages)
	}
}
