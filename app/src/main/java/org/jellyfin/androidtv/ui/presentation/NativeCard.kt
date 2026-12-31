package org.jellyfin.androidtv.ui.presentation

import android.app.ActivityManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.ImageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import kotlinx.coroutines.*
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.preference.constant.WatchedIndicatorBehavior
import org.jellyfin.androidtv.ui.itemhandling.BaseRowItem
import org.jellyfin.androidtv.ui.itemhandling.BaseRowType
import org.jellyfin.androidtv.util.BlurHashDecoder
import org.jellyfin.androidtv.util.apiclient.getUrl
import org.jellyfin.design.Tokens
import org.jellyfin.playback.core.PlaybackManager
import org.jellyfin.playback.core.model.PlayState
import org.jellyfin.playback.core.queue.queue
import org.jellyfin.playback.jellyfin.queue.baseItem
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.roundToInt

internal fun nativeCard(row: BaseRowType, kind: BaseItemKind?) = row == BaseRowType.BaseItem && when (kind) {
	BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE,
	BaseItemKind.VIDEO, BaseItemKind.COLLECTION_FOLDER, BaseItemKind.USER_VIEW, BaseItemKind.BOX_SET -> true
	else -> false
}

internal sealed interface WatchBadge {
	object Watched : WatchBadge
	data class Count(val count: Int) : WatchBadge
}

internal fun watchBadge(mode: WatchedIndicatorBehavior, episode: Boolean, played: Boolean, count: Int?): WatchBadge? = when {
	mode == WatchedIndicatorBehavior.NEVER || mode == WatchedIndicatorBehavior.EPISODES_ONLY && !episode -> null
	played -> WatchBadge.Watched
	mode == WatchedIndicatorBehavior.HIDE_UNWATCHED || count == null || count <= 0 -> null
	else -> WatchBadge.Count(count)
}

internal fun cardProgress(media: MediaType?, percentage: Float?): Float? = when (media) {
	MediaType.VIDEO, MediaType.BOOK -> percentage?.div(100f)?.coerceIn(0f, 1f)
	else -> null
}

internal class NativeCard(context: Context) : LinearLayout(context), KoinComponent {
	private val api by inject<ApiClient>()
	private val loader by inject<ImageLoader>()
	private val prefs by inject<UserPreferences>()
	private val player by inject<PlaybackManager>()
	private val density = resources.displayMetrics.density
	private fun dp(n: Int) = (density * n).roundToInt()
	private val gap = dp(4)
	private val cyan = Tokens.Color.colorCyan500.toArgb()
	private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
		setColor(color)
		cornerRadius = dp(radius).toFloat()
	}

	private fun label(size: Float, color: Int) = TextView(context).apply {
		textSize = size
		setTextColor(color)
		includeFontPadding = false
		gravity = Gravity.CENTER
		setSingleLine()
		ellipsize = TextUtils.TruncateAt.MARQUEE
		marqueeRepeatLimit = -1
		isFocusable = false
	}

	private val picture = FrameLayout(context)
	private val image = ImageView(context)
	private val heart = ImageView(context)
	private val check = ImageView(context)
	private val count = label(11f, Tokens.Color.colorBluegrey100.toArgb())
	private val title = label(12f, Tokens.Color.colorGrey100.toArgb())
	private val subtitle = label(10f, Tokens.Color.colorGrey300.toArgb())
	private val footer = label(14f, Tokens.Color.colorWhite.toArgb())
	private var blurJob: Job? = null
	private var request: Disposable? = null
	private var url: String? = null
	private var bound: BaseRowItem? = null
	private var savedProgress: Float? = null
	private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

	init {
		orientation = VERTICAL
		descendantFocusability = FOCUS_BLOCK_DESCENDANTS
		picture.background = rounded(Tokens.Color.colorBluegrey900.toArgb(), 12)
		picture.clipToOutline = true
		addView(picture, LayoutParams(0, 0))
		picture.addView(image, MATCH_PARENT, MATCH_PARENT)
		heart.setImageResource(R.drawable.ic_heart)
		heart.setColorFilter(Tokens.Color.colorRed500.toArgb())
		check.setImageResource(R.drawable.ic_watch)
		check.setColorFilter(Tokens.Color.colorBluegrey100.toArgb())
		check.setPadding(dp(6), dp(6), dp(6), dp(6))
		check.background = rounded(cyan, 24)
		count.background = rounded(cyan, 24)
		count.setTypeface(null, Typeface.BOLD)
		count.minimumWidth = dp(24)
		count.minimumHeight = dp(24)
		count.setPadding(gap, gap, gap, gap)
		footer.background = rounded(Tokens.Color.colorBluegrey900.copy(alpha = .6f).toArgb(), 4)
		footer.setPadding(gap, gap, gap, gap)
		fun overlay(w: Int, h: Int, gravity: Int) = FrameLayout.LayoutParams(w, h, gravity).apply {
			setMargins(gap, gap, gap, gap)
		}
		picture.addView(heart, overlay(dp(24), dp(24), Gravity.TOP or Gravity.START))
		picture.addView(check, overlay(dp(24), dp(24), Gravity.TOP or Gravity.END))
		picture.addView(count, overlay(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END))
		picture.addView(footer, overlay(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
		addView(title, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(gap, gap * 2, gap, gap) })
		addView(subtitle, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(gap, 0, gap, gap) })
	}

	override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
		super.onMeasure(MeasureSpec.makeMeasureSpec(picture.layoutParams.width, MeasureSpec.EXACTLY), heightMeasureSpec)
	}

	override fun dispatchSetSelected(selected: Boolean) = Unit

	fun marquee(focused: Boolean) {
		title.isSelected = focused
		subtitle.isSelected = focused
		footer.isSelected = focused
	}

	fun bind(row: BaseRowItem, presenter: CardPresenter) {
		val item = requireNotNull(row.baseItem)
		bound = row
		val config = row.getDisplayConfig(presenter.imageType, presenter.uniformAspect)
		val size = row.cardSize(presenter.staticHeight, config.ratio())
		val w = (size.width.value * density).roundToInt()
		val h = (size.height.value * density).roundToInt()
		val params = picture.layoutParams
		if (params.width != w || params.height != h) {
			params.width = w
			params.height = h
			picture.layoutParams = params
		}
		val next = config.image?.getUrl(api, maxWidth = w, maxHeight = h)
		if (next == null || next != url) {
			blurJob?.cancel()
			request?.dispose()
			image.setImageDrawable(null)
			url = next
			if (next == null) {
				image.scaleType = ImageView.ScaleType.FIT_CENTER
				image.setPadding(w * 3 / 10, h * 3 / 10, w * 3 / 10, h * 3 / 10)
				image.setImageResource(config.iconRes)
			} else {
				image.setPadding(0, 0, 0, 0)
				image.scaleType = ImageView.ScaleType.CENTER_CROP
				request = loader.enqueue(ImageRequest.Builder(context).data(next).size(w, h)
					.crossfade(100).target(image).build())
				config.image?.blurHash?.let { loadPreview(it, config.ratio()) }
			}
		}
		val preview = config.overrideShowInfo ?: presenter.showInfo
		val name = if (preview || row.showCardInfoOverlay) row.getCardName(context) else null
		title.show(if (preview) name else null)
		subtitle.show(if (preview) row.getSubText(context) else null)
		footer.show(if (!preview && row.showCardInfoOverlay) name else null)
		val data = item.userData
		heart.isVisible = data?.isFavorite == true
		val badge = watchBadge(prefs[UserPreferences.watchedIndicatorBehavior], item.type == BaseItemKind.EPISODE,
			data?.played == true, data?.unplayedItemCount)
		check.isVisible = badge == WatchBadge.Watched
		count.show((badge as? WatchBadge.Count)?.count?.toString())
		savedProgress = cardProgress(item.mediaType, data?.playedPercentage?.toFloat())
		invalidate()
	}

	private fun loadPreview(hash: String, ratio: Float) {
		// Avoid decoding for cache hits and cards scrolled past immediately.
		if (context.getSystemService<ActivityManager>()?.isLowRamDevice == true) return
		blurJob = findViewTreeLifecycleOwner()?.lifecycleScope?.launch {
			delay(80)
			if (image.drawable != null) return@launch
			val bitmap = withContext(Dispatchers.Default) {
				BlurHashDecoder.decode(hash, (32 * ratio).roundToInt().coerceIn(32, 160),
					(32 / ratio).roundToInt().coerceIn(32, 160))
			}
			if (image.drawable == null && bitmap != null) image.setImageBitmap(bitmap)
		}
	}

	private fun TextView.show(value: String?) {
		isVisible = value != null
		if (value != null && text != value) text = value
	}

	override fun dispatchDraw(canvas: Canvas) {
		super.dispatchDraw(canvas)
		val item = bound?.baseItem ?: return
		val progress = if (player.state.playState.value == PlayState.PLAYING && player.queue.entry.value?.baseItem?.id == item.id) {
			postInvalidateDelayed(1000)
			val position = player.state.positionInfo
			if (position.duration.isPositive()) (position.active / position.duration).toFloat().coerceIn(0f, 1f) else 0f
		} else savedProgress ?: return
		val bottom = (if (footer.isVisible) footer.top - 2 * gap else picture.height - 2 * gap).toFloat()
		val start = 2f * gap
		val length = width - 2 * start
		paint.color = Tokens.Color.colorBluegrey700.toArgb()
		canvas.drawRoundRect(start, bottom - gap, start + length, bottom, gap.toFloat(), gap.toFloat(), paint)
		paint.color = cyan
		canvas.drawRoundRect(start, bottom - gap, start + length * progress, bottom, gap.toFloat(), gap.toFloat(), paint)
	}

	fun clear() {
		marquee(false)
		bound = null
		blurJob?.cancel()
		blurJob = null
		request?.dispose()
		request = null
		url = null
		image.setImageDrawable(null)
	}
}
