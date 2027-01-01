package org.jellyfin.androidtv.ui.playback.rating

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.service.BackgroundService
import org.jellyfin.androidtv.ui.background.AppBackground
import org.jellyfin.androidtv.ui.base.Icon
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.composable.AsyncImage
import org.jellyfin.androidtv.ui.composable.modifier.overscan
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.util.apiclient.getUrl
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

class MovieRatingFragment : Fragment() {
	companion object {
		const val ITEM = "item_id"
		const val FOLLOW_UP = "follow_up"
		const val NEXT_ITEM = "next_item_id"
	}

	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?,
	) = content {
		val model = koinViewModel<MovieRatingViewModel>()
		val navigation = koinInject<NavigationRepository>()
		val state by model.state.collectAsState()
		BackHandler { model.skip() }

		LaunchedEffect(model) { model.load(arguments?.getString(ITEM)?.toUUIDOrNull(), arguments) }
		LaunchedEffect(state.finished) {
			if (model.consumeExit()) {
				if (state.saved) Toast.makeText(requireContext(), R.string.trakt_rating_saved, Toast.LENGTH_SHORT).show()
				leave(navigation)
			}
		}

		MovieRatingScreen(state, model)
	}

	private fun leave(navigation: NavigationRepository) {
		val next = arguments?.getString(NEXT_ITEM)?.toUUIDOrNull()
		val destination = when (arguments?.getString(FOLLOW_UP)) {
			RatingFollowUp.STILL_WATCHING.name -> next?.let { Destinations.stillWatching(it) }
			RatingFollowUp.NEXT_UP.name -> next?.let { Destinations.nextUp(it) }
			RatingFollowUp.PLAY_NEXT.name -> Destinations.videoPlayer(0)
			else -> null
		}
		if (destination != null) navigation.navigate(destination, true)
		else if (!navigation.goBack()) navigation.reset(Destinations.home)
	}
}

@Composable
private fun MovieRatingScreen(state: MovieRatingState, model: MovieRatingViewModel) {
	val api = koinInject<ApiClient>()
	val background = koinInject<BackgroundService>()
	val item = state.item
	val skipFocus = remember { FocusRequester() }
	LaunchedEffect(item) {
		if (item == null) skipFocus.requestFocus()
		else item.movie?.let { background.setBackground(it) }
	}

	Box(Modifier.fillMaxSize().onPreviewKeyEvent {
		model.onInput()
		false
	}) {
		AppBackground()
		Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
		item?.logo?.let { logo ->
			AsyncImage(
				modifier = Modifier.overscan().height(75.dp),
				url = logo.getUrl(api),
				blurHash = logo.blurHash,
				aspectRatio = logo.aspectRatio ?: 1f,
			)
		}
		Column(
			modifier = Modifier.align(Alignment.BottomCenter).overscan(),
			horizontalAlignment = Alignment.CenterHorizontally,
			verticalArrangement = Arrangement.spacedBy(12.dp),
		) {
			Text(stringResource(R.string.trakt_rating_heading), color = Color.White, fontSize = 34.sp)
			if (item != null) {
				Text(item.title, color = Color.White, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
				RatingStars(model::submit)
			}
			val message = if (state.submitting) R.string.trakt_rating_saving else state.error
			if (message != null) Text(stringResource(message), color = Color.White)
			Button(onClick = model::skip, modifier = Modifier.focusRequester(skipFocus)) {
				Text(stringResource(R.string.segment_action_skip))
			}
		}
	}
}

@Composable
private fun RatingStars(onSubmit: (Int) -> Unit) {
	val initialFocus = remember { FocusRequester() }
	var selected by remember { mutableIntStateOf(7) }
	var focused by remember { mutableIntStateOf(0) }
	Row {
		for (rating in 1..10) {
			Icon(
				painter = painterResource(R.drawable.ic_star),
				contentDescription = stringResource(R.string.trakt_rating_star, rating),
				tint = if (rating <= selected) Color.Yellow else Color.Gray,
				modifier = Modifier
					.size(48.dp)
					.then(if (rating == 7) Modifier.focusRequester(initialFocus) else Modifier)
					.onFocusChanged {
						if (it.isFocused) {
							selected = rating
							focused = rating
						} else if (focused == rating) focused = 0
					}
					.border(2.dp, if (focused == rating) Color.White else Color.Transparent, CircleShape)
					.clickable { onSubmit(rating) }
					.padding(5.dp),
			)
		}
	}
	Text(stringResource(R.string.trakt_rating_value, selected), color = Color.White, fontSize = 24.sp)
	LaunchedEffect(initialFocus) { initialFocus.requestFocus() }
}
