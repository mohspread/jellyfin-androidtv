package org.jellyfin.androidtv.ui.home

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.Row
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.target
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import org.jellyfin.androidtv.auth.repository.Session
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.*
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.presentation.CardPresenter
import org.jellyfin.androidtv.ui.presentation.MutableObjectAdapter
import kotlin.math.roundToInt

private data class Card(val item: Recommendation?, val match: Match?, val message: String? = null)

internal class RecommendationsHomeFragmentRow(
	private val fragment: HomeRowsFragment,
	private val repository: RecommendationRepository,
	private val preferences: UserPreferences,
	private val navigation: NavigationRepository,
	private val loader: ImageLoader,
	private val libraryRow: Row?,
	private val isSpecial: (Row) -> Boolean,
) : HomeFragmentRow {
	private val cards = MutableObjectAdapter<Card>(PosterPresenter(loader))
	private var owner: Session? = null

	override fun addToRowsAdapter(context: Context, cardPresenter: CardPresenter, rowsAdapter: MutableObjectAdapter<Row>) {
		val row = ListRow(HeaderItem(context.getString(R.string.recommendations)), cards)
		fun update(items: List<Card>) {
			if (items.isEmpty()) rowsAdapter.remove(row)
			cards.replaceAll(items, areItemsTheSame = { a, b ->
				a.item?.tmdb == b.item?.tmdb && a.item?.series == b.item?.series
			})
			if (items.isEmpty() || rowsAdapter.contains(row)) return
			val anchor = libraryRow?.let(rowsAdapter::indexOf) ?: -1
			val position = if (anchor >= 0) anchor + 1 else rowsAdapter.takeWhile(isSpecial).size
			// Leanback tracks the selected child across range insertions.
			rowsAdapter.add(position, row)
		}

		fragment.lifecycleScope.launch {
			combine(repository.session, preferences.recommendationsEnabled, repository.keyRevision) { session, enabled, _ ->
				session.takeIf { enabled }
			}.collectLatest { session ->
				owner = session
				update(emptyList())
				if (session == null) return@collectLatest
				fragment.repeatOnLifecycle(Lifecycle.State.STARTED) {
					repository.rows(session).collect { (result, library) ->
						if (!repository.active(session)) return@collect
						val message = when (result.problem) {
							Problem.KEY -> R.string.tmdb_required
							Problem.PLUGIN -> R.string.trakt_required
							Problem.LINK -> R.string.trakt_link
							else -> null
						}
						if (message != null) update(listOf(Card(null, null, context.getString(message))))
						else update(result.items.map { Card(it, library.match(it)) })
					}
				}
			}
		}
	}

	fun click(value: Any?) {
		val card = value as? Card ?: return
		val item = card.item ?: return
		val session = owner ?: return
		if (!repository.active(session) || !cards.contains(card)) return
		navigation.navigate(card.match?.id?.let(Destinations::itemDetails)
			?: Destinations.recommendation(session.serverId, session.userId, item.series, item.tmdb, card.match != null))
	}
}

private class PosterPresenter(private val loader: ImageLoader) : Presenter() {
	private class Holder(val root: FrameLayout) : ViewHolder(root) {
		private val context = root.context
		fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
		val poster = ImageView(context)
		val title = TextView(context)
		val badge = TextView(context)
		var request: Disposable? = null

		init {
			root.isFocusable = true
			root.isFocusableInTouchMode = true
			root.setOnFocusChangeListener { _, focused ->
				root.setBackgroundColor(if (focused) Color.WHITE else Color.TRANSPARENT)
				title.setTextColor(if (focused) Color.BLACK else Color.WHITE)
			}
			root.setPadding(dp(2), dp(2), dp(2), dp(2))
			poster.setBackgroundColor(Color.DKGRAY)
			poster.scaleType = ImageView.ScaleType.CENTER_CROP
			root.addView(poster, FrameLayout.LayoutParams(dp(100), dp(150)))
			title.setTextColor(Color.WHITE)
			title.textSize = 13f
			title.ellipsize = TextUtils.TruncateAt.END
			title.gravity = Gravity.CENTER
			root.addView(title)
			badge.textSize = 11f
			badge.setTextColor(Color.WHITE)
			badge.setBackgroundColor(0xdd171717.toInt())
			badge.setPadding(dp(4), dp(3), dp(4), dp(3))
			root.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
		}
	}

	override fun onCreateViewHolder(parent: ViewGroup): ViewHolder = Holder(FrameLayout(parent.context))

	override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
		val card = item as Card
		with(viewHolder as Holder) {
			val context = root.context
			val data = card.item
			val status = context.getString(when {
				card.match == null -> R.string.rec_unknown
				card.match.id == null -> R.string.rec_missing
				else -> R.string.rec_available
			})
			title.text = data?.title ?: card.message
			title.maxLines = if (data == null) 5 else 1
			title.layoutParams = FrameLayout.LayoutParams(dp(if (data == null) 210 else 100), dp(if (data == null) 174 else 24)).apply {
				topMargin = if (data == null) 0 else dp(150)
			}
			badge.text = status
			badge.isVisible = card.match != null
			root.contentDescription = card.message ?: listOfNotNull(data?.title, data?.year, status).joinToString(", ")
			poster.isVisible = data != null
			request?.dispose()
			poster.setImageResource(android.R.drawable.ic_menu_gallery)
			data?.poster?.let { path ->
				request = loader.enqueue(ImageRequest.Builder(context)
					.data("https://image.tmdb.org/t/p/w342$path")
					.size(dp(100), dp(150)).target(poster).build())
			}
		}
	}

	override fun onUnbindViewHolder(viewHolder: ViewHolder) {
		with(viewHolder as Holder) {
			request?.dispose()
			poster.setImageDrawable(null)
		}
	}
}
