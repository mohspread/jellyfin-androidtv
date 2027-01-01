package org.jellyfin.androidtv.ui.composable

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.SubtitleState
import org.jellyfin.androidtv.data.repository.SubtitleStatus
import org.jellyfin.androidtv.data.repository.subtitleAddress
import org.jellyfin.androidtv.data.repository.videoFileName
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.ui.base.Icon
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.compose.koinInject

/**
 * The state of the Arabic subtitles for the video at [path], or null when there is nothing to show.
 * Asked again each time the page comes back, and given up when it closes.
 */
@Composable
internal fun rememberSubtitleState(path: String?): SubtitleState? {
	val name = videoFileName(path) ?: return null
	// Never show one video's answer on another.
	return key(name) { askSubtitleState(name) }
}

@Composable
private fun askSubtitleState(name: String): SubtitleState? {
	val api = koinInject<ApiClient>()
	val preferences = koinInject<UserPreferences>()
	val status = koinInject<SubtitleStatus>()
	val lifecycle = LocalLifecycleOwner.current.lifecycle
	val state by produceState<SubtitleState?>(null, lifecycle) {
		lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
			val address = if (!preferences[UserPreferences.arabicSubtitleBadge]) null
			else subtitleAddress(preferences[UserPreferences.arabicSubtitleAddress], api.baseUrl)
			value = address?.let { status.state(it, name) }
		}
	}
	return state
}

/** Information only, in the style of the "Movie" badge. It never takes the focus. */
@Composable
internal fun SubtitleBadge(state: SubtitleState) {
	val description = stringResource(
		when (state) {
			SubtitleState.READY -> R.string.arabic_subtitles_ready
			SubtitleState.CHECKING -> R.string.arabic_subtitles_checking
			SubtitleState.NONE -> R.string.arabic_subtitles_none
		}
	)
	// As high as the "Movie" badge, whatever height the Arabic font asks for, so that nothing moves.
	val height = with(LocalDensity.current) { 14.sp.toDp() } + 2.dp
	Row(
		Modifier
			.clearAndSetSemantics { contentDescription = description }
			.alpha(if (state == SubtitleState.NONE) .5f else 1f)
			.height(height)
			.border(1.dp, Color.White.copy(alpha = .4f), RoundedCornerShape(4.dp))
			.padding(horizontal = 7.dp),
		horizontalArrangement = Arrangement.spacedBy(5.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		// This drawing has no margin of its own, so a smaller height matches the other icons.
		BadgeIcon(R.drawable.ic_closed_caption, Modifier.size(14.dp, 12.dp))
		Text(
			stringResource(if (state == SubtitleState.NONE) R.string.arabic_subtitles_missing_badge else R.string.arabic_subtitles_badge),
			color = Color.White, fontSize = 12.sp, maxLines = 1, softWrap = false,
		)
		when (state) {
			SubtitleState.READY -> BadgeIcon(R.drawable.ic_check)
			SubtitleState.CHECKING -> BadgeIcon(R.drawable.ic_time)
			SubtitleState.NONE -> Unit
		}
	}
}

@Composable
private fun BadgeIcon(icon: Int, modifier: Modifier = Modifier.size(14.dp)) =
	Icon(painterResource(icon), contentDescription = null, modifier = modifier, tint = Color.White)
