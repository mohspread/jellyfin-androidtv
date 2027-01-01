package org.jellyfin.androidtv.ui.settings.screen.home

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.repository.homeHost
import org.jellyfin.androidtv.data.repository.typedSubtitleAddress
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.ui.base.LocalTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.LocalRouter
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.koin.compose.koinInject

@Composable
fun SettingsSubtitleAddressScreen() {
	val preferences = koinInject<UserPreferences>()
	val router = LocalRouter.current
	val address = remember { TextFieldState(preferences[UserPreferences.arabicSubtitleAddress]) }
	var invalid by remember { mutableStateOf(false) }
	var focused by remember { mutableStateOf(false) }

	SettingsColumn {
		item { ListSection(headingContent = { Text(stringResource(R.string.arabic_subtitle_address)) }) }
		item { Text(stringResource(R.string.arabic_subtitle_address_hint), color = Color.White) }
		item {
			BasicTextField(
				state = address, lineLimits = TextFieldLineLimits.SingleLine,
				modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
					.border(2.dp, if (focused) Color.White else Color.Gray).padding(12.dp),
				keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
				textStyle = LocalTextStyle.current.copy(color = Color.White), cursorBrush = SolidColor(Color.White),
			)
		}
		item {
			ListButton(headingContent = { Text(stringResource(R.string.lbl_save)) }, onClick = {
				val typed = address.text.toString().trim()
				if (typed.isEmpty() || typedSubtitleAddress(typed)?.let { homeHost(it.host) } == true) {
					preferences[UserPreferences.arabicSubtitleAddress] = typed
					router.back()
				} else invalid = true
			})
		}
		if (invalid) item { Text(stringResource(R.string.arabic_subtitle_address_invalid), color = Color.White) }
	}
}
