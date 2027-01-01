package org.jellyfin.androidtv.ui.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.RadarrStore
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import org.jellyfin.androidtv.data.repository.SeasonChoice
import org.jellyfin.androidtv.ui.StreamTrailerActivity
import org.jellyfin.androidtv.ui.base.JellyfinTheme
import org.jellyfin.androidtv.ui.base.ProvideTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.composable.AsyncImage
import org.jellyfin.androidtv.ui.browsing.composable.inforow.InfoRowCriticRating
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
				val missing by produceState(false, movie) {
					value = repository.missing(owner, movie)
				}
				ProvideTextStyle(JellyfinTheme.typography.default.copy(color = Color.White)) {
					Details(movie, missing, remember { RecommendationActions(this@RecommendationDetailsFragment, owner, movie, true) }, remember { RadarrStore(requireContext(), owner, repository, movie.series) })
				}
			}
		}
	}

	@Composable
	private fun Details(item: Recommendation, missing: Boolean, actions: RecommendationActions, store: RadarrStore) {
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
		Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent {
			val key = it.nativeKeyEvent
			if (key.keyCode != android.view.KeyEvent.KEYCODE_MENU) false else {
				if (key.action == android.view.KeyEvent.ACTION_UP) actions.menu()
				true
			}
		}, contentAlignment = Alignment.Center) {
			item.backdrop?.let {
				AsyncImage(Modifier.fillMaxSize(), "https://image.tmdb.org/t/p/w1280$it", scaleType = ImageView.ScaleType.CENTER_CROP)
			}
			Row(
				Modifier.fillMaxSize().background(Color.Black.copy(alpha = .7f)).padding(48.dp),
				horizontalArrangement = Arrangement.spacedBy(32.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				AsyncImage(Modifier.size(180.dp, 270.dp).background(Color.DarkGray), item.poster?.let { "https://image.tmdb.org/t/p/w342$it" })
				Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
					Text(listOfNotNull(item.title, item.year).joinToString("  "), fontSize = 26.sp, maxLines = 2)
					item.imdb?.let { id ->
						val ratings by remember(id) { repository.ratings(listOf(id)) }.collectAsState(emptyMap())
						val values = ratings[id]
						val critics = values?.tomatoes?.removeSuffix("%")?.toFloatOrNull()
						if (values?.imdb != null || critics != null) Row(
							Modifier.height(22.dp),
							horizontalArrangement = Arrangement.spacedBy(16.dp),
							verticalAlignment = Alignment.CenterVertically,
						) {
							values?.imdb?.let { Text(stringResource(R.string.rating_imdb, it), color = Color.White, maxLines = 1) }
							critics?.let { InfoRowCriticRating(it / 100f) }
						}
					}
					item.because?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
					if (missing) Text(stringResource(R.string.rec_missing), Modifier.background(Color.DarkGray).padding(6.dp))
					item.overview?.let { Text(it, Modifier.weight(1f, fill = false), maxLines = 6, overflow = TextOverflow.Ellipsis) }
					Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
						item.trailer?.let { id ->
							Button(onClick = { StreamTrailerActivity.open(requireContext(), id) }, modifier = Modifier.focusRequester(focus)) {
								Text(stringResource(R.string.lbl_trailer))
							}
						}
						Button(onClick = { navigation.goBack() }, modifier = if (item.trailer == null) Modifier.focusRequester(focus) else Modifier) {
							Text(stringResource(R.string.rec_back))
						}
						if (missing) {
							Button(enabled = !adding && !done, onClick = {
								if (item.series) choosing = true else add(null)
							}) {
								Text(stringResource(if (adding) R.string.radarr_adding else R.string.radarr_add))
							}
						}
					}
					Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
						Button(onClick = { actions.choose(true) }) { Text("Mark as watched") }
						Button(onClick = { actions.choose(false) }) { Text("Not interested") }
					}
					if (status != 0 && !adding) Text(stringResource(store.message(status)))
				}
			}
		}
		LaunchedEffect(focus) { focus.requestFocus() }
	}
}
