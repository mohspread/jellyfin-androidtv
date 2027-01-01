package org.jellyfin.androidtv.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import java.util.UUID

enum class RatingResult { SUCCESS, PLUGIN_MISSING, ACCOUNT_NOT_LINKED, FAILURE }

interface TraktRatingRepository {
	suspend fun rate(itemId: UUID, rating: Int, series: Boolean = false): RatingResult
}

class TraktRatingRepositoryImpl(
	private val api: ApiClient,
	private val sessions: SessionRepository,
	private val recommendations: RecommendationRepository,
) : TraktRatingRepository {
	override suspend fun rate(itemId: UUID, rating: Int, series: Boolean): RatingResult {
		if (rating !in 1..10) return RatingResult.FAILURE
		val userId = sessions.currentSession.value?.userId ?: return RatingResult.FAILURE
		return try {
			withContext(Dispatchers.IO) {
				val response = api.request(
					method = HttpMethod.POST,
					pathTemplate = "/Trakt/Users/{userId}/Items/{itemId}/Rate",
					pathParameters = mapOf("userId" to userId, "itemId" to itemId),
					queryParameters = mapOf("rating" to rating),
				)
				interpretRating(response.status, response.body.decodeToString(), series).also { if (it == RatingResult.SUCCESS) recommendations.refreshNow() }
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: InvalidStatusException) {
			interpretRating(e.status, null)
		} catch (_: Exception) {
			RatingResult.FAILURE
		}
	}
}

internal fun interpretRating(status: Int, body: String?, series: Boolean = false): RatingResult = when {
	status == 404 -> RatingResult.PLUGIN_MISSING
	status !in 200..299 -> RatingResult.FAILURE
	status == 204 || body.isNullOrBlank() || body.trim() == "null" -> RatingResult.ACCOUNT_NOT_LINKED
	else -> try {
		val root = Json.parseToJsonElement(body) as? JsonObject
		val added = root?.get("added") as? JsonObject
		val accepted = listOf("movies", "shows").any { type ->
			val count = added?.get(type) as? JsonPrimitive
			count != null && !count.isString && (count.intOrNull ?: 0) >= 1
		}
		// The server plugin drops the number of shows from Trakt's reply, but still lists shows Trakt could not find.
		val unmatched = ((root?.get("not_found") as? JsonObject)?.get("shows") as? JsonArray).orEmpty()
		if (accepted || (series && added != null && unmatched.isEmpty())) RatingResult.SUCCESS
		else RatingResult.FAILURE
	} catch (_: IllegalArgumentException) {
		RatingResult.FAILURE
	}
}
