# OffGrid

[Project website and Android APK download](https://soham1250.github.io/OffGrid/)

OffGrid is an OpenAI × GeeksforGeeks hackathon project building **Relay**, an offline text messenger for Android 12 and later. It is designed for situations where nearby people can reach each other over Bluetooth but have no usable internet connection. Relay uses Bluetooth Low Energy (BLE) and requires no account, server, or Wi-Fi connection.

The goal is to extend a direct Bluetooth link into a store-and-forward mesh. If A and C are out of Bluetooth range of each other, B can receive A's message and forward it when C comes within range. A can mark the message delivered only after receiving C's acknowledgement. The planned mesh will cap retries, expire old messages, and suppress duplicates so the same message does not circulate indefinitely.

## Current status

The Android foundation and direct BLE prototype are implemented. Relay now starts with an introduction, Android's Bluetooth setup prompts, and a required choice about mesh participation. This choice unlocks direct messaging today. Multi-hop forwarding is still planned, and Relay will ask again when forwarding becomes available.

Direct sessions exchange fresh RSA-3072 public keys. Compare the entire session fingerprint on both devices and confirm it on each before sending. Relay then uses RSA-OAEP-256 to wrap an AES-256-GCM content key and signs each packet with a separate RSA-3072 key. Session keys stay in memory, and a reconnect requires a fresh fingerprint check. Use test data for this prototype. The two-phone hardware check and Phase 3 security review remain open.

On two Android 14 emulators, the pre-mesh preview passed the Bluetooth enable prompt, participation gate and withdrawal, fingerprint confirmation on both devices, exact receipt of a 1,784-byte encrypted UTF-8 test message, and an encrypted reply. Reconnecting required both devices to confirm a fresh fingerprint.

The Windows **OffGrid** launcher prepares two emulators for manual testing. The Android app itself is **Relay**. Both emulators use the app's BLE code with a shared virtual radio.

## Roadmap

| Phase | What it delivers | Status |
| --- | --- | --- |
| 0. Bootstrap | Android and Compose foundation, Bluetooth capability and permission checks, and a pure Kotlin transport contract with an in-memory fake. | Implemented |
| 1. Direct BLE | Discover and connect two phones, exchange test text, fragment and reassemble long UTF-8 messages, and reconnect after a drop. The pre-mesh update adds onboarding and encrypted direct test sessions. | Implemented. Physical phones still pending. |
| 2. Mesh | Store and forward through intermediate phones. Add a persistent queue, bounded forwarding, deduplication, expiry, recipient acknowledgements, and sync on reconnect. Exercise failure cases in simulation, then demonstrate a three-phone relay. | Planned |
| 3. Security | Verify contacts offline, protect keys, encrypt private messages, and authenticate acknowledgements. Test tampering and replay before enabling private chat. | Planned |
| 4. UX and reliability | Add chat, nearby peers, and observed diagnostics. Exercise permission changes, Bluetooth toggles, and screen-off behavior with a user-started foreground service. Signed public SOS is optional if the core is stable. | Planned |
| 5. Submission | Package the APK, document a reproducible offline demo, report measured results and limitations, and prepare the hackathon pitch. | Planned |

## How we work with coding agents

The maintainer defines the scope, approves each development phase, and reviews the result before work advances. Codex has handled implementation and emulator testing so far. [AGENTS.md](AGENTS.md) defines the shared engineering rules, the [architecture](docs/ARCHITECTURE.md) records design decisions, and the [development gates](docs/ROADMAP.md) define what each phase must demonstrate.

When multiple coding agents contribute, the maintainer can assign separate work for the Android app, the pure Kotlin protocol and mesh, or verification. Contributors coordinate through the shared transport contract and document any changes to it. Implementation reports include the exact checks run, their results, and any blockers. Verification distinguishes JVM simulation, emulated Bluetooth, and results from physical phones so each handoff makes clear what still needs testing.

## Repository layout

- [app/](app/) contains the Android Compose UI, Bluetooth permissions, and GATT client and server.
- [core/transport/](core/transport/) contains the Android-independent transport contract, frame codec, test fixture, and JVM tests.
- [core/crypto/](core/crypto/) contains the Android-independent direct encryption and signature code and JVM tests.
- [OffGrid.cmd](OffGrid.cmd) and [OffGrid.ps1](OffGrid.ps1) provide the Windows emulator launcher.
- [docs/](docs/) contains architecture decisions and the phase acceptance gates.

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
.\gradlew.bat :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :core:transport:test :core:crypto:test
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
| Nimbus JOSE + JWT | 10.11 |
| Java toolchain and JVM bytecode | 17 |
| Android SDK | Minimum 31, compile and target 34, Build Tools 34.0.0 |

## Manual acceptance on Android

1. On a fresh install, launch Relay on a BLE-capable Android 12+ phone. Verify that the home screen explains offline messaging and waits for a tap before requesting Nearby devices access.
2. Tap **Allow Nearby devices** and deny access. Verify that Relay stays on the permission state. If Android stops offering the permission dialog after repeated denial, use **Open app settings** and grant Nearby devices access there. Return to Relay and verify that it refreshes.
3. With permission granted, turn Bluetooth off. Tap **Turn on Bluetooth**, decline Android's prompt, and verify Relay remains blocked. Tap again and accept. Toggle Bluetooth from Quick Settings while Relay is visible and confirm that the status follows the radio.
4. Revoke Nearby devices access in Android settings and return to Relay. Verify that it again asks for permission. On a device that reports no BLE hardware or no BLE advertising support, verify the corresponding capability state if such a device is available.
5. On a supported phone, enable airplane mode, leave Wi-Fi off, enable Bluetooth manually and repeat the readiness checks. In Android Studio, inspect the **Merged Manifest** for the debug variant and verify that it contains no INTERNET permission.
6. Tap **Not now** on the mesh participation card and verify that Host and Find stay hidden. Tap **Accept and continue** to unlock them. Tap **Withdraw mesh participation** to stop the session and restore the gate.

## Two-device Bluetooth test

1. Install the same debug APK on both devices. Enable airplane mode, leave Wi-Fi off, turn Bluetooth on, grant Nearby devices access, and accept mesh participation in Relay.
2. Tap **Host connection** on A. Wait for **Advertising Relay over BLE**, then tap **Find host** on B. Compare all fingerprint groups across both screens. Tap **Fingerprints match** on A only and check that messaging stays locked until B also confirms. If the fingerprints differ, stop the session.
3. Once both show **Encrypted connection ready**, send a short test message from each device. Check the exact text under **Last received** on the opposite screen. Tap **Use long sample** and send again. Check that the accents and emoji arrive intact.
4. Tap **Stop session** on A, then **Host connection** again. Wait for B to reconnect while Relay remains visible. Compare and confirm the fresh fingerprint before sending another message.
5. To exercise an abrupt radio drop, switch Bluetooth off on A from Quick Settings, then turn it back on and tap **Host connection** again. B can recognize the same host activity even if its Bluetooth address changes. If A's activity has restarted or B's retries expire, tap **Find host** on B to scan again.

### OffGrid launcher on Windows

Double-click `OffGrid.cmd` and press **Simulate**. OffGrid stops any running `Relay_A` and `Relay_B` instances, cold boots both with visible windows, installs the existing debug APK, and opens Relay. It grants Nearby devices permissions on the emulators, enables Bluetooth, and leaves Wi-Fi off in airplane mode. When OffGrid says **Ready**, complete Relay's participation prompt and start with step 2 above.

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

Netsim emulates the radio and Relay uses the same Android BLE code on both devices. Repeat the procedure on two physical Android phones to verify hardware behavior. JVM tests cover the frame codec, in-memory transport, encryption round trips, tampering, wrong keys, and replay rejection.

See [architecture](docs/ARCHITECTURE.md) and [development gates](docs/ROADMAP.md).
