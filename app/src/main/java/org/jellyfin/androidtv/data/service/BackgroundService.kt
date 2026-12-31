package org.jellyfin.androidtv.data.service

import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import coil3.ImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.auth.model.Server
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.preference.constant.BackdropBehavior
import org.jellyfin.androidtv.util.apiclient.getUrl
import org.jellyfin.androidtv.util.apiclient.itemBackdropImages
import org.jellyfin.androidtv.util.apiclient.parentBackdropImages
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.model.api.BaseItemDto
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BackgroundService(
	private val context: Context,
	private val jellyfin: Jellyfin,
	private val api: ApiClient,
	private val userPreferences: UserPreferences,
	private val imageLoader: ImageLoader,
) {
	companion object {
		val SLIDESHOW_DURATION = 30.seconds
		val TRANSITION_DURATION = 800.milliseconds
	}

	private val selection = BackgroundSelection(MainScope())
	private var transitionEnds = 0L
	private var _currentBackground = MutableStateFlow<ImageBitmap?>(null)
	private var _blurBackground = MutableStateFlow(false)
	private var _enabled = MutableStateFlow(true)
	val currentBackground get() = _currentBackground.asStateFlow()
	val blurBackground get() = _blurBackground.asStateFlow()
	val enabled get() = _enabled.asStateFlow()

	/**
	 * Use all available backdrops from [baseItem] as background.
	 */
	fun setBackground(baseItem: BaseItemDto?) {
		val backdropBehavior = userPreferences[UserPreferences.backdropBehavior]

		// Check if item is set and backgrounds are enabled
		if (baseItem == null || backdropBehavior == BackdropBehavior.DISABLED)
			return clearBackgrounds()

		// Enable blur for backdrops
		_blurBackground.value = backdropBehavior == BackdropBehavior.BACKDROP_WITH_BLUR

		loadBackgrounds(300) { width ->
			(baseItem.itemBackdropImages + baseItem.parentBackdropImages)
				.map { it.getUrl(api, maxWidth = width) }.distinct()
		}
	}

	/**
	 * Use splashscreen from [server] as background.
	 */
	fun setBackground(server: Server) {
		// Check if item is set and backgrounds are enabled
		if (userPreferences[UserPreferences.backdropBehavior] == BackdropBehavior.DISABLED)
			return clearBackgrounds()

		// Check if splashscreen is enabled in (cached) branding options
		if (!server.splashscreenEnabled)
			return clearBackgrounds()

		// Disable blur on splashscreen
		_blurBackground.value = false

		// Manually grab the backdrop URL
		val api = jellyfin.createApi(baseUrl = server.address)
		val splashscreenUrl = api.imageApi.getSplashscreenUrl()

		loadBackgrounds(0) { listOf(splashscreenUrl) }
	}

	private fun loadBackgrounds(wait: Long, urls: (Int) -> List<String>) {
		_enabled.value = true
		selection.replace(wait) {
			val metrics = context.resources.displayMetrics
			val width = metrics.widthPixels
			val height = metrics.heightPixels
			// Let the previous fade finish before decoding another screen-sized image.
			delay(transitionEnds - SystemClock.elapsedRealtime())
			val images = withContext(Dispatchers.Default) { urls(width) }
			var displayed = false
			do {
				var loaded = false
				for (url in images) {
					if (displayed) delay(SLIDESHOW_DURATION)
					// Returning to Main checks cancellation before publishing a decoded image.
					val bitmap = withContext(Dispatchers.IO) {
						imageLoader.execute(ImageRequest.Builder(context).data(url)
							.size(width, height).memoryCachePolicy(CachePolicy.DISABLED).build())
							.image?.toBitmap()?.asImageBitmap()
					} ?: continue
					transitionEnds = SystemClock.elapsedRealtime() + TRANSITION_DURATION.inWholeMilliseconds
					_currentBackground.value = bitmap
					displayed = true
					loaded = true
				}
			} while (images.size > 1 && loaded)
			if (!displayed) _currentBackground.value = null
		}
	}

	fun clearBackgrounds() {
		selection.clear()
		_enabled.value = true
		_currentBackground.value = null
	}

	fun disable() {
		_enabled.value = false
	}
}

internal class BackgroundSelection(private val scope: CoroutineScope) {
	private var job: Job? = null

	fun replace(wait: Long, load: suspend () -> Unit) {
		clear()
		job = scope.launch {
			delay(wait)
			load()
		}
	}

	fun clear() {
		job?.cancel()
		job = null
	}
}
