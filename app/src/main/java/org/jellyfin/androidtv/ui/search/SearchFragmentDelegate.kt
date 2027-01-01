package org.jellyfin.androidtv.ui.search

import android.content.Context
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.Row
import coil3.ImageLoader
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.constant.QueryType
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import org.jellyfin.androidtv.data.repository.identity
import org.jellyfin.androidtv.data.service.BackgroundService
import org.jellyfin.androidtv.ui.home.Card
import org.jellyfin.androidtv.ui.home.PosterPresenter
import org.jellyfin.androidtv.ui.itemhandling.BaseRowItem
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncher
import org.jellyfin.androidtv.ui.itemhandling.ItemRowAdapter
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.presentation.CardPresenter
import org.jellyfin.androidtv.ui.presentation.CustomListRowPresenter
import org.jellyfin.androidtv.ui.presentation.MutableObjectAdapter

class SearchFragmentDelegate(
	private val context: Context,
	private val backgroundService: BackgroundService,
	private val itemLauncher: ItemLauncher,
	private val recommendations: RecommendationRepository,
	private val navigation: NavigationRepository,
	loader: ImageLoader,
) {
	val rowsAdapter = MutableObjectAdapter<Row>(CustomListRowPresenter())

	internal var onMenu: (Recommendation) -> Unit = {}

	private val outsideCards = MutableObjectAdapter<Card>(PosterPresenter(loader) { card, _ ->
		card.item?.let(onMenu)
		true
	})
	private val outsideRow = ListRow(HeaderItem(context.getString(R.string.search_outside_library)), outsideCards)

	/** The row stays below the library results. */
	internal fun showOutsideLibrary(cards: List<Card>) {
		if (cards.isEmpty()) rowsAdapter.remove(outsideRow)
		outsideCards.replaceAll(cards, areItemsTheSame = { a, b -> a.item?.identity == b.item?.identity })
		if (cards.isNotEmpty() && !rowsAdapter.contains(outsideRow)) rowsAdapter.add(outsideRow)
	}

	fun showResults(searchResultGroups: Collection<SearchResultGroup>) {
		rowsAdapter.clear()
		val adapters = mutableListOf<ItemRowAdapter>()
		for ((labelRes, baseItems) in searchResultGroups) {
			val adapter = ItemRowAdapter(
				context,
				baseItems.toList(),
				CardPresenter(),
				rowsAdapter,
				QueryType.Search
			).apply {
				setRow(ListRow(HeaderItem(context.getString(labelRes)), this))
			}
			adapters.add(adapter)
		}
		for (adapter in adapters) adapter.Retrieve()
		if (outsideCards.size() > 0) rowsAdapter.add(outsideRow)
	}

	val onItemViewClickedListener = OnItemViewClickedListener { _, item, _, row ->
		if (item is Card) {
			val owner = recommendations.owner
			val title = item.item
			if (owner != null && title != null) {
				navigation.navigate(Destinations.recommendation(owner.serverId, owner.userId, title.series, title.tmdb, true))
			}
		}
		if (item !is BaseRowItem) return@OnItemViewClickedListener
		row as ListRow
		val adapter = row.adapter as ItemRowAdapter
		itemLauncher.launch(item as BaseRowItem?, adapter, context)
	}

	val onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, _ ->
		val baseItem = (item as? BaseRowItem)?.baseItem
		if (baseItem != null) {
			backgroundService.setBackground(baseItem)
		} else {
			backgroundService.clearBackgrounds()
		}
	}
}
