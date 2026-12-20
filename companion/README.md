# Plugcam Companion

Optional Android Camera2 transport for USB sessions. It streams H.264 over the existing ADB
USB connection and exposes the logical cameras and any physical sensors the phone publishes.
It does not use Wi-Fi or an internet service. The phone microphone is unavailable in this mode.

## Requirements

- Android 12 or newer.
- USB debugging enabled and the PC authorized on the phone.
- JDK 17 and Android SDK Platform 34 / Build Tools installed.

## Build and install

1. Open this `companion` directory in Android Studio and allow Gradle sync.
2. Or build from the repository root with the included Gradle wrapper:

   ```powershell
   .\companion\gradlew.bat -p .\companion assembleDebug
   ```

3. Select **Build > Build APK(s)** in Android Studio if you prefer the IDE. The debug APK is written to
   `app\build\outputs\apk\debug\app-debug.apk`.
4. Connect the phone over USB, accept the USB debugging prompt, then run from the repository root:

   ```powershell
   adb install -r .\companion\app\build\outputs\apk\debug\app-debug.apk
   ```

5. Run Plugcam built from this source, open **Settings**, enable **Plugcam Companion**, and turn on
   the camera. The Pro panel lists Camera2 logical cameras and physical sensors reported by the
   phone. Sensor availability and manual controls depend on the phone's Camera2 implementation.

The app remains installed between sessions. Plugcam launches it when streaming starts and the
USB socket closes when streaming stops.
