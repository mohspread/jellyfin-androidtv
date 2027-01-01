package org.jellyfin.androidtv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.MediaCodecList
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.seconds
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.Session
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.auth.store.AuthenticationStore
import org.jellyfin.androidtv.data.repository.*
import org.jellyfin.androidtv.util.profile.codec.MediaCodecQuery
import org.jellyfin.androidtv.util.sdk.TrailerUtils
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.koin.android.ext.android.inject
import java.util.UUID

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class StreamTrailerActivity : ComponentActivity() {
	companion object {
		private val playbackKeys = setOf(
			KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
			KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
		)

		internal fun open(context: Context, ids: List<String>, search: TrailerSearch?, localItem: UUID? = null) {
			context.startActivity(Intent(context, StreamTrailerActivity::class.java)
				.putExtra("ids", ids.toTypedArray()).putExtra("local", localItem?.toString())
				.putExtra("name", search?.name).putExtra("year", search?.year ?: 0).putExtra("series", search?.series == true))
		}
	}

	private val sessions by inject<SessionRepository>()
	private val store by inject<AuthenticationStore>()
	private val api by inject<ApiClient>()
	private val ids by lazy { intent.getStringArrayExtra("ids").orEmpty().filter { it.matches(youtubeId) } }
	private val search by lazy {
		intent.getStringExtra("name")?.takeIf { it.isNotBlank() }?.let { name ->
			TrailerSearch(name, intent.getIntExtra("year", 0).takeIf { it > 0 }, intent.getBooleanExtra("series", false))
		}
	}
	private val local by lazy { intent.getStringExtra("local")?.let(UUID::fromString) }
	private lateinit var screen: PlayerView
	private lateinit var loading: TextView
	private var player: ExoPlayer? = null
	private var playback: Job? = null

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		screen = PlayerView(this).apply {
			controllerAutoShow = false
			controllerShowTimeoutMs = 2500
			setShowNextButton(false)
			setShowPreviousButton(false)
			setShowRewindButton(false)
			setShowFastForwardButton(false)
		}
		loading = TextView(this).apply {
			setText(R.string.getting_trailer)
			setTextColor(Color.WHITE)
			gravity = Gravity.CENTER
		}
		setContentView(FrameLayout(this).apply {
			addView(screen)
			addView(loading)
		})
	}

	override fun onStart() {
		super.onStart()
		val owner = sessions.currentSession.value ?: return finish()
		// Many 4K TVs draw apps in 1080p, but still show video in the highest mode.
		@Suppress("DEPRECATION")
		val height = windowManager.defaultDisplay.supportedModes.maxOf { minOf(it.physicalWidth, it.physicalHeight) }
		playback = lifecycleScope.launch {
			for (source in trailerOrder(local != null, ids.isNotEmpty())) {
				if (isFinishing || sessions.currentSession.value !== owner) return@launch finish()
				when (source) {
					TrailerSource.YOUTUBE -> {
						openYoutube(ids.first())
						return@launch finish()
					}
					TrailerSource.NONE -> {
						Toast.makeText(this@StreamTrailerActivity, R.string.msg_video_playback_error, Toast.LENGTH_SHORT).show()
						return@launch finish()
					}
					else -> try {
						val played = if (source == TrailerSource.LOCAL) play(owner, null, height) else stream(owner, height)
						if (played) return@launch finish()
					} catch (e: CancellationException) {
						throw e
					} catch (_: Exception) {
						// Continue without logging URLs, response bodies or headers.
					} finally {
						release()
					}
				}
			}
		}
	}

	private suspend fun stream(owner: Session, height: Int): Boolean {
		val start = SystemClock.elapsedRealtime()
		return playFirstCopy(
			ids = ids,
			timeLeft = { SystemClock.elapsedRealtime() - start < 45_000 && !isFinishing && sessions.currentSession.value === owner },
			search = {
				loading.setText(R.string.finding_trailer)
				search?.let { withContext(Dispatchers.IO) { connect(owner).client.findTrailers(it) } }.orEmpty()
			},
		) { id ->
			try {
				play(owner, id, height)
			} finally {
				release()
				loading.visibility = android.view.View.VISIBLE
				loading.setText(R.string.finding_trailer)
			}
		}
	}

	private fun openYoutube(id: String) {
		val intent = TrailerUtils.youtubeIntent(this, id)
		// Without a YouTube app, its web player is the last resort.
		if (intent == null || runCatching { startActivity(intent) }.isFailure) TrailerActivity.open(this, id)
	}

	// Hardware decoders only, because software decoding stutters at high resolutions.
	private fun formats(display: Int): Pair<Int, String> {
		val query = MediaCodecQuery(MediaCodecList(MediaCodecList.REGULAR_CODECS), false)
		val heights = mapOf("vp9" to MimeTypes.VIDEO_VP9, "av1" to MimeTypes.VIDEO_AV1)
			.mapValues { (_, mime) -> query.getMaxResolution(mime).let { minOf(it.width, it.height) } }
		val height = minOf(display, maxOf(1080, heights.values.max()))
		// YouTube offers H.264 up to 1080p. Every Android device decodes H.264, AAC and Opus.
		val codecs = listOf("h264") + heights.filterValues { it >= height }.keys + listOf("aac", "opus")
		return height to codecs.joinToString(",")
	}

	private class Connection(val base: HttpUrl, val http: OkHttpClient, val client: ApiClient)

	private suspend fun connect(owner: Session): Connection {
		// Pin both credentials and address to the same session, even if the shared API switches users.
		val server = requireNotNull(store.getServer(owner.serverId))
		require(server.users[owner.userId]?.accessToken == owner.accessToken)
		val base = server.address.trimEnd('/').toHttpUrl()
		require(base == api.baseUrl?.trimEnd('/')?.toHttpUrl() && api.accessToken == owner.accessToken)
		val http = trailerHttp(base, owner.accessToken)
		val factory = OkHttpFactory(http)
		val client = factory.create(
			base.toString().trimEnd('/'), owner.accessToken, api.clientInfo, api.deviceInfo,
			api.httpClientOptions.copy(
				followRedirects = false, requestTimeout = 30.seconds, socketTimeout = 30.seconds,
			), factory,
		)
		return Connection(base, http, client)
	}

	// Plays the local trailer when there is no YouTube id.
	private suspend fun media(owner: Session, id: String?, height: Int): MediaSource = with(connect(owner)) {
		val progressive = ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(http))
		fun track(path: String) = progressive.createMediaSource(MediaItem.fromUri(trailerUrl(base, path).toString()))
		if (id == null) {
			val trailer = client.userLibraryApi.getLocalTrailers(requireNotNull(local)).content.first()
			return track("Videos/${trailer.id}/stream?static=true")
		}
		val (maxHeight, codecs) = formats(height)
		val stream = client.fetchTrailer(id, maxHeight, codecs)
		val video = track(stream.video.path)
		return stream.audio?.let { MergingMediaSource(video, track(it.path)) } ?: video
	}

	private suspend fun play(owner: Session, id: String?, height: Int): Boolean {
		val started = CompletableDeferred<Boolean>()
		val ended = CompletableDeferred<Boolean>()
		loading.visibility = android.view.View.VISIBLE
		val ready = withTimeoutOrNull(if (id != null) 40_000 else 20_000) {
			val media = withContext(Dispatchers.IO) { media(owner, id, height) }
			if (sessions.currentSession.value !== owner) return@withTimeoutOrNull false
			val exo = ExoPlayer.Builder(this@StreamTrailerActivity).build()
			player = exo
			screen.player = exo
			exo.setAudioAttributes(AudioAttributes.DEFAULT, true)
			exo.addListener(object : Player.Listener {
				override fun onRenderedFirstFrame() {
					loading.visibility = android.view.View.GONE
					started.complete(true)
				}

				override fun onPlayerError(error: PlaybackException) {
					started.complete(false)
					ended.complete(false)
				}

				override fun onPlaybackStateChanged(state: Int) {
					if (state == Player.STATE_ENDED) {
						started.complete(false)
						ended.complete(true)
					}
				}
			})
			exo.setMediaSource(media)
			exo.prepare()
			exo.play()
			started.await()
		}
		return ready == true && ended.await()
	}

	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		if (event.keyCode == KeyEvent.KEYCODE_BACK) {
			if (event.action == KeyEvent.ACTION_UP) finish()
			return true
		}
		if (event.keyCode !in playbackKeys) return super.dispatchKeyEvent(event)
		val exo = player ?: return true
		if (event.action == KeyEvent.ACTION_DOWN) {
			when (event.keyCode) {
				KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
					if (event.repeatCount == 0) exo.playWhenReady = !exo.playWhenReady
				KeyEvent.KEYCODE_MEDIA_PLAY -> exo.play()
				KeyEvent.KEYCODE_MEDIA_PAUSE -> exo.pause()
				KeyEvent.KEYCODE_DPAD_LEFT -> exo.seekTo((exo.currentPosition - 10000).coerceAtLeast(0))
				KeyEvent.KEYCODE_DPAD_RIGHT -> exo.seekTo(exo.currentPosition + 10000)
			}
			screen.showController()
		}
		return true
	}

	private fun release() {
		screen.player = null
		player?.release()
		player = null
	}

	override fun onStop() {
		playback?.cancel()
		release()
		super.onStop()
	}
}
