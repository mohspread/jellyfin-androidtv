package org.jellyfin.androidtv.ui.settings.screen.home

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.RecommendationRepository
import org.jellyfin.androidtv.ui.base.LocalTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.LocalRouter
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.koin.compose.koinInject

@Composable
fun SettingsTmdbScreen() {
	val repository = koinInject<RecommendationRepository>()
	val router = LocalRouter.current
	val scope = rememberCoroutineScope()
	// Never prefill the credential or put it in saved instance state.
	val input = remember { TextFieldState() }
	fun save() {
		scope.launch {
			repository.save(input.text.toString())
			router.back()
		}
	}
	SettingsColumn {
		item { ListSection(headingContent = { Text(stringResource(R.string.tmdb_key)) }) }
		item { Text(stringResource(R.string.tmdb_hint), color = Color.White) }
		item {
			var focused by remember { mutableStateOf(false) }
			BasicSecureTextField(
				state = input,
				modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
					.border(2.dp, if (focused) Color.White else Color.Gray).padding(12.dp),
				textObfuscationMode = TextObfuscationMode.Hidden,
				textStyle = LocalTextStyle.current.copy(color = Color.White),
				cursorBrush = SolidColor(Color.White),
				keyboardOptions = KeyboardOptions(
					keyboardType = KeyboardType.Password, autoCorrectEnabled = false,
					imeAction = ImeAction.Done, showKeyboardOnFocus = true,
				),
				onKeyboardAction = { save() },
			)
		}
		item { ListButton(headingContent = { Text(stringResource(R.string.lbl_save)) }, onClick = { save() }) }
		item { Text(stringResource(R.string.tmdb_attribution), color = Color.White) }
	}
}
