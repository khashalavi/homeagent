# Xiaomi 13T setup

Menu names differ slightly between HyperOS versions.

## 1. Install

1. Turn on developer options: Settings > About phone, tap the OS version seven times.
2. In the developer options, turn on **USB debugging** and **Install via USB**.
3. Install with `adb install -r app-debug.apk`.
4. If SMS can't be allowed later: App info > three dots > **Allow restricted settings**.

## 2. Keep it running

- [ ] App info > **Autostart**: on
- [ ] App info > **Battery saver**: No restrictions
- [ ] In Home Agent, Devices > Battery optimization: **Exempt**
- [ ] Lock Home Agent in the recent apps view, so that clearing it doesn't stop the app
- [ ] Turn off HyperOS's own charging limit or smart charging, so that it doesn't work against the 15/80 automation
- [ ] Keep Wi-Fi on during sleep, and give the plug, bridge and lamp fixed addresses in the router

After a restart, Android starts the app only once the phone has been unlocked. A room phone with a screen lock needs someone to unlock it after each restart. The wake phrase also needs the app to be opened once.

## 3. Optional: system battery saver

Turn on **USB debugging (Security settings)** in the developer options, then run:

```
adb shell pm grant dev.homeagent.app android.permission.WRITE_SECURE_SETTINGS
```

HyperOS may ignore the setting anyway. To undo it, use `pm revoke` with the same names.

## 4. Test in this order

1. **Model**: save the key, then send a test request. The result shows whether reasoning blocks arrive.
2. **Talk**, typed: "What time is it?"
3. **Talk**, spoken, with the phone's microphone and speaker. If nothing is recognized, change the engine under Model > Voice.
4. **Timer**: one minute, screen off.
5. **Bluetooth**: pair the lamp or speaker, choose it under Talk > Audio, repeat step 3.
6. **Plug**: Charge now and Stop charging. Check that the plug really switches.
7. **Automation**: turn it on and move the limits so that the current battery level is above the upper one. The plug has to switch off within a few minutes. Move them back.
8. **Lights**: pair Hue, search for lamps, choose the Govee lamp for the assistant's state.
9. **Messages**: approve your own number, have a message sent to yourself, and refuse one as well.
10. **Telegram**: write to the bot, take the chat ID from Activity, approve it, then send a music file.
11. **Overnight**: leave the phone unplugged with the screen off. In the morning, check Activity for errors.

Set the plug itself to switch on after a power cut. If the app ever stops while the plug is off, the phone can otherwise run empty.
