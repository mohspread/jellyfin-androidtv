package org.jellyfin.androidtv.ui.home

import android.app.AlertDialog
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.auth.repository.Session
import org.jellyfin.androidtv.data.repository.*
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.playback.rating.confirmSeries
import org.jellyfin.androidtv.ui.playback.rating.promptRating
import org.jellyfin.sdk.model.api.BaseItemKind
import org.koin.android.ext.android.inject
import java.util.UUID

internal class RecommendationActions(
	private val fragment: Fragment,
	private val owner: Session,
	private val item: Recommendation,
	private val details: Boolean,
	private val moveFocus: () -> Unit = {},
) {
	private val repository by fragment.inject<RecommendationRepository>()
	private val mutations by fragment.inject<ItemMutationRepository>()
	private val navigation by fragment.inject<NavigationRepository>()
	private var busy = false

	fun menu() {
		if (busy || !fragment.isAdded) return
		AlertDialog.Builder(fragment.requireContext()).setTitle(item.title)
			.setItems(arrayOf("Mark as watched", "Not interested")) { _, index -> choose(index == 0) }.show()
	}

	fun choose(watched: Boolean) {
		if (busy || !fragment.isAdded) return
		val activity = fragment.requireActivity()
		activity.confirmSeries(watched && item.series) {
			if (busy || !fragment.isAdded || !repository.active(owner)) return@confirmSeries
			busy = true
			fragment.viewLifecycleOwner.lifecycleScope.launch {
				var id: UUID? = null
				var message = "Could not save. Please try again."
				val saved = try {
					repository.act(owner, item, watched) {
						moveFocus()
						if (!watched) return@act repository.hide(owner, item)
						val match = repository.match(owner, item) ?: return@act false
						id = match.id
						val libraryId = match.id
						if (!repository.active(owner)) return@act false
						if (libraryId != null) mutations.setPlayed(libraryId, true).played
						else when (repository.sync(owner, item)) {
							RatingResult.SUCCESS -> true
							RatingResult.ACCOUNT_NOT_LINKED -> {
								message = "Connect Trakt in Settings → Recommendations & Trakt to mark titles outside your library."
								false
							}
							else -> false
						}
					}
				} catch (e: CancellationException) {
					throw e
				} catch (_: Exception) {
					false
				} finally {
					busy = false
				}
				if (!repository.active(owner)) return@launch
				if (!saved) {
					Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
					return@launch
				}
				val type = if (item.series) BaseItemKind.SERIES else BaseItemKind.MOVIE
				if (watched && activity.promptRating(type, id, details, item, owner)) return@launch
				if (details) navigation.goBack()
			}
		}
	}
}
