package com.music.bitchord.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.music.bitchord.desktop.icons.DesktopIcons

/**
 * Settings → Remote control: the web player server and its relay.
 *
 * The same shape as the phone fork's settings. The switch starts and
 * stops the server at once; the fields below it apply on Apply (a
 * restart of the server and its relay channels), never under a
 * running server.
 */
@Composable
internal fun DesktopRemoteControlDialog(onDismiss: () -> Unit) {
    val persistence = remember { DesktopPersistence() }
    val state by DesktopRemoteControl.state.collectAsState()
    val relayChannels by DesktopRemoteRelay.connectedChannels.collectAsState()

    var enabled by remember {
        mutableStateOf(persistence.boolean(DesktopRemoteControl.KEY_ENABLED, false))
    }
    var customPin by remember { mutableStateOf(persistence.string(DesktopRemoteControl.KEY_PIN)) }
    var pinPersistent by remember {
        mutableStateOf(persistence.boolean(DesktopRemoteControl.KEY_PIN_PERSISTENT, false))
    }
    var relayEnabled by remember {
        mutableStateOf(persistence.boolean(DesktopRemoteControl.KEY_RELAY_ENABLED, false))
    }
    var relayHost by remember {
        mutableStateOf(
            persistence.string(DesktopRemoteControl.KEY_RELAY_HOST)
                .ifBlank { DesktopRemoteControl.DEFAULT_RELAY_HOST },
        )
    }
    var relayToken by remember {
        mutableStateOf(persistence.string(DesktopRemoteControl.KEY_RELAY_TOKEN))
    }

    fun applyFields() {
        persistence.saveString(
            DesktopRemoteControl.KEY_PIN,
            customPin.filter { it.isDigit() }.take(8),
        )
        persistence.saveBoolean(DesktopRemoteControl.KEY_PIN_PERSISTENT, pinPersistent)
        persistence.saveBoolean(DesktopRemoteControl.KEY_RELAY_ENABLED, relayEnabled)
        persistence.saveString(DesktopRemoteControl.KEY_RELAY_HOST, relayHost.trim())
        persistence.saveString(DesktopRemoteControl.KEY_RELAY_TOKEN, relayToken.trim())
        if (enabled) DesktopRemoteControl.restartIfRunning()
    }

    DesktopDialogPanel(onDismiss = onDismiss, maxWidth = 920) {
        Column(desktopPanelBody(cardMax = 760.dp, cardMin = 560.dp, fill = true)) {
            val page = LocalDesktopPanelIsPage.current
            if (page) DesktopSettingsPageTitle(DesktopSettingsPage.REMOTE_CONTROL.title)
            Row(
                Modifier.fillMaxWidth()
                    .padding(
                        start = panelInset(28.dp), end = panelInset(18.dp),
                        top = if (page) 0.dp else 22.dp, bottom = 16.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    if (!page) Text(
                        "Remote control",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Control this desktop from a browser — on this network, " +
                            "or through your relay from anywhere",
                        color = DesktopSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (!LocalDesktopPanelIsPage.current) {
                    IconButton(onClick = onDismiss) { Icon(DesktopIcons.Actions.Close, "Close") }
                }
            }
            if (!LocalDesktopPanelIsPage.current) HorizontalDivider(color = DesktopCardEdge)

            Column(
                Modifier.verticalScroll(rememberScrollState())
                    .padding(horizontal = panelInset(28.dp), vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                RemoteSwitchRow(
                    title = "Remote control",
                    subtitle = when {
                        state.error != null -> state.error
                        state.running ->
                            "Open ${state.url ?: "http://localhost:${DesktopRemoteControl.PORT}"}" +
                                " · PIN ${state.pin.orEmpty()}"
                        else -> "Serve a player page any browser can open"
                    },
                    checked = enabled,
                ) { on ->
                    enabled = on
                    persistence.saveBoolean(DesktopRemoteControl.KEY_ENABLED, on)
                    if (on) DesktopRemoteControl.start() else DesktopRemoteControl.stop()
                }

                OutlinedTextField(
                    value = customPin,
                    onValueChange = { customPin = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("Remote PIN") },
                    placeholder = { Text("Blank: a fresh PIN each start") },
                    supportingText = { Text("4–8 digits. A PIN set here is always the PIN.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                RemoteSwitchRow(
                    title = "Persistent PIN",
                    subtitle = "Keep the generated PIN across restarts",
                    checked = pinPersistent,
                ) { pinPersistent = it }

                HorizontalDivider(color = DesktopCardEdge)

                RemoteSwitchRow(
                    title = "Relay via VPS",
                    subtitle = when {
                        !relayEnabled ->
                            "Dial out to your relay, so the remote works off this network"
                        relayChannels > 0 ->
                            "Connected: $relayChannels channel${if (relayChannels == 1) "" else "s"}"
                        state.running -> "Connecting…"
                        else -> "Starts with the remote"
                    },
                    checked = relayEnabled,
                ) { relayEnabled = it }
                OutlinedTextField(
                    value = relayHost,
                    onValueChange = { relayHost = it },
                    label = { Text("Relay address") },
                    placeholder = { Text(DesktopRemoteControl.DEFAULT_RELAY_HOST) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = relayToken,
                    onValueChange = { relayToken = it },
                    label = { Text("Relay token") },
                    supportingText = {
                        Text(
                            "From the relay service. Browsers open " +
                                "https://${relayHost.ifBlank { DesktopRemoteControl.DEFAULT_RELAY_HOST }}/r/<token>/",
                        )
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "One host at a time per relay token: if the phone is also " +
                        "connected to this relay, requests land on whichever host " +
                        "the relay picks.",
                    color = DesktopSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = ::applyFields) { Text("Apply") }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun RemoteSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            if (subtitle != null) {
                Text(
                    subtitle,
                    color = DesktopSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
