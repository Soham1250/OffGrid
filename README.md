# Relay

Relay Phase 1 is an Android 12+ prototype for direct Bluetooth Low Energy test text. It uses plaintext. Use test data only.

## Windows setup

1. Install a JDK 17 and Android Studio with support for Android Gradle Plugin 8.5. Android Studio Koala is the matching release generation.
2. In **Tools > SDK Manager**, install **Android 14 (API 34)** under SDK Platforms, and **Android SDK Build-Tools 34.0.0** and **Android SDK Platform-Tools** under SDK Tools. Note the Android SDK Location shown there.
3. Open this directory in Android Studio. Under **Settings > Build, Execution, Deployment > Build Tools > Gradle**, select JDK 17 as the Gradle JDK and use the checked-in wrapper. Sync the project. The initial sync needs access to the Gradle distribution, Google Maven, Maven Central and the Gradle Plugin Portal.
4. For command-line builds, use PowerShell in this directory. Set the paths to the actual JDK and SDK locations. Android Studio can also record the SDK location in the ignored local.properties file.

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
& "$env:JAVA_HOME\bin\java.exe" -version
.\gradlew.bat --version
.\gradlew.bat :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :core:transport:test
```

The debug APK is written to app/build/outputs/apk/debug/app-debug.apk. To install it, enable USB debugging on an Android 12+ device, accept its debugging prompt, and select the app run configuration and device in Android Studio. You can also use PowerShell.

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" devices
.\gradlew.bat :app:installDebug
```

## Pinned versions

| Component | Version |
| --- | --- |
| Gradle wrapper | 8.7 |
| Android Gradle Plugin | 8.5.1 |
| Kotlin and Compose compiler plugin | 2.0.21 |
| Compose BOM and UI | 2024.06.00 with Material 3 |
| Activity Compose | 1.9.0 |
| Coroutines for Android and JVM tests | 1.8.1 |
| JUnit | 4.13.2 |
| Java toolchain and JVM bytecode | 17 |
| Android SDK | Minimum 31, compile and target 34, Build Tools 34.0.0 |

## Manual acceptance on Android

1. On a fresh install, launch Relay on a BLE-capable Android 12+ phone. Verify that it shows **Direct Bluetooth test** and waits for a tap before requesting Nearby devices access.
2. Tap **Allow Nearby devices** and deny access. Verify that Relay stays on the permission state. If Android stops offering the permission dialog after repeated denial, use **Open app settings** and grant Nearby devices access there. Return to Relay and verify that it refreshes.
3. With permission granted, turn Bluetooth off. Verify the off state, then use **Open Bluetooth settings** to enable it. On a phone that reports BLE advertising support, verify that Relay reports Bluetooth on and advertising support. Toggle Bluetooth from Quick Settings while Relay is visible and confirm that the status follows the radio.
4. Revoke Nearby devices access in Android settings and return to Relay. Verify that it again asks for permission. On a device that reports no BLE hardware or no BLE advertising support, verify the corresponding capability state if such a device is available.
5. On a supported phone, enable airplane mode, leave Wi-Fi off, enable Bluetooth manually and repeat the readiness checks. In Android Studio, inspect the **Merged Manifest** for the debug variant and verify that it contains no INTERNET permission.

## Two-device Bluetooth test

1. Install the same debug APK on both devices. Enable airplane mode, leave Wi-Fi off, turn Bluetooth on, and grant Nearby devices access in Relay.
2. Tap **Host connection** on A. Wait for **Advertising Relay over BLE**, then tap **Find host** on B. Both should show **Connected over BLE**.
3. Send a short test message from each device. Check the exact text under **Last received** on the opposite screen. Tap **Use long sample** and send again. Check that the accents and emoji arrive intact.
4. Tap **Stop session** on A, then **Host connection** again. Wait for B to reconnect while Relay remains visible. Send another test message and verify receipt.
5. To exercise an abrupt radio drop, switch Bluetooth off on A from Quick Settings, then turn it back on and tap **Host connection** again. B can recognize the same host activity even if its Bluetooth address changes. If A's activity has restarted or B's retries expire, tap **Find host** on B to scan again.

### OffGrid launcher on Windows

Double-click `OffGrid.cmd` and press **Simulate**. OffGrid stops any running `Relay_A` and `Relay_B` instances, cold boots both with visible windows, installs the existing debug APK, and opens Relay. It grants Nearby devices permissions on the emulators, enables Bluetooth, and leaves Wi-Fi off in airplane mode. When OffGrid says **Ready**, start with step 2 above.

OffGrid reuses the virtual devices under `.relay-avd` when present. Otherwise, create two Android 14 Google APIs AVDs in Android Studio Device Manager named `Relay_A` and `Relay_B`. Install Android Emulator and Platform-Tools through SDK Manager. If the APK is missing or you changed Relay's code, build it with `.\gradlew.bat :app:assembleDebug`. Cold boot skips snapshots and preserves emulator data.

### Manual emulator setup

Launch the two AVDs from a common Windows session with a shared Netsim endpoint.

If you are reusing the virtual devices created for this workspace, set `$env:ANDROID_AVD_HOME = "$PWD\.relay-avd"` in that terminal first.

```powershell
$emulator = "$env:ANDROID_HOME\emulator\emulator.exe"
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
Start-Process $emulator -ArgumentList '@Relay_A','-port','5554','-no-snapshot','-packet-streamer-endpoint','default'
Start-Process $emulator -ArgumentList '@Relay_B','-port','5556','-no-snapshot','-packet-streamer-endpoint','default'
& $adb devices -l
& $adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
& $adb -s emulator-5556 install -r app/build/outputs/apk/debug/app-debug.apk
```

Netsim emulates the radio and Relay uses the same Android BLE code on both devices. Repeat the procedure on two physical Android phones to verify hardware behavior. JVM tests cover the frame codec and the in-memory transport.

See [architecture](docs/ARCHITECTURE.md) and [development gates](docs/ROADMAP.md).
