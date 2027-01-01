package org.jellyfin.androidtv.ui.playback.rating

import android.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import org.jellyfin.androidtv.auth.repository.Session
import org.jellyfin.androidtv.data.repository.Recommendation
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.navigation.NavigationAction
import org.jellyfin.androidtv.ui.navigation.fragmentDestination
import org.jellyfin.sdk.model.api.BaseItemKind
import org.koin.android.ext.android.inject
import java.util.UUID

internal fun FragmentActivity.confirmSeries(series: Boolean, mark: () -> Unit) {
	if (!series) return mark()
	AlertDialog.Builder(this).setMessage("Mark the whole series as watched?")
		.setPositiveButton(android.R.string.ok) { _, _ -> mark() }
		.setNegativeButton(android.R.string.cancel, null).show()
}

internal fun FragmentActivity.promptRating(
	type: BaseItemKind,
	id: UUID?,
	replace: Boolean = false,
	external: Recommendation? = null,
	owner: Session? = null,
): Boolean {
	val prefs by inject<UserPreferences>()
	val navigation by inject<NavigationRepository>()
	if (!shouldRateMark(prefs[UserPreferences.traktRatingPromptEnabled], type, true, true)) return false
	val pending = navigation.currentAction.replayCache.lastOrNull() as? NavigationAction.NavigateFragment
	if (pending?.destination?.fragment == MovieRatingFragment::class) return false
	if (supportFragmentManager.fragments.any { it is MovieRatingFragment && it.isVisible }) return false
	val destination = if (id != null) Destinations.rateMovie(id, RatingFollowUp.CLOSE, null)
	else fragmentDestination<MovieRatingFragment> {
		putString("server", owner?.serverId.toString())
		putString("user", owner?.userId.toString())
		putBoolean("series", type == BaseItemKind.SERIES)
		putInt("tmdb", checkNotNull(external).tmdb)
		putString("title", external.title)
	}
	navigation.navigate(destination, replace)
	return true
}
