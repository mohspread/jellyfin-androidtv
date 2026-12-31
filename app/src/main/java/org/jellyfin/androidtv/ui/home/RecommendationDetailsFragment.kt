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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.RadarrStore
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import org.jellyfin.androidtv.ui.TrailerActivity
import org.jellyfin.androidtv.ui.base.JellyfinTheme
import org.jellyfin.androidtv.ui.base.ProvideTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.composable.AsyncImage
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
					value = if (movie.series) args.getBoolean("known") else repository.missing(owner, movie)
				}
				ProvideTextStyle(JellyfinTheme.typography.default.copy(color = Color.White)) {
					Details(movie, missing, remember { RadarrStore(requireContext(), owner, repository) })
				}
			}
		}
	}

	@Composable
	private fun Details(item: Recommendation, missing: Boolean, radarr: RadarrStore) {
		val scope = rememberCoroutineScope()
		var status by remember { mutableIntStateOf(0) }
		val adding = status == R.string.radarr_adding
		val done = status == R.string.radarr_added || status == R.string.radarr_exists
		val focus = remember { FocusRequester() }
		Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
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
					if (missing) Text(stringResource(R.string.rec_missing), Modifier.background(Color.DarkGray).padding(6.dp))
					item.overview?.let { Text(it, maxLines = 6, overflow = TextOverflow.Ellipsis) }
					Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
						item.trailer?.let { id ->
							Button(onClick = { TrailerActivity.open(requireContext(), id) }, modifier = Modifier.focusRequester(focus)) {
								Text(stringResource(R.string.lbl_trailer))
							}
						}
						Button(onClick = { navigation.goBack() }, modifier = if (item.trailer == null) Modifier.focusRequester(focus) else Modifier) {
							Text(stringResource(R.string.rec_back))
						}
						if (missing && !item.series) {
							Button(enabled = !adding && !done, onClick = {
								if (status == R.string.radarr_adding) return@Button
								status = R.string.radarr_adding
								scope.launch { status = radarr.add(item.tmdb) }
							}) {
								Text(stringResource(if (adding) R.string.radarr_adding else R.string.radarr_add))
							}
						}
					}
					if (status != 0 && !adding) Text(stringResource(status))
				}
			}
		}
		LaunchedEffect(focus) { focus.requestFocus() }
	}
}
