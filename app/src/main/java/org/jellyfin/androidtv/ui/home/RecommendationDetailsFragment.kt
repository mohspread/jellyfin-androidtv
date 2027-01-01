package org.jellyfin.androidtv.ui.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.Match
import org.jellyfin.androidtv.data.repository.RadarrStore
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import org.jellyfin.androidtv.data.repository.SeasonChoice
import org.jellyfin.androidtv.data.repository.SubtitleState
import org.jellyfin.androidtv.data.repository.TrailerSearch
import org.jellyfin.androidtv.ui.StreamTrailerActivity
import org.jellyfin.androidtv.ui.base.JellyfinTheme
import org.jellyfin.androidtv.ui.base.ProvideTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.composable.rememberSubtitleState
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.koin.android.ext.android.inject

class RecommendationDetailsFragment : Fragment() {
	private val repository by inject<RecommendationRepository>()
	private val navigation by inject<NavigationRepository>()

	override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) = content {
		val args = requireArguments()
		val session by repository.session.collectAsState(initial = null)
		val owner = session
		if (owner != null) key(owner.serverId, owner.userId) {
			val item by produceState<Recommendation?>(null) {
				if (args.getString("server") == owner.serverId.toString() &&
					args.getString("user") == owner.userId.toString()) {
					value = repository.details(owner, args.getBoolean("series"), args.getInt("tmdb"))
				}
				if (value == null) navigation.goBack()
			}
			item?.let { movie ->
				val match by produceState<Match?>(null, movie) {
					value = repository.match(owner, movie)
				}
				val path by produceState<String?>(null, match) {
					value = match?.id?.takeUnless { movie.series }?.let { repository.videoPath(owner, it) }
				}
				val subtitles = rememberSubtitleState(path)
				ProvideTextStyle(JellyfinTheme.typography.default.copy(color = Color.White)) {
					Details(movie, match == Match(null), subtitles, remember { RecommendationActions(this@RecommendationDetailsFragment, owner, movie, true) }, remember { RadarrStore(requireContext(), owner, repository, movie.series) })
				}
			}
		}
	}

	@Composable
	private fun Details(item: Recommendation, missing: Boolean, subtitles: SubtitleState?, actions: RecommendationActions, store: RadarrStore) {
		val scope = rememberCoroutineScope()
		var status by remember { mutableIntStateOf(0) }
		val adding = status == R.string.radarr_adding
		val done = status == R.string.radarr_added || status == R.string.radarr_exists
		val focus = remember { FocusRequester() }
		var choosing by remember { mutableStateOf(false) }
		fun add(choice: SeasonChoice?) {
			if (status == R.string.radarr_adding) return
			choosing = false
			status = R.string.radarr_adding
			scope.launch { status = store.add(item, choice) }
		}
		if (choosing) Dialog(onDismissRequest = { choosing = false }) {
			val first = remember { FocusRequester() }
			Column(Modifier.background(Color.DarkGray).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
				SeasonChoice.entries.forEach { choice ->
					Button(onClick = { add(choice) }, modifier = if (choice == SeasonChoice.FIRST) Modifier.focusRequester(first) else Modifier) {
						Text(stringResource(choice.label))
					}
				}
			}
			LaunchedEffect(first) { first.requestFocus() }
		}
		val ratings by remember(item.imdb) { repository.ratings(listOfNotNull(item.imdb)) }.collectAsState(emptyMap())
		RecommendationPage(
			item = item,
			rating = ratings[item.imdb],
			subtitles = subtitles,
			message = if (status != 0 && !adding) stringResource(store.message(status)) else null,
			modifier = Modifier.onPreviewKeyEvent {
				val key = it.nativeKeyEvent
				if (key.keyCode != android.view.KeyEvent.KEYCODE_MENU) false else {
					if (key.action == android.view.KeyEvent.ACTION_UP) actions.menu()
					true
				}
			},
		) {
			item.trailer?.let { id ->
				PageButton(R.drawable.ic_play, stringResource(R.string.lbl_trailer).trim(), Modifier.focusRequester(focus)) {
					StreamTrailerActivity.open(requireContext(), listOf(id) + item.otherTrailers, TrailerSearch(item.title, item.year, item.series))
				}
			}
			if (missing) PageButton(
				if (done) R.drawable.ic_check else R.drawable.ic_add,
				stringResource(if (adding) R.string.radarr_adding else R.string.radarr_add),
			) {
				// The button stays enabled so that it keeps the focus.
				if (!adding && !done) {
					if (item.series) choosing = true else add(null)
				}
			}
			PageButton(R.drawable.ic_watch, "Watched", if (item.trailer == null) Modifier.focusRequester(focus) else Modifier) { actions.choose(true) }
			PageButton(R.drawable.ic_block, "Not interested") { actions.choose(false) }
		}
		LaunchedEffect(focus) { focus.requestFocus() }
	}
}
