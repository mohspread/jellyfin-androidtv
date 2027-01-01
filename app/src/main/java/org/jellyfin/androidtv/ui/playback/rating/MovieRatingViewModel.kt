package org.jellyfin.androidtv.ui.playback.rating

import android.content.Context
import android.os.Bundle
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.RatingResult
import org.jellyfin.androidtv.data.repository.TraktRatingRepository
import org.jellyfin.androidtv.util.apiclient.JellyfinImage
import org.jellyfin.androidtv.util.apiclient.itemImages
import org.jellyfin.androidtv.util.apiclient.parentImages
import org.jellyfin.androidtv.util.sdk.getDisplayName
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

data class MovieRatingItem(val movie: BaseItemDto?, val title: String, val logo: JellyfinImage?)

data class MovieRatingState(
	val item: MovieRatingItem? = null,
	val submitting: Boolean = false,
	val error: Int? = null,
	val finished: Boolean = false,
	val saved: Boolean = false,
)

class MovieRatingViewModel(
	private val context: Context,
	private val api: ApiClient,
	private val ratings: TraktRatingRepository,
	private val recommendations: RecommendationRepository,
	sessions: SessionRepository,
) : ViewModel() {
	private val owner = sessions.currentSession.value
	private var external: Recommendation? = null
	private val current = MutableStateFlow(MovieRatingState())
	val state = current.asStateFlow()
	private var timeout: Job? = null
	private var handled = false

	fun load(id: UUID?, args: Bundle? = null) {
		if (timeout != null) return
		if (id == null) {
			if (owner == null || args == null || args.getInt("tmdb") <= 0 ||
				args.getString("server") != owner.serverId.toString() || args.getString("user") != owner.userId.toString()) return skip()
			val title = args.getString("title").orEmpty()
			external = Recommendation(args.getBoolean("series"), args.getInt("tmdb"), title)
			current.value = MovieRatingState(MovieRatingItem(null, title, null))
			return onInput()
		}
		onInput()
		viewModelScope.launch {
			try {
				val item = withContext(Dispatchers.IO) {
					val movie by api.userLibraryApi.getItem(itemId = id)
					val logo = movie.itemImages[ImageType.LOGO] ?: movie.parentImages[ImageType.LOGO]
					MovieRatingItem(movie, movie.getDisplayName(context), logo)
				}
				current.value = current.value.copy(item = item)
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				skip()
			}
		}
	}

	fun onInput() {
		if (current.value.submitting || current.value.finished) return
		timeout?.cancel()
		timeout = viewModelScope.launch {
			delay(60.seconds)
			skip()
		}
	}

	fun submit(rating: Int) {
		val item = current.value.item ?: return
		if (current.value.submitting || current.value.finished) return
		timeout?.cancel()
		current.value = current.value.copy(submitting = true, error = null)
		viewModelScope.launch {
			val result = when {
				owner == null || !recommendations.active(owner) -> RatingResult.FAILURE
				item.movie != null -> ratings.rate(item.movie.id, rating, item.movie.type == BaseItemKind.SERIES)
				else -> recommendations.sync(owner, checkNotNull(external), rating)
			}
			if (current.value.finished) return@launch
			val error = when (result) {
				RatingResult.SUCCESS -> null
				RatingResult.PLUGIN_MISSING -> R.string.trakt_rating_missing
				RatingResult.ACCOUNT_NOT_LINKED -> R.string.trakt_rating_unlinked
				RatingResult.FAILURE -> R.string.trakt_rating_failed
			}
			current.value = MovieRatingState(item, error = error, finished = error == null, saved = error == null)
			onInput()
		}
	}

	fun skip() {
		timeout?.cancel()
		if (!current.value.finished) current.value = current.value.copy(finished = true)
	}

	fun consumeExit(): Boolean {
		if (!current.value.finished || handled) return false
		handled = true
		return true
	}
}
