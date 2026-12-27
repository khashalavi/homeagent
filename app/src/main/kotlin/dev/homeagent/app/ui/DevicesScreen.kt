package dev.homeagent.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.app.device.PowerScreens
import dev.homeagent.core.lights.LightCommand
import dev.homeagent.core.power.PlugConfig
import dev.homeagent.core.power.PlugType
import dev.homeagent.core.settings.PowerSettings
import dev.homeagent.core.settings.Secret
import kotlin.math.roundToInt

@Composable
fun DevicesScreen(model: HubViewModel) {
    val settings by model.hub.settings.state.collectAsStateWithLifecycle()
    val secrets by model.hub.secrets.stored.collectAsStateWithLifecycle()
    BatterySection(model, settings.power)
    PlugSection(model, settings.power.plug, Secret.PLUG_TOKEN in secrets)
    LightsSection(model)
    PhoneSection(model, settings.power)
}

@Composable
private fun BatterySection(model: HubViewModel, power: PowerSettings) {
    val battery by model.hub.batteryReading.collectAsStateWithLifecycle()
    val plug by model.hub.plug.state.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    fun save(change: PowerSettings.() -> PowerSettings) = model.save { it.copy(power = it.power.change()) }
    Section("Battery") {
        Text(battery?.let { "${it.percent} %" } ?: "Unknown", style = MaterialTheme.typography.displaySmall)
        Hint(
            listOfNotNull(
                battery?.let { if (it.charging) "Plugged in" else "On battery" },
                when (plug.commandedOn) {
                    true -> "plug last switched on"
                    false -> "plug last switched off"
                    null -> "plug not switched yet"
                },
                plug.failures.takeIf { it > 0 }?.let { "$it failed attempts" },
            ).joinToString(", "),
        )
        SwitchRow(
            "Switch the charger automatically", power.automationEnabled,
            "On at ${power.lowPercent} %, off at ${power.highPercent} %",
            enabled = power.plug.type != PlugType.NONE || power.automationEnabled,
        ) { save { copy(automationEnabled = it) } }
        var range by remember(power.lowPercent, power.highPercent) {
            mutableStateOf(power.lowPercent.toFloat()..power.highPercent.toFloat())
        }
        RangeSlider(
            range,
            onValueChange = { range = it.start.coerceIn(5f, 50f)..it.endInclusive.coerceIn(51f, 100f) },
            valueRange = 5f..100f,
            onValueChangeFinished = {
                save { copy(lowPercent = range.start.roundToInt(), highPercent = range.endInclusive.roundToInt()) }
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val ready = power.plug.type != PlugType.NONE && !busy
            Button(onClick = { model.switchPlug(true) }, enabled = ready) { Text("Charge now") }
            OutlinedButton(onClick = { model.switchPlug(false) }, enabled = ready) { Text("Stop charging") }
        }
        Hint("These buttons act once. The limits keep applying afterwards.")
    }
}

@Composable
private fun PlugSection(model: HubViewModel, plug: PlugConfig, hasToken: Boolean) {
    fun save(change: PlugConfig.() -> PlugConfig) = model.save { it.copy(power = it.power.copy(plug = it.power.plug.change())) }
    Section("Charger plug") {
        Picker("Type", PlugType.entries, plug.type, text = {
            when (it) {
                PlugType.NONE -> "None"
                PlugType.SHELLY_GEN1 -> "Shelly, first generation"
                PlugType.SHELLY_GEN2 -> "Shelly Plus, Pro or newer"
                PlugType.HOME_ASSISTANT -> "Home Assistant (also Matter, Tuya)"
                PlugType.GENERIC_HTTP -> "HTTP request or webhook"
            }
        }) { save { copy(type = it) } }
        when (plug.type) {
            PlugType.NONE -> Hint("Choose the plug that the phone's charger is connected to.")
            PlugType.SHELLY_GEN1, PlugType.SHELLY_GEN2 -> {
                SettingField("Address", plug.url, placeholder = "192.168.1.40", keyboard = KeyboardType.Uri) { save { copy(url = it) } }
            }
            PlugType.HOME_ASSISTANT -> {
                SettingField("Home Assistant address", plug.url, placeholder = "http://192.168.1.20:8123", keyboard = KeyboardType.Uri) { save { copy(url = it) } }
                SettingField("Entity", plug.entityId, placeholder = "switch.charger") { save { copy(entityId = it) } }
                SecretField("Long-lived access token", hasToken) { model.saveSecret(Secret.PLUG_TOKEN, it) }
            }
            PlugType.GENERIC_HTTP -> {
                SettingField("Address for on", plug.url, keyboard = KeyboardType.Uri) { save { copy(url = it) } }
                SettingField("Address for off", plug.offUrl, keyboard = KeyboardType.Uri) { save { copy(offUrl = it) } }
                SwitchRow("Use POST", plug.usePost, "Webhooks usually need it. Turn it off for GET.") { save { copy(usePost = it) } }
                SecretField("Bearer token (optional)", hasToken) { model.saveSecret(Secret.PLUG_TOKEN, it) }
            }
        }
        if (plug.type != PlugType.NONE) Hint("Set the plug itself to switch on after a power cut, so the phone can recover without this app.")
    }
}

@Composable
private fun LightsSection(model: HubViewModel) {
    val settings by model.hub.settings.state.collectAsStateWithLifecycle()
    val secrets by model.hub.secrets.stored.collectAsStateWithLifecycle()
    val lights by model.lights.collectAsStateWithLifecycle()
    val failures by model.lightFailures.collectAsStateWithLifecycle()
    val bridges by model.hueBridges.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val govee = settings.govee

    Section("Philips Hue") {
        var host by remember(settings.hue.bridgeHost, bridges) {
            mutableStateOf(settings.hue.bridgeHost.ifBlank { bridges.firstOrNull().orEmpty() })
        }
        val paired = Secret.HUE_APP_KEY in secrets && settings.hue.certificateSha256.isNotBlank()
        SettingField("Bridge address", host, placeholder = "192.168.1.30") { host = it }
        Hint(if (paired) "Paired with ${settings.hue.bridgeHost}" else "Press the round button on the bridge, then tap Pair.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { model.pairHue(host) }, enabled = !busy && host.isNotBlank()) { Text(if (paired) "Pair again" else "Pair") }
            OutlinedButton(onClick = model::findHueBridges, enabled = !busy) { Text("Find bridge") }
        }
    }
    Section("Govee") {
        SwitchRow("Control over the local network", govee.lanEnabled, "Turn on LAN Control for the lamp in the Govee Home app") { on ->
            model.save { it.copy(govee = it.govee.copy(lanEnabled = on)) }
        }
        SecretField("Govee API key (optional)", Secret.GOVEE_API_KEY in secrets) { model.saveSecret(Secret.GOVEE_API_KEY, it) }
        SwitchRow("Show the assistant's state on a lamp", govee.animationEnabled) { on ->
            model.save { it.copy(govee = it.govee.copy(animationEnabled = on)) }
        }
        val candidates = lights.filter { it.provider == "Govee" }
        if (govee.animationEnabled) {
            Picker("Lamp", listOf("") + candidates.map { it.id }, govee.animationDeviceId, text = { id ->
                candidates.find { it.id == id }?.name ?: if (id.isEmpty()) "None" else "Lamp ${id.takeLast(5)}"
            }) { id -> model.save { it.copy(govee = it.govee.copy(animationDeviceId = id)) } }
            if (candidates.isEmpty()) Hint("Search for lamps below to choose one.")
        }
    }
    Section("Lamps") {
        OutlinedButton(onClick = model::loadLights, enabled = !busy) { Text("Search for lamps") }
        failures.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        lights.forEach { light ->
            ListRow(light.name, if (light.isGroup) "${light.provider} room" else light.provider) {
                TextButton(onClick = { model.act { this.lights.apply(light, LightCommand(on = true)) } }) { Text("On") }
                TextButton(onClick = { model.act { this.lights.apply(light, LightCommand(on = false)) } }) { Text("Off") }
            }
        }
    }
}

@Composable
private fun PhoneSection(model: HubViewModel, power: PowerSettings) {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(PowerScreens.isIgnoringOptimizations(context)) }
    var hook by remember { mutableStateOf(model.hub.batterySaver.isAvailable) }
    LifecycleResumeEffect(Unit) {
        exempt = PowerScreens.isIgnoringOptimizations(context)
        hook = model.hub.batterySaver.isAvailable
        onPauseOrDispose {}
    }
    Section("Phone and HyperOS") {
        SwitchRow(
            "Low-power mode", power.lowPowerMode,
            "On battery: no wake phrase, no lamp animation, and half as many background checks",
        ) { on -> model.save { it.copy(power = it.power.copy(lowPowerMode = on)) } }
        ListRow("Battery optimization", if (exempt) "Exempt, as needed" else "Android may stop the app in the background") {
            if (!exempt) TextButton(onClick = { context.open(PowerScreens.ignoreOptimizations(context)) }) { Text("Exempt") }
        }
        ListRow("Autostart", "Must be on for Home Agent, or nothing runs after a restart") {
            TextButton(onClick = { context.open(PowerScreens.hyperOsAutostart()) }) { Text("Open") }
        }
        ListRow("App settings", "Battery saver: No restrictions") {
            TextButton(onClick = { context.open(PowerScreens.appDetails(context)) }) { Text("Open") }
        }
        ListRow(
            "System battery saver",
            if (hook) "Can be switched from here" else "Apps can't switch it. Open the settings, or grant the ADB permission from the guide.",
        ) {
            if (hook) {
                TextButton(onClick = { model.act { check(batterySaver.set(true)) { "HyperOS ignored the request" } } }) { Text("On") }
                TextButton(onClick = { model.act { check(batterySaver.set(false)) { "HyperOS ignored the request" } } }) { Text("Off") }
            } else {
                TextButton(onClick = { context.open(PowerScreens.batterySaver()) }) { Text("Open") }
            }
        }
    }
}
