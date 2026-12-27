# Home Agent

An Android app that turns a spare phone into a voice assistant for one room. It was made for a Xiaomi 13T.

It answers through OpenRouter and can set timers, alarms and reminders, control Hue and Govee lamps, read and add calendar events, send messages to approved contacts and play your own music. It also switches a smart plug so that the battery stays between 15 and 80 %.

- [Architecture and limits](docs/ARCHITECTURE.md): what the connected services allow, and how the code is organized
- [Xiaomi 13T setup](docs/SETUP-XIAOMI-13T.md): checklist and testing order

## Build

You need JDK 21 and the Android SDK with platform 37.2. Android Studio brings both.

```
./gradlew :app:assembleDebug
./gradlew :core:test :adapters:test
```

The app ends up in `app/build.nosync/outputs/apk/debug/app-debug.apk`.
