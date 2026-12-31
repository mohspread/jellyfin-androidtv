package org.jellyfin.androidtv.ui.settings.screen.home

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.*
import org.jellyfin.androidtv.ui.base.LocalTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.form.Checkbox
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.LocalRouter
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.koin.compose.koinInject

@Composable
fun SettingsRadarrScreen(sonarr: Boolean = false) {
	val repository = koinInject<RecommendationRepository>()
	val session by repository.session.collectAsState(initial = null)
	val owner = session ?: return
	val context = LocalContext.current
	key(sonarr, owner.serverId, owner.userId) {
		val store = remember { RadarrStore(context, owner, repository, sonarr) }
		val config by produceState<RadarrSettings?>(null) { value = store.settings() }
		config?.let { RadarrForm(store, it) }
	}
}

@Composable
private fun RadarrForm(store: RadarrStore, saved: RadarrSettings) {
	val scope = rememberCoroutineScope()
	val router = LocalRouter.current
	val address = remember { TextFieldState(saved.address) }
	// Editing the destination also discards any key typed for the previous one.
	val secret = remember(address.text.toString()) { TextFieldState() }
	var busy by remember { mutableStateOf(false) }
	var message by remember { mutableIntStateOf(0) }
	var choices by remember { mutableStateOf<RadarrChoices?>(null) }
	var profile by remember { mutableIntStateOf(0) }
	var folder by remember { mutableStateOf("") }

	fun save(config: RadarrSettings?) {
		if (busy) return
		busy = true
		scope.launch {
			store.save(config, secret.text.toString())
			router.back()
		}
	}

	LaunchedEffect(secret) {
		snapshotFlow { address.text to secret.text }.collect {
			choices = null
			message = 0
		}
	}

	SettingsColumn {
		item { ListSection(headingContent = { Text(stringResource(if (store.sonarr) R.string.sonarr else R.string.radarr)) }) }
		item { Text(stringResource(R.string.radarr_address), color = Color.White) }
		item {
			BasicTextField(
				state = address, lineLimits = TextFieldLineLimits.SingleLine,
				enabled = !busy, modifier = inputBorder(),
				keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
				textStyle = LocalTextStyle.current.copy(color = Color.White), cursorBrush = SolidColor(Color.White),
			)
		}
		item { Text(stringResource(R.string.radarr_key), color = Color.White) }
		item {
			BasicSecureTextField(
				state = secret, enabled = !busy, modifier = inputBorder(),
				textObfuscationMode = TextObfuscationMode.Hidden,
				keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
				textStyle = LocalTextStyle.current.copy(color = Color.White), cursorBrush = SolidColor(Color.White),
			)
		}
		item {
			ListButton(headingContent = { Text(stringResource(R.string.radarr_test)) }, enabled = !busy, onClick = {
				if (!busy) {
					busy = true
					message = R.string.loading
					choices = null
					val input = secret.text.toString()
					val server = address.text.toString()
					scope.launch {
						var result: RadarrChoices? = null
						message = radarrResult {
							result = store.test(server, input)
							R.string.radarr_connected
						}
						result?.let { options ->
							val same = radarrAddress(server).toString() == saved.address
							profile = options.profiles.keys.singleOrNull()
								?: saved.profile.takeIf { same && it in options.profiles } ?: 0
							folder = options.folders.singleOrNull()
								?: saved.folder.takeIf { same && it in options.folders }.orEmpty()
							choices = options
						}
						busy = false
					}
				}
			})
		}
		if (message != 0) item { Text(stringResource(store.message(message)), color = Color.White) }
		choices?.let { options ->
			item { ListSection(headingContent = { Text(stringResource(R.string.radarr_profile)) }) }
			options.profiles.forEach { (id, name) ->
				item {
					ListButton(onClick = { profile = id }, headingContent = { Text(name) },
						trailingContent = { Checkbox(checked = profile == id) })
				}
			}
			item { ListSection(headingContent = { Text(stringResource(R.string.radarr_root)) }) }
			options.folders.forEach { path ->
				item {
					ListButton(onClick = { folder = path }, headingContent = { Text(path) },
						trailingContent = { Checkbox(checked = folder == path) })
				}
			}
			item {
				ListButton(headingContent = { Text(stringResource(R.string.lbl_save)) },
					enabled = !busy && profile > 0 && folder.isNotEmpty(),
					onClick = { save(RadarrSettings(address.text.toString(), profile, folder)) })
			}
		}
		item {
			ListButton(headingContent = { Text(stringResource(R.string.radarr_clear)) }, enabled = !busy, onClick = { save(null) })
		}
	}
}

@Composable
private fun inputBorder(): Modifier {
	var focused by remember { mutableStateOf(false) }
	return Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
		.border(2.dp, if (focused) Color.White else Color.Gray).padding(12.dp)
}
