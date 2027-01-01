package org.jellyfin.androidtv.ui.settings.screen.home

import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.form.Checkbox
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.LocalRouter
import org.jellyfin.androidtv.ui.navigation.focus.focusKey
import org.jellyfin.androidtv.ui.settings.Routes
import org.jellyfin.androidtv.ui.settings.compat.rememberPreference
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.koin.compose.koinInject

@Composable
fun SettingsRecommendationsScreen() {
	val router = LocalRouter.current
	val context = LocalContext.current
	val scope = rememberCoroutineScope()
	val repository = koinInject<RecommendationRepository>()
	val preferences = koinInject<UserPreferences>()
	val session by repository.session.collectAsState(null)
	val revision by repository.keyRevision.collectAsState()
	fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

	SettingsColumn {
		item {
			ListSection(
				overlineContent = { Text(stringResource(R.string.settings).uppercase()) },
				headingContent = { Text(stringResource(R.string.recommendation_settings)) },
			)
		}
		item {
			var enabled by rememberPreference(preferences, UserPreferences.showRecommendations)
			ListButton(
				headingContent = { Text(stringResource(R.string.show_recommendations)) },
				trailingContent = { Checkbox(checked = enabled) },
				onClick = { enabled = !enabled },
				modifier = Modifier.focusKey("show_recommendations"),
			)
		}
		item {
			var separate by rememberPreference(preferences, UserPreferences.separateRecommendations)
			ListButton(
				headingContent = { Text(stringResource(R.string.separate_recommendations)) },
				captionContent = { Text(stringResource(R.string.separate_recommendations_description)) },
				trailingContent = { Checkbox(checked = separate) },
				onClick = { separate = !separate },
				modifier = Modifier.focusKey("separate_recommendations"),
			)
		}
		item {
			var outside by rememberPreference(preferences, UserPreferences.searchOutsideLibrary)
			ListButton(
				headingContent = { Text(stringResource(R.string.search_outside_library_setting)) },
				captionContent = { Text(stringResource(R.string.search_outside_library_description)) },
				trailingContent = { Checkbox(checked = outside) },
				onClick = { outside = !outside },
				modifier = Modifier.focusKey("search_outside_library"),
			)
		}
		item {
			val excluded by produceState(emptySet<String>(), session) { value = session?.let { repository.languages(it) }.orEmpty() }
			ListButton(
				headingContent = { Text("Languages to leave out") },
				captionContent = { Text(excludedLanguages.filterKeys { it in excluded }.values.joinToString(", ").ifEmpty { "None" }, maxLines = 1) },
				onClick = { router.push(Routes.RECOMMENDATION_LANGUAGES) },
				modifier = Modifier.focusKey(Routes.RECOMMENDATION_LANGUAGES),
			)
		}
		item {
			ListButton(headingContent = { Text("Refresh now") }, onClick = {
				repository.refreshNow()
				toast("Refreshing recommendations")
			})
		}
		item {
			ListButton(headingContent = { Text("Show hidden titles again") }, onClick = {
				val owner = session
				if (owner != null) scope.launch {
					toast(if (repository.configure(owner, "hidden", emptySet())) "Hidden titles restored" else "Could not save")
				}
			})
		}

		item { ListSection(headingContent = { Text("Trakt") }) }
		item {
			val status by produceState("", session, revision) {
				value = session?.let { owner -> withContext(Dispatchers.IO) { repository.account(owner).state().message } }.orEmpty()
			}
			ListButton(
				headingContent = { Text("Trakt account") },
				captionContent = { Text(status) },
				onClick = { router.push(Routes.TRAKT) },
				modifier = Modifier.focusKey(Routes.TRAKT),
			)
		}
		item {
			var enabled by rememberPreference(preferences, UserPreferences.traktRatingPromptEnabled)
			ListButton(
				headingContent = { Text(stringResource(R.string.trakt_rating_setting)) },
				captionContent = { Text(stringResource(R.string.trakt_rating_description)) },
				trailingContent = { Checkbox(checked = enabled) },
				onClick = { enabled = !enabled },
				modifier = Modifier.focusKey("trakt_rating_prompt_enabled"),
			)
		}

		item { ListSection(headingContent = { Text(stringResource(R.string.subtitle_settings)) }) }
		item {
			var enabled by rememberPreference(preferences, UserPreferences.arabicSubtitleBadge)
			ListButton(
				headingContent = { Text(stringResource(R.string.arabic_subtitle_setting)) },
				captionContent = { Text(stringResource(R.string.arabic_subtitle_description)) },
				trailingContent = { Checkbox(checked = enabled) },
				onClick = { enabled = !enabled },
				modifier = Modifier.focusKey("arabic_subtitle_badge"),
			)
		}
		item {
			val address by rememberPreference(preferences, UserPreferences.arabicSubtitleAddress)
			ListButton(
				headingContent = { Text(stringResource(R.string.arabic_subtitle_address)) },
				captionContent = { Text(address.ifEmpty { stringResource(R.string.arabic_subtitle_address_default) }, maxLines = 1) },
				onClick = { router.push(Routes.SUBTITLE_ADDRESS) },
				modifier = Modifier.focusKey(Routes.SUBTITLE_ADDRESS),
			)
		}

		item { ListSection(headingContent = { Text(stringResource(R.string.add_to_library_settings)) }) }
		item {
			ListButton(
				headingContent = { Text(stringResource(R.string.radarr)) },
				onClick = { router.push(Routes.RADARR) },
				modifier = Modifier.focusKey(Routes.RADARR),
			)
		}
		item {
			ListButton(
				headingContent = { Text(stringResource(R.string.sonarr)) },
				onClick = { router.push(Routes.SONARR) },
				modifier = Modifier.focusKey(Routes.SONARR),
			)
		}

		item { ListSection(headingContent = { Text(stringResource(R.string.service_keys)) }) }
		item { KeyButton(repository, R.string.tmdb_key, Routes.TMDB, omdb = false) }
		item { KeyButton(repository, R.string.omdb_key, Routes.OMDB, omdb = true) }
	}
}

@Composable
private fun KeyButton(repository: RecommendationRepository, title: Int, route: String, omdb: Boolean) {
	val router = LocalRouter.current
	val configured by produceState(false) { value = repository.configured(omdb) }
	ListButton(
		headingContent = { Text(stringResource(title)) },
		captionContent = { Text(stringResource(if (configured) R.string.tmdb_set else R.string.tmdb_unset)) },
		onClick = { router.push(route) },
		modifier = Modifier.focusKey(route),
	)
}

@Composable
fun SettingsRecommendationLanguagesScreen() {
	val context = LocalContext.current
	val scope = rememberCoroutineScope()
	val repository = koinInject<RecommendationRepository>()
	val session by repository.session.collectAsState(null)
	val owner = session ?: return
	var excluded by remember(owner) { mutableStateOf(emptySet<String>()) }
	LaunchedEffect(owner) { excluded = repository.languages(owner) }

	SettingsColumn {
		item {
			ListSection(
				overlineContent = { Text(stringResource(R.string.recommendation_settings).uppercase()) },
				headingContent = { Text("Languages to leave out") },
			)
		}
		for ((code, language) in excludedLanguages) item {
			ListButton(
				headingContent = { Text(language) },
				trailingContent = { Checkbox(checked = code in excluded) },
				onClick = {
					excluded = if (code in excluded) excluded - code else excluded + code
					scope.launch {
						if (!repository.configure(owner, "languages", excluded)) {
							excluded = repository.languages(owner)
							Toast.makeText(context, "Could not save", Toast.LENGTH_SHORT).show()
						}
					}
				},
			)
		}
	}
}

private val excludedLanguages = mapOf(
	"hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu", "ml" to "Malayalam", "kn" to "Kannada",
	"bn" to "Bengali", "pa" to "Punjabi", "mr" to "Marathi", "ur" to "Urdu", "ar" to "Arabic",
	"tr" to "Turkish", "ko" to "Korean", "ja" to "Japanese", "zh" to "Chinese", "es" to "Spanish",
	"fr" to "French", "de" to "German", "en" to "English",
)
