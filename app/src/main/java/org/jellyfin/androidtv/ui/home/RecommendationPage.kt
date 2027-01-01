package org.jellyfin.androidtv.ui.home

import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.Ratings
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.data.repository.SubtitleState
import org.jellyfin.androidtv.ui.base.Icon
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.base.button.ButtonDefaults
import org.jellyfin.androidtv.ui.browsing.composable.inforow.CRITIC_RATING_FRESH
import org.jellyfin.androidtv.ui.composable.AsyncImage
import org.jellyfin.androidtv.ui.composable.SubtitleBadge
import kotlin.math.roundToInt

private val Background = Color(0xFF0B0B10)
private val Accent = Color(0xFF8FD3F5)
private val Muted = Color(0xFFD0D0D8)

@Composable
internal fun RecommendationPage(
	item: Recommendation,
	rating: Ratings?,
	message: String?,
	modifier: Modifier = Modifier,
	subtitles: SubtitleState? = null,
	buttons: @Composable RowScope.() -> Unit,
) = Box(modifier.fillMaxSize().background(Background)) {
	item.backdrop?.let {
		AsyncImage(Modifier.fillMaxSize(), "https://image.tmdb.org/t/p/w1280$it", scaleType = ImageView.ScaleType.CENTER_CROP)
	}
	// Dark behind the text, clear on the right.
	Box(Modifier.fillMaxSize()
		.background(Brush.horizontalGradient(0f to Background, .32f to Background.copy(alpha = .95f), .58f to Background.copy(alpha = .65f), .9f to Color.Transparent))
		.background(Brush.verticalGradient(.55f to Color.Transparent, 1f to Background)))
	Row(
		Modifier.fillMaxSize().padding(48.dp),
		horizontalArrangement = Arrangement.spacedBy(32.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		AsyncImage(
			Modifier.size(170.dp, 255.dp).clip(RoundedCornerShape(10.dp)).background(Color.DarkGray),
			item.poster?.let { "https://image.tmdb.org/t/p/w342$it" },
			scaleType = ImageView.ScaleType.CENTER_CROP,
		)
		Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
			Text(item.title, fontSize = 32.sp, lineHeight = 38.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
			Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
				Text(
					if (item.series) "Series" else "Movie",
					Modifier.border(1.dp, Color.White.copy(alpha = .4f), RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 1.dp),
					fontSize = 12.sp,
				)
				Text(item.facts, Modifier.weight(1f, fill = false), color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
				subtitles?.let { SubtitleBadge(it) }
			}
			val critics = rating?.tomatoes?.removeSuffix("%")?.toFloatOrNull()
			if (rating?.imdb != null || critics != null) Row(
				Modifier.height(22.dp),
				horizontalArrangement = Arrangement.spacedBy(18.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				rating?.imdb?.let { IconText(R.drawable.ic_star, "$it IMDb", Color(0xFFF5C518), Color.White) }
				critics?.let {
					val icon = if (it / 100f >= CRITIC_RATING_FRESH) R.drawable.ic_rt_fresh else R.drawable.ic_rt_rotten
					IconText(icon, "${it.roundToInt()}%", Color.Unspecified, Color.White, stringResource(R.string.lbl_critic_rating))
				}
			}
			item.because?.let { IconText(R.drawable.ic_heart, it, Accent, Accent) }
			item.overview?.let {
				Text(it, Modifier.weight(1f, fill = false).widthIn(max = 540.dp), fontSize = 14.sp, lineHeight = 21.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
			}
			Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), content = buttons)
			message?.let { Text(it, color = Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
		}
	}
}

@Composable
private fun IconText(@DrawableRes icon: Int, text: String, tint: Color, color: Color, description: String? = null) =
	Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
		Icon(painterResource(icon), contentDescription = description, modifier = Modifier.size(18.dp), tint = tint)
		Text(text, Modifier.widthIn(max = 540.dp), color = color, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
	}

@Composable
internal fun PageButton(@DrawableRes icon: Int, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Button(
	onClick = onClick,
	modifier = modifier,
	colors = ButtonDefaults.colors(
		containerColor = Color.White.copy(alpha = .15f),
		contentColor = Color.White,
		focusedContainerColor = Color.White,
		focusedContentColor = Color(0xFF111111),
	),
) {
	Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
	Spacer(Modifier.width(8.dp))
	Text(label, fontSize = 14.sp, maxLines = 1)
}
