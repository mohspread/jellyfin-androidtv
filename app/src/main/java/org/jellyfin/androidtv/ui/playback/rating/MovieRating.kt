package org.jellyfin.androidtv.ui.playback.rating

import org.jellyfin.sdk.model.api.BaseItemKind

enum class RatingFollowUp { CLOSE, STILL_WATCHING, NEXT_UP, PLAY_NEXT }

fun shouldRateMovie(
	enabled: Boolean,
	type: BaseItemKind,
	completed: Boolean,
	position: Long,
	duration: Long,
): Boolean = enabled && type == BaseItemKind.MOVIE &&
	(completed || (duration > 0 && position >= duration - duration / 10))

internal fun shouldRateMark(enabled: Boolean, type: BaseItemKind, marked: Boolean, succeeded: Boolean) =
	enabled && marked && succeeded && (type == BaseItemKind.MOVIE || type == BaseItemKind.SERIES)
