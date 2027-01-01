package org.jellyfin.androidtv.ui.settings.screen.home

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.jellyfin.androidtv.data.repository.*
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.koin.compose.koinInject

@Composable
fun SettingsTraktScreen() {
	val repository = koinInject<RecommendationRepository>()
	val owner by repository.session.collectAsState(null)
	val session = owner ?: return
	key(session.serverId, session.userId) {
		val account = remember { repository.account(session) }
		val client = remember { TextFieldState() }
		val redirect = remember { TextFieldState() }
		val scope = rememberCoroutineScope()
		var status by remember { mutableStateOf("") }
		var code by remember { mutableStateOf("") }
		var busy by remember { mutableStateOf(false) }
		var connected by remember { mutableStateOf(false) }
		val revision by repository.keyRevision.collectAsState()
		LaunchedEffect(account, revision) {
			val state = withContext(Dispatchers.IO) { account.state() }
			status = state.message
			connected = state == LoginState.ON
		}
		fun change() {
			if (busy) return
			busy = true
			val id = client.text.toString().trim()
			val uri = redirect.text.toString().trim().ifEmpty { "urn:ietf:wg:oauth:2.0:oob" }
			status = "Please wait…"
			scope.launch {
				try {
					val result = withContext(Dispatchers.IO) {
						if (connected) {
							account.disconnect()
							LoginState.OFF
						} else account.connect(id, uri) { url, user ->
							withContext(Dispatchers.Main) {
								status = "Visit $url and enter"
								code = user
							}
						}
					}
					connected = result == LoginState.ON
					status = result.message
				} catch (e: CancellationException) {
					throw e
				} catch (_: Exception) {
					status = LoginState.ERROR.message
				} finally {
					busy = false
					code = ""
				}
			}
		}
		SettingsColumn {
			item { ListSection(headingContent = { Text("Trakt") }) }
			item { Text("Uses Trakt but is not endorsed or certified by Trakt", color = Color.White) }
			item { Text(status, color = Color.White) }
			if (code.isNotEmpty()) item { Text(code, fontSize = 36.sp, color = Color.White) }
			if (!connected && !busy) {
				item { Text("Client ID") }
				item { CredentialField(client) { change() } }
				item { Text("Registered redirect URI (leave blank for urn:ietf:wg:oauth:2.0:oob)") }
				item { CredentialField(redirect) { change() } }
			}
			item { ListButton(headingContent = { Text(if (connected) "Disconnect" else "Connect") }, onClick = { change() }) }
		}
	}
}
