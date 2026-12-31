package org.jellyfin.androidtv.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.view.KeyEvent
import android.webkit.*
import android.widget.*
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.youtubeId
import org.jellyfin.androidtv.util.sdk.TrailerUtils

internal enum class TrailerState { LOADING, READY, ERROR }

// Only read a numeric status from the top document. No Java object is exposed to frames.
internal fun trailerState(code: Int?) = when (code) {
	null, 0 -> TrailerState.LOADING
	-1 -> TrailerState.READY
	else -> TrailerState.ERROR
}

class TrailerActivity : Activity() {
	companion object {
		fun open(context: Context, id: String) {
			if (id.matches(youtubeId)) context.startActivity(Intent(context, TrailerActivity::class.java).putExtra("id", id))
		}
	}

	private lateinit var root: FrameLayout
	private lateinit var id: String
	private var web: WebView? = null
	private var ready = false
	private val timeout = Runnable { if (!ready) fallback() }
	private val loading by lazy { ProgressBar(this) }

	@SuppressLint("SetJavaScriptEnabled")
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		id = intent.getStringExtra("id")?.takeIf { it.matches(youtubeId) } ?: return finish()
		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		root = FrameLayout(this)
		setContentView(root)
		try {
			val player = WebView(this)
			web = player
			root.addView(player)
			root.addView(loading, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
			player.settings.apply {
				javaScriptEnabled = true
				mediaPlaybackRequiresUserGesture = false
				allowFileAccess = false
				allowContentAccess = false
				mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
				javaScriptCanOpenWindowsAutomatically = false
				// Reject popups via WebChromeClient's default onCreateWindow.
				setSupportMultipleWindows(true)
			}
			player.webChromeClient = WebChromeClient()
			player.webViewClient = object : WebViewClient() {
				override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
					request.isForMainFrame || request.url.scheme != "https"

				// POST navigations skip shouldOverrideUrlLoading. The host page is inline
				// so no network request should ever be needed for the main frame.
				override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
					if (request.isForMainFrame) WebResourceResponse("text/plain", "UTF-8", null) else null

				override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
					if (request.isForMainFrame || request.url.path == "/iframe_api") root.post { fallback() }
				}

				override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
					if (request.isForMainFrame || request.url.path == "/iframe_api") root.post { fallback() }
				}

				override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
					fallback()
					return true
				}
			}
			val origin = "https://$packageName"
			player.loadDataWithBaseURL("$origin/", """
				<!doctype html><meta name="viewport" content="width=device-width">
				<meta name="referrer" content="strict-origin-when-cross-origin">
				<style>body,html,#player{width:100%;height:100%;margin:0;background:black;border:0;display:block}</style>
				<div id="player"></div>
				<script>
				var player, statusCode=0;
				function onYouTubeIframeAPIReady(){
				  player=new YT.Player('player',{videoId:'$id',playerVars:{origin:'$origin',playsinline:1},
				    events:{onReady:function(e){statusCode=-1;e.target.playVideo()},
				      onError:function(e){statusCode=e.data||1},
				      onAutoplayBlocked:function(){statusCode=1}}});
				}
				function toggle(){if(player.getPlayerState()==1)player.pauseVideo();else player.playVideo()}
				function seek(n){player.seekTo(Math.max(0,player.getCurrentTime()+n),true)}
				</script><script src="https://www.youtube.com/iframe_api"></script>
			""".trimIndent(), "text/html", "UTF-8", null)
			root.postDelayed(timeout, 15000)
			root.post(poll)
		} catch (_: Exception) {
			fallback()
		}
	}

	private val poll = object : Runnable {
		override fun run() {
			val player = web ?: return
			player.evaluateJavascript("window.statusCode") { value ->
				if (web !== player) return@evaluateJavascript
				when (trailerState(value?.toIntOrNull())) {
					TrailerState.ERROR -> return@evaluateJavascript fallback()
					TrailerState.READY -> if (!ready) {
						ready = true
						root.removeView(loading)
						root.removeCallbacks(timeout)
					}
					TrailerState.LOADING -> Unit
				}
				root.postDelayed(this, if (ready) 750 else 200)
			}
		}
	}

	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		if (event.keyCode == KeyEvent.KEYCODE_BACK) {
			if (event.action == KeyEvent.ACTION_UP) finish()
			return true
		}
		val player = web ?: return super.dispatchKeyEvent(event)
		val command = when (event.keyCode) {
			KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "toggle()"
			KeyEvent.KEYCODE_MEDIA_PLAY -> "player.playVideo()"
			KeyEvent.KEYCODE_MEDIA_PAUSE -> "player.pauseVideo()"
			KeyEvent.KEYCODE_DPAD_LEFT -> "seek(-10)"
			KeyEvent.KEYCODE_DPAD_RIGHT -> "seek(10)"
			else -> return super.dispatchKeyEvent(event)
		}
		if (ready && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) player.evaluateJavascript(command, null)
		return true
	}

	private fun release() {
		if (!::root.isInitialized) return
		root.removeCallbacks(timeout)
		root.removeCallbacks(poll)
		web?.let {
			web = null
			root.removeView(it)
			it.destroy()
		}
	}

	private fun fallback() {
		release()
		window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		root.removeAllViews()
		root.addView(LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			addView(TextView(context).apply {
				setText(R.string.trailer_error)
				setTextColor(Color.WHITE)
			})
			addView(Button(context).apply {
				setText(R.string.open_youtube)
				setOnClickListener {
					val intent = TrailerUtils.youtubeIntent(context, this@TrailerActivity.id)
					if (intent == null || runCatching { startActivity(intent) }.isFailure)
						Toast.makeText(context, R.string.rec_no_player, Toast.LENGTH_SHORT).show()
				}
			})
			addView(Button(context).apply {
				setText(R.string.rec_back)
				setOnClickListener { finish() }
			})
		})
	}

	override fun onPause() {
		web?.apply {
			evaluateJavascript("if(window.player && player.pauseVideo) player.pauseVideo()", null)
			onPause()
		}
		super.onPause()
	}

	override fun onResume() {
		super.onResume()
		web?.onResume()
	}

	override fun onDestroy() {
		release()
		super.onDestroy()
	}
}
