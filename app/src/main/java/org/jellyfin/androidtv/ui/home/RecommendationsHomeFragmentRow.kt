package org.jellyfin.androidtv.ui.home

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import androidx.leanback.widget.HorizontalGridView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ObjectAdapter
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.Row
import androidx.leanback.widget.RowPresenter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import coil3.ImageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.target
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.jellyfin.androidtv.ui.presentation.PositionableListRowPresenter
import kotlin.math.roundToInt

private data class Card(val item: Recommendation?, val match: Match?, val message: String? = null, val rating: String? = null)

internal class RecommendationsHomeFragmentRow(
	private val fragment: HomeRowsFragment,
	private val repository: RecommendationRepository,
	private val preferences: UserPreferences,
	private val navigation: NavigationRepository,
	private val loader: ImageLoader,
	private val libraryRow: Row?,
	private val isSpecial: (Row) -> Boolean,
) : HomeFragmentRow {
	private val cards = MutableObjectAdapter<Card>(PosterPresenter(loader, ::menu))
	private var owner: Session? = null

	override fun addToRowsAdapter(context: Context, cardPresenter: CardPresenter, rowsAdapter: MutableObjectAdapter<Row>) {
		val row = RecommendationsRow(HeaderItem(context.getString(R.string.recommendations)), cards)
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
					val ids = MutableStateFlow(emptyList<String>())
					var ratings = emptyMap<String, Ratings>()
					var items = emptyList<Card>()
					fun render() = update(items.map { it.copy(rating = ratings[it.item?.imdb]?.imdb) })
					launch {
						ids.collectLatest ratingsBatch@ { current ->
							if (current.isEmpty()) return@ratingsBatch
							awaitFrame()
							repository.ratings(current).collect { values ->
								ratings = values
								if (repository.active(session)) render()
							}
						}
					}
					repository.rows(session).collect { (result, library) ->
						if (!repository.active(session)) return@collect
						val message = when (result.problem) {
							Problem.KEY -> R.string.tmdb_required
							Problem.PLUGIN -> R.string.trakt_required
							Problem.LINK -> R.string.trakt_link
							else -> null
						}
						items = if (message != null) listOf(Card(null, null, context.getString(message)))
						else result.items.map { Card(it, library.match(it)) }
						render()
						ids.value = result.items.mapNotNull { it.imdb }
					}
				}
			}
		}
	}

	private fun menu(card: Card, view: View): Boolean {
		val item = card.item ?: return false
		val session = owner ?: return false
		if (!repository.active(session)) return false
		RecommendationActions(fragment, session, item, false) {
			val grid = view.parent as? HorizontalGridView
			val position = cards.indexOfFirst { it.item?.identity == item.identity }
			if (grid != null && position >= 0 && cards.size() > 1) {
				grid.selectedPosition = if (position + 1 < cards.size()) position + 1 else position - 1
			}
		}.menu()
		return true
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

internal class RecommendationsRow(header: HeaderItem, cards: ObjectAdapter) : ListRow(header, cards)

/** Shows why the selected title was picked below the row. The line always takes up space, so other rows never move. */
internal class RecommendationsRowPresenter : PositionableListRowPresenter() {
	private class Reason(val holder: ViewHolder, val view: TextView) : OnChildViewHolderSelectedListener() {
		var cards: ObjectAdapter? = null
		val observer = object : ObjectAdapter.DataObserver() {
			// Wait for the grid to apply the change, which can move the selection.
			override fun onChanged() {
				view.post(::update)
			}
		}

		override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) = update()

		fun update() {
			val position = holder.gridView.selectedPosition
			val card = cards?.takeIf { position in 0 until it.size() }?.get(position) as? Card
			view.text = card?.item?.because
			view.visibility = if (holder.isSelected) View.VISIBLE else View.INVISIBLE
		}
	}

	override fun createRowViewHolder(parent: ViewGroup): RowPresenter.ViewHolder {
		val holder = super.createRowViewHolder(parent) as ViewHolder
		val view = TextView(parent.context).apply {
			setTextColor(Color.WHITE)
			textSize = 14f
			setSingleLine()
			ellipsize = TextUtils.TruncateAt.END
			setPadding(holder.gridView.paddingLeft, 0, holder.gridView.paddingRight, (12 * resources.displayMetrics.density).roundToInt())
		}
		(holder.view as ViewGroup).addView(view, LinearLayout.LayoutParams(-1, -2))
		val reason = Reason(holder, view)
		holder.view.tag = reason
		holder.gridView.addOnChildViewHolderSelectedListener(reason)
		return holder
	}

	override fun onBindRowViewHolder(holder: RowPresenter.ViewHolder, item: Any) {
		super.onBindRowViewHolder(holder, item)
		with(holder.view.tag as Reason) {
			cards = (item as ListRow).adapter.also { it.registerObserver(observer) }
			update()
		}
	}

	override fun onUnbindRowViewHolder(holder: RowPresenter.ViewHolder) {
		with(holder.view.tag as Reason) {
			cards?.unregisterObserver(observer)
			cards = null
		}
		super.onUnbindRowViewHolder(holder)
	}

	override fun onRowViewSelected(holder: RowPresenter.ViewHolder, selected: Boolean) {
		super.onRowViewSelected(holder, selected)
		(holder.view.tag as Reason).update()
	}
}

private class PosterPresenter(private val loader: ImageLoader, private val menu: (Card, View) -> Boolean) : Presenter() {
	private class Holder(val root: FrameLayout) : ViewHolder(root) {
		private val context = root.context
		fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
		val poster = ImageView(context)
		val title = TextView(context)
		val badge = TextView(context)
		val rating = TextView(context)
		var posterPath: String? = null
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
			rating.textSize = 10f
			rating.maxLines = 1
			rating.gravity = Gravity.CENTER
			rating.setTextColor(Color.WHITE)
			rating.setPadding(dp(3), dp(3), dp(3), dp(3))
			rating.background = GradientDrawable().apply {
				setColor(0xdd171717.toInt())
				cornerRadius = dp(4).toFloat()
			}
			root.addView(rating, FrameLayout.LayoutParams(dp(42), -2, Gravity.TOP or Gravity.LEFT))
		}
	}

	override fun onCreateViewHolder(parent: ViewGroup): ViewHolder = Holder(FrameLayout(parent.context))

	override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
		val card = item as Card
		with(viewHolder as Holder) {
			val context = root.context
			root.setOnLongClickListener { menu(card, it) }
			root.setOnKeyListener { view, key, event ->
				if (key != KeyEvent.KEYCODE_MENU) false
				else {
					if (event.action == KeyEvent.ACTION_UP) menu(card, view)
					true
				}
			}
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
			rating.isVisible = card.rating != null
			rating.text = card.rating?.let { "★ $it" }
			badge.layoutParams = (badge.layoutParams as FrameLayout.LayoutParams).apply {
				gravity = Gravity.TOP or (if (card.rating == null) Gravity.END else Gravity.RIGHT)
			}
			badge.maxWidth = dp(if (card.rating == null) 100 else 56)
			badge.text = status
			badge.isVisible = card.match != null
			root.contentDescription = card.message ?: listOfNotNull(data?.title, data?.year, status,
				card.rating?.let { context.getString(R.string.rating_imdb, it) }, data?.because).joinToString(", ")
			poster.isVisible = data != null
			if (posterPath != null && posterPath == data?.poster) return
			posterPath = data?.poster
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
			root.setOnLongClickListener(null)
			root.setOnKeyListener(null)
			posterPath = null
			poster.setImageDrawable(null)
		}
	}
}
