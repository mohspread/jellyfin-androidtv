package org.jellyfin.androidtv.data.repository

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.Session
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

internal fun radarrAddress(input: String): HttpUrl? {
	val address = input.trim()
	val uri = runCatching { URI(address) }.getOrNull() ?: return null
	if (uri.host == null || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
		uri.rawAuthority.endsWith(':')) return null
	return address.trimEnd('/').toHttpUrlOrNull()
}

internal class RadarrError(val messageId: Int) : Exception()

internal data class RadarrChoices(val profiles: Map<Int, String>, val folders: List<String>)
internal data class RadarrSettings(val address: String, val profile: Int, val folder: String)

private val radarrClient by lazy {
	OkHttpClient.Builder()
		.followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
		.connectTimeout(6, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
}

private fun rejected(): Nothing = throw RadarrError(R.string.radarr_rejected)

internal class Radarr(
	private val address: HttpUrl,
	private val key: String,
	private val send: (Request) -> Pair<Int, String> = { request ->
		radarrClient.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
	},
) {
	private suspend fun request(path: String, id: Int? = null, movie: JsonObject? = null): JsonElement {
		currentCoroutineContext().ensureActive()
		if (key.isEmpty() || key.any { it !in '!'..'~' }) throw RadarrError(R.string.radarr_auth)
		val url = address.newBuilder().addPathSegments("api/v3/$path").apply {
			if (id != null) addQueryParameter("tmdbId", id.toString())
		}.build()
		val request = Request.Builder().url(url).header("X-Api-Key", key)
		if (movie != null) {
			// Also prevent response-driven retries (e.g. a 503 with Retry-After: 0).
			request.post(object : RequestBody() {
				override fun isOneShot() = true
				override fun contentType() = "application/json".toMediaType()
				override fun writeTo(sink: BufferedSink) { sink.writeUtf8(movie.toString()) }
			})
		}
		val (code, body) = send(request.build())
		if (code == 401 || code == 403) throw RadarrError(R.string.radarr_auth)
		if (code !in 200..299) {
			if (movie != null && code in listOf(400, 409) &&
				(body.contains("already exists", true) || body.contains("MovieExistsValidator", true)))
				throw RadarrError(R.string.radarr_exists)
			rejected()
		}
		return Json.parseToJsonElement(body)
	}

	suspend fun test(): RadarrChoices {
		if (request("system/status") !is JsonObject) rejected()
		// Validate decoded labels too, including JSON-escaped server echoes.
		fun JsonElement.label(field: String): String {
			val value = jsonObject[field]?.jsonPrimitive ?: rejected()
			if (!value.isString || value.content.isBlank() || value.content.contains(key)) rejected()
			return value.content
		}
		val profiles = request("qualityprofile").jsonArray.associate {
			val profile = it.jsonObject
			val id = profile["id"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: rejected()
			id to profile.label("name")
		}
		val folders = request("rootfolder").jsonArray.map {
			it.label("path")
		}
		if (profiles.isEmpty() || folders.isEmpty()) throw RadarrError(R.string.radarr_empty)
		return RadarrChoices(profiles, folders)
	}

	suspend fun add(id: Int, profile: Int, folder: String): Int {
		if (id <= 0 || profile <= 0 || folder.isBlank()) rejected()
		fun JsonElement.matches() = jsonObject["tmdbId"]?.jsonPrimitive?.intOrNull == id
		val existing = request("movie", id).jsonArray
		if (existing.any { it.matches() }) return R.string.radarr_exists
		val lookup = request("movie/lookup/tmdb", id).jsonObject
		if (!lookup.matches()) rejected()
		val movie = buildJsonObject {
			lookup.forEach { (name, value) -> put(name, value) }
			put("qualityProfileId", profile)
			put("rootFolderPath", folder)
			put("monitored", true)
			put("minimumAvailability", "released")
			putJsonObject("addOptions") { put("searchForMovie", true) }
		}
		if (!request("movie", movie = movie).matches()) rejected()
		return R.string.radarr_added
	}
}

internal suspend fun radarrResult(action: suspend () -> Int): Int = try {
	withContext(Dispatchers.IO) { action() }
} catch (e: CancellationException) {
	throw e
} catch (e: RadarrError) {
	e.messageId
} catch (_: IOException) {
	R.string.radarr_unreachable
} catch (_: Exception) {
	R.string.radarr_rejected
}

internal class RadarrStore(context: Context, private val owner: Session, private val repository: RecommendationRepository) {
	private val app = context.applicationContext
	private val prefs by lazy { app.getSharedPreferences("radarr-${owner.serverId}-${owner.userId}", Context.MODE_PRIVATE) }

	suspend fun settings() = withContext(Dispatchers.IO) {
		RadarrSettings(prefs.getString("address", "").orEmpty(), prefs.getInt("profile", 0), prefs.getString("folder", "").orEmpty())
	}

	private fun client(address: String, input: String): Radarr {
		if (!repository.active(owner)) throw CancellationException()
		val url = radarrAddress(address) ?: throw RadarrError(R.string.radarr_invalid)
		val key = input.trim().ifEmpty {
			if (url.toString() != prefs.getString("address", null)) throw RadarrError(R.string.radarr_auth)
			prefs.getString("key", "").orEmpty()
		}
		return Radarr(url, key)
	}

	suspend fun test(address: String, input: String) = client(address, input).test()

	suspend fun save(settings: RadarrSettings?, input: String = "") = withContext(Dispatchers.IO) {
		if (!repository.active(owner)) return@withContext
		if (settings == null) prefs.edit().clear().apply()
		else {
			val address = radarrAddress(settings.address)?.toString() ?: return@withContext
			if (input.isBlank() && address != prefs.getString("address", null)) return@withContext
			prefs.edit().apply {
				putString("address", address)
				if (input.isNotBlank()) putString("key", input.trim())
				putInt("profile", settings.profile)
				putString("folder", settings.folder)
			}.apply()
		}
	}

	suspend fun add(id: Int) = radarrResult {
		val config = settings()
		if (config.address.isEmpty()) R.string.radarr_setup
		else client(config.address, "").add(id, config.profile, config.folder)
	}
}
