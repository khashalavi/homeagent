# Architecture and limits

## What works officially, and what doesn't

| Area | Official route | Limit | What this app does |
|---|---|---|---|
| OpenRouter | Chat Completions API | `provider.only` with `allow_fallbacks: false` fails if that one provider is down | Sends exactly the configured routing and shows the error |
| Speech to text | Android `SpeechRecognizer` | Android picks the microphone. Passing in a recording (`EXTRA_AUDIO_SOURCE`) is official, but each recognizer may ignore it | Three engines to choose from: recording passed to Android, Android live, Whisper server |
| Text to speech | Android `TextToSpeech` | No choice of speaker | Writes the speech to a file and plays it on the chosen speaker |
| Bluetooth microphone | SCO or BLE Audio link | A headset can't use its microphone and play in A2DP quality at the same time | Opens the link only while recording |
| Wake phrase | None for third-party apps in low power | The low-power hotword hardware is reserved for system assistants | Records speech and checks how the transcript begins. Off by default because of the power it needs |
| Microphone in the background | Foreground service of type `microphone` | Can't be started at boot or from the background | After a reboot, the wake phrase resumes once the app has been opened |
| Philips Hue | Local API v2 | The bridge's certificate isn't signed by a public authority | Stores the certificate's fingerprint while pairing and accepts no other |
| Govee | LAN API and cloud API | Cloud requests are limited. LAN commands are never acknowledged. No official Bluetooth protocol | LAN first, cloud as the fallback. No Bluetooth control |
| Matter, Tuya plugs | Matter needs a commissioned controller, Tuya a cloud project | Neither fits in a small app | Through Home Assistant |
| Battery saver | Settings screen | Apps can't switch it | Own low-power mode, a link to the settings, and an optional ADB hook |
| SMS | `SmsManager` | Sideloaded apps may need "Allow restricted settings" first | Approved contacts only, each message confirmed |
| Telegram | Bot API | Bots can't write first, and downloads stop at 20 MB | Bot API. The server address can point to your own Bot API server, which has no download limit |
| WhatsApp | Cloud API with a business number | Outside 24 hours after the person's last message, only approved templates arrive | Cloud API, or a bridge you run yourself |
| Spotify, YouTube Music, Amazon Music | Their own apps | DRM and terms of use rule out streaming or saving their tracks here | Opens a search in the app, and only while Home Agent is on the screen |

### Unofficial routes

- **WhatsApp bridge** (for example with Baileys): against WhatsApp's terms, and the number can be blocked. This app only sends `POST {"to", "text"}` with a bearer token to an address you enter. The bridge itself isn't included.
- **Battery saver hook**: writes the internal setting `low_power`. HyperOS may ignore or reset it. The app checks the result and says so.
- **HyperOS autostart screen**: opened by its internal name, which can change with an update.

### Govee Table Lamp 2 Pro x JBL

- Govee's developer documentation lists model H6020 for the cloud API, and Home Assistant lists it for LAN control. Compare the model number on your lamp.
- LAN Control has to be switched on for the lamp in the Govee Home app.
- The assistant's state appears as color: blue for listening, purple pulsing for thinking, green pulsing for speaking, red for errors. Afterwards the lamp gets back its earlier color, brightness and power state. A running Govee scene can't be restored, because the LAN API doesn't report it.
- Over the cloud, the lamp shows one steady color per state to save requests.
- The JBL speaker is an ordinary Bluetooth speaker to Android. Pair it in the system settings and choose it under Talk > Audio. There is no Govee API for sound.

## Layout

```
core/       Plain Kotlin. Interfaces, settings and all decisions: battery policy, message
            guardrails, schedule, tool loop, wake phrase, lamp animation.
adapters/   Plain Kotlin and OkHttp. OpenRouter, Hue, Govee, plugs, Telegram, WhatsApp,
            weather, CalDAV, Whisper.
app/        Android. Audio, speech, SMS, calendar, player, foreground service, screens.
            AppContainer.kt connects everything through constructors.
```

`core` and `adapters` have no Android dependency, so their tests run on a computer in seconds.

| Interface in `core` | Implementations |
|---|---|
| `LlmClient` | `OpenRouterClient` |
| `ClipTranscriber`, `SpeechToText` | `AndroidClipTranscriber`, `AndroidLiveSpeechToText`, `WhisperTranscriber` |
| `TextToSpeech` | `AndroidTextToSpeech` |
| `AudioRouter`, `UtteranceRecorder` | `AndroidAudioRouter`, `MicRecorder` |
| `SmartPlug` | Shelly (two generations), Home Assistant, generic HTTP |
| `LightProvider`, `StatusLamp` | `HueProvider`, `GoveeProvider` |
| `MessageSender` | SMS, Telegram, WhatsApp |
| `CalendarRepository` | `DeviceCalendar`, `CalDavCalendar` |
| `WeatherProvider` | `OpenMeteoWeather` |
| `MusicPlayer`, `TrackImporter`, `StreamingConnector` | `ExoMusicPlayer`, `AndroidTrackImporter`, `AppLinkConnector` |
| `SystemBatterySaver` (in `app`) | `SecureSettingsBatterySaver` |

## Decisions worth knowing

**Reasoning.** Each assistant message is stored and sent back as the original JSON, so `reasoning_details` stays unchanged, including fields this app doesn't know. That is also why responses aren't streamed. Changing the model starts a new conversation, because reasoning blocks can be signed for one model.

**Battery.** On at 15 % or below, off at 80 % or above, and nothing in between. Opposite commands are at least 60 seconds apart. If a command has no effect on charging, it is repeated after 5 minutes. If the plug doesn't answer, the app tries again after 30 seconds, then waits longer each time up to 15 minutes, and warns after the third failure.

**Messages.** The model names a contact and never supplies a number. Every message needs a tap on the phone within 60 seconds. Messages attached to a reminder are confirmed when the reminder is created. There is an hourly limit of 10.

**Reminders with a message.** If the network is down, sending is tried three times. If the app is killed in the seconds between the reminder and the sending, the message is lost rather than sent twice.

**Unencrypted HTTP.** Shelly plugs need it, and Android can only allow it for the whole app. The HTTP client therefore refuses it for any address outside the local network.

**Secrets.** Encrypted with AES-256-GCM under a key in the Android Keystore. Google has deprecated `EncryptedSharedPreferences`.

**Android versions.** Minimum 33, because the 13T shipped with Android 13. Target 36: from target 37, Android requires a separate permission for the local network and stricter rules for background sound. Both have to be handled before raising it.

**iCloud.** Build output goes to `build.nosync` folders. iCloud otherwise leaves conflict copies such as `File 2.class` in projects under Documents, and the build fails.

## Phases

1. Core: contracts, storage, OpenRouter client, tool loop
2. Voice: routing, recording, speech engines, console
3. Power and lights: battery automation, plugs, Hue, Govee
4. Messages, calendar and music
5. Screens, reminders, logs, boot behavior
