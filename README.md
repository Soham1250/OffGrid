# OffGrid

[Project website and Android APK download](https://soham1250.github.io/OffGrid/)

OffGrid is an OpenAI × GeeksforGeeks hackathon project building **OffGrid**, an offline text messenger for Android 12 and later. It is designed for situations where nearby people can reach each other over Bluetooth but have no usable internet connection. OffGrid uses Bluetooth Low Energy (BLE) and requires no account, server, or Wi-Fi connection.

The goal is private store-and-forward messaging. If A and C are out of Bluetooth range of each other, B can carry a packet until C comes within range. The mesh prototype caps retries, expires old packets and suppresses duplicates. Marking a private message delivered requires an authenticated acknowledgement from C.

## Three-phone field test

Install the Phase 4 debug preview on three Android 12+ phones before switching them offline. Open the APK on each phone, allow the browser or file manager to install apps if prompted, and choose **Install** or **Update**. Check Android’s app info for version **0.5.0**. [Download OffGrid.apk](https://soham1250.github.io/OffGrid/OffGrid.apk?v=0.5.0)

1. Assign A as sender, B as relay and C as recipient. Check that their clocks agree within five seconds. Enable airplane mode, keep Wi-Fi off and turn Bluetooth on. Grant Nearby devices access, accept mesh participation and tap **Open mesh** on all three phones.
2. In **Contacts**, exchange A’s and C’s public cards offline (for example, via USB). Paste each card on the opposite phone, compare the full fingerprint with the original phone and verify on both ends. B needs only mesh participation.
3. Under **Test**, note B’s routing ID. Tap **Host mesh link** on C and **Find mesh host** on B. After synchronization, tap **Host mesh link** on B and **Find mesh host** on A. Under **Nearby** on B, confirm the mesh service is running and check the incoming peer (A), outgoing peer (C) and last sync times. On Android 13+, **Allow mesh notification** makes the service’s **Stop mesh** action available in the notification drawer. To measure physical range, first check that A cannot discover C at your chosen placement with B absent.
4. On A, open **Chat**, choose C and confirm **Reported route: 2 hops via** B’s ID. Tap **Check reachability** and wait for **Recipient replied to the recent check**. On C, open A’s conversation.
5. Press B’s power button and leave its display off. Send a new, recognizable phrase from A with **Send encrypted mesh message**. Before waking B, confirm the exact phrase appears on C and **Delivered** appears beside that same message on A. If the five-minute check expires, run it again on A with B still locked.
6. Record phone models, Android versions, placement, screen-off duration and time to receipt. Wake B and match the packet ID across all three phones in **Activity**. For a longer standby test, repeat on battery power after leaving B locked for your chosen interval.

On three Android 14 emulators, A found an OffGrid advertisement and reported two hops through B. The harness put B to sleep before sending a unique phrase from Chat, checked the exact phrase on C and verified C’s signed receipt on A before waking B. Android reported B asleep with its foreground service running at both checkpoints. The core suite passed 26 tests and the Room suite passed four, including the version 1 to 2 migration.

If A shows one hop, it found C directly. Stop A’s outgoing link, move A out of C’s range and reconnect A to B. If no route appears, check that B shows synchronization with C on its outgoing link and A on its incoming link, and confirm C’s ID on A. If the signed check expires, re-establish both links and tap **Check reachability** again.

Each phone maintains a bounded graph of reported BLE links. On a change or expiry, the next route lookup recomputes the shortest-hop matrix using breadth-first search from each known node. Routes guide forwarding when available. A signed reachability reply proves a recent round trip to the verified contact.

In the December 11 test of the 0.4.0 field UI, three Android 14 emulators used a shared virtual radio with Wi-Fi off. B maintained a connection to C while hosting A. A showed a two-hop route via B, received C’s signed preflight reply and unlocked private sending. C opened packet `b4f0a6a3-9bfa-4c15-aa87-fcab9a81e5ea`. A verified its signed delivery receipt. After C disconnected, A showed **No current route report**. All 26 JVM tests and three Android Room tests passed, including the legacy forwarding-history upgrade test. Lint reported zero errors and eight warnings. Physical range and handset support for concurrent BLE roles still need field testing.

New installations show a 16-digit hexadecimal routing alias derived from their public keys. Upgraded installations retain their original eight-digit alias. The full contact fingerprint remains the value to compare. BLE addresses are unsuitable for this purpose because they can rotate.

## Current status

Private mesh messages carry up to 1,024 UTF-8 bytes. The public probe test also supports the Phase 2 relay demonstration using disconnected encounters. Both modes require consent to forwarding.

Direct sessions exchange fresh RSA-3072 public keys. Compare the entire session fingerprint on both devices and confirm it on each before sending. OffGrid then uses RSA-OAEP-256 to wrap an AES-256-GCM content key and signs each packet with a separate RSA-3072 key. Session keys stay in memory, and a reconnect requires a fresh fingerprint check. Use test data for this prototype. The two-phone hardware check and Phase 3 security review remain open.

On two Android 14 emulators, the pre-mesh preview passed the Bluetooth enable prompt, participation gate and withdrawal, fingerprint confirmation on both devices, exact receipt of a 1,784-byte encrypted UTF-8 test message, and an encrypted reply. Reconnecting required both devices to confirm a fresh fingerprint.

On December 10, 2026, three Android 14 emulator instances shared a Netsim radio in airplane mode with Wi-Fi off. Only A–B, B–C and B–A encounters were opened. B stored probe `967f7a93` at one hop and retained it after a process restart. C received it at two hops. A showed **Test receipt returned (unverified)** after reconnecting with B. A repeated B–C encounter left C with one probe and one receipt. This was a controlled virtual topology. Physical range and handset behavior still require the three-phone test below.

To repeat the current three-emulator acceptance test, build both APKs with `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, boot three dedicated Android 14 emulators on a shared Netsim endpoint and run `./tools/test-private-mesh.ps1 -a emulator-5570 -b emulator-5572 -c emulator-5574` from the repository root. Use your actual emulator serials. The harness installs the APKs, enables airplane mode and Bluetooth, disables Wi-Fi and uses test instrumentation to move public cards and verify the packet at each checkpoint. Bluetooth encounters use the app’s normal host/find controls.

The Windows **OffGrid** launcher prepares two emulators for manual testing. The Android app is also named **OffGrid**. Both emulators use the app's BLE code with a shared virtual radio.

## Roadmap

| Phase | What it delivers | Status |
| --- | --- | --- |
| 0. Bootstrap | Android and Compose foundation, Bluetooth capability and permission checks, and a pure Kotlin transport contract with an in-memory fake. | Implemented |
| 1. Direct BLE | Discover and connect two phones, exchange test text, fragment and reassemble long UTF-8 messages, and reconnect after a drop. The pre-mesh update adds onboarding and encrypted direct test sessions. | Implemented. Physical phones still pending. |
| 2. Mesh | Store and forward generated probes and recipient test receipts, with a Room queue, bounded inventory sync, deduplication, and expiry. | Implemented for foreground encounters. Three-phone hardware demonstration pending. |
| 3. Security | Verify contacts offline, protect keys, encrypt private messages, and authenticate acknowledgements. Test tampering and replay before enabling private chat. | Prototype implemented; independent review pending |
| 4. UX and reliability | Add chat, nearby peers, and observed diagnostics. Exercise permission changes, Bluetooth toggles, and screen-off behavior with a user-started foreground service. Signed public SOS is optional if the core is stable. | Chat, discovery, diagnostics and foreground service released in 0.5.0. Physical testing pending. |
| 5. Submission | Package the APK, document a reproducible offline demo, report measured results and limitations, and prepare the hackathon pitch. | Planned |

## How we work with coding agents

The maintainer defines the scope, approves each development phase, and reviews the result before work advances. Codex has handled implementation and emulator testing so far. [AGENTS.md](AGENTS.md) defines the shared engineering rules, the [architecture](docs/ARCHITECTURE.md) records design decisions, and the [development gates](docs/ROADMAP.md) define what each phase must demonstrate.

When multiple coding agents contribute, the maintainer can assign separate work for the Android app, the pure Kotlin protocol and mesh, or verification. Contributors coordinate through the shared transport contract and document any changes to it. Implementation reports include the exact checks run, their results, and any blockers. Verification distinguishes JVM simulation, emulated Bluetooth, and results from physical phones so each handoff makes clear what still needs testing.

## Repository layout

- [app/](app/) contains the Android Compose UI, Bluetooth permissions, and GATT client and server.
- [core/transport/](core/transport/) contains the Android-independent transport contract, frame codec, test fixture, and JVM tests.
- [core/crypto/](core/crypto/) contains the Android-independent direct encryption and signature code and JVM tests.
- [core/mesh/](core/mesh/) contains the pure Kotlin routing rules, versioned CBOR frames, encounter protocol and fault simulations. The Android Room adapter and exported schema live in the app module.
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
.\gradlew.bat :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :core:transport:test :core:crypto:test :core:mesh:test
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
| Room runtime and Java annotation processor | 2.6.1 |
| Android instrumentation runner and JUnit extension | 1.6.2 and 1.2.1 |
| Java toolchain and JVM bytecode | 17 |
| Android SDK | Minimum 31, compile and target 34, Build Tools 34.0.0 |

## Manual acceptance on Android

1. On a fresh install, launch OffGrid on a BLE-capable Android 12+ phone. Verify that the home screen explains offline messaging and waits for a tap before requesting Nearby devices access.
2. Tap **Allow Nearby devices** and deny access. Verify that OffGrid stays on the permission state. If Android stops offering the permission dialog after repeated denial, use **Open app settings** and grant Nearby devices access there. Return to OffGrid and verify that it refreshes.
3. With permission granted, turn Bluetooth off. Tap **Turn on Bluetooth**, decline Android's prompt, and verify OffGrid remains blocked. Tap again and accept. Toggle Bluetooth from Quick Settings while OffGrid is visible and confirm that the status follows the radio.
4. Revoke Nearby devices access in Android settings and return to OffGrid. Verify that it again asks for permission. On a device that reports no BLE hardware or no BLE advertising support, verify the corresponding capability state if such a device is available.
5. On a supported phone, enable airplane mode, leave Wi-Fi off, enable Bluetooth manually and repeat the readiness checks. In Android Studio, inspect the **Merged Manifest** for the debug variant and verify that it contains no INTERNET permission.
6. Tap **Not now** on the mesh participation card and verify that Host and Find stay hidden. Tap **Accept and continue** to unlock them. Tap **Withdraw mesh participation** to stop the session and restore the gate.

## Two-device Bluetooth test

1. Install the same debug APK on both devices. Enable airplane mode, leave Wi-Fi off, turn Bluetooth on, grant Nearby devices access, and accept mesh participation in OffGrid.
2. Tap **Host connection** on A. Wait for **Advertising OffGrid over BLE**, then tap **Find host** on B. Compare all fingerprint groups across both screens. Tap **Fingerprints match** on A only and check that messaging stays locked until B also confirms. If the fingerprints differ, stop the session.
3. Once both show **Encrypted connection ready**, send a short test message from each device. Check the exact text under **Last received** on the opposite screen. Tap **Use long sample** and send again. Check that the accents and emoji arrive intact.
4. Tap **Stop session** on A, then **Host connection** again. Wait for B to reconnect while OffGrid remains visible. Compare and confirm the fresh fingerprint before sending another message.
5. To exercise an abrupt radio drop, switch Bluetooth off on A from Quick Settings, then turn it back on and tap **Host connection** again. B can recognize the same host activity even if its Bluetooth address changes. If A's activity has restarted or B's retries expire, tap **Find host** on B to scan again.

### OffGrid launcher on Windows

Double-click `OffGrid.cmd` and press **Simulate**. OffGrid stops any running `Relay_A` and `Relay_B` instances, cold boots both with visible windows, installs the existing debug APK, and opens OffGrid. It grants Nearby devices permissions on the emulators, enables Bluetooth, and leaves Wi-Fi off in airplane mode. When OffGrid says **Ready**, complete OffGrid's participation prompt and start with step 2 above.

OffGrid reuses the virtual devices under `.relay-avd` when present. Otherwise, create two Android 14 Google APIs AVDs in Android Studio Device Manager named `Relay_A` and `Relay_B`. Install Android Emulator and Platform-Tools through SDK Manager. If the APK is missing or you changed OffGrid's code, build it with `.\gradlew.bat :app:assembleDebug`. Cold boot skips snapshots and preserves emulator data.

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

Netsim emulates the radio and OffGrid uses the same Android BLE code on both devices. Repeat the procedure on two physical Android phones to verify hardware behavior. JVM tests cover the frame codec, in-memory transport, encryption round trips, tampering, wrong keys, and replay rejection.

## Three-device mesh test

Use the same locally built APK on three Android 12+ phones. The two-emulator launcher still runs the direct-link demo. For a virtual mesh demo, start a third distinct AVD on the same Netsim endpoint and record the result as emulated Bluetooth.

1. Enable airplane mode, leave Wi-Fi off, enable Bluetooth, grant Nearby devices access and accept the forwarding prompt on each phone. Tap **Open mesh** and select **Test** (in 0.4.0, tap **Open mesh test**). Read C's hexadecimal routing ID. Check that the three routing IDs differ.
2. Put A and C outside each other's BLE range for a physical test. With B absent, host on C and scan from A to check that discovery times out. Record that check and the placement. For a controlled demonstration in the same room or on Netsim, enable only the link named in each step and label the topology as controlled.
3. On A, enter C's routing ID, expand **Public probe test**, tap **Queue test probe** and note the displayed probe ID. Start **Host mesh link** on A, then **Find mesh host** on B. Open **Activity** and look for that ID with **Stored for relay** and one hop on B. A should still show **Awaiting test receipt**.
4. Stop sessions on both devices. Force-stop OffGrid on B in Android settings and reopen it. Return to **Activity** in the mesh and verify that B still has the same routing ID and probe. Leave A disconnected.
5. Host on C and find it from B. Check **Received test probe** with the same ID and two hops on C. Wait for the receipt count on B to increase. Stop both sessions.
6. Host on A and find it from B. A should show **Test receipt returned (unverified)** for that probe. Repeat the encounters and check that C still lists one copy. Record the probe ID, hop counts, phone models, Android versions and any failures.

The public probe mode accepts generated test tokens only. A routing ID identifies an installation for this demo. Anyone with a compatible implementation can claim an ID or forge a receipt. Private mesh text and authenticated delivery belong to Phase 3. Withdrawing consent immediately stops forwarding. Unexpired records can be used again after consent is granted. Expired records are discarded on the next mesh storage access.

Run the Room restart and rollback tests with a connected emulator or test phone.

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest
```

For the earlier 0.3.0 preview, 23 JVM tests passed (11 mesh, 9 transport, 3 crypto), and both Android instrumentation tests passed. The latter reopened a file-backed Room database and injected an ACK-write failure to check transactional rollback. The app module's local JVM task reported `NO-SOURCE`. Android lint reported zero errors and eight warnings covering the target SDK, dependency versions and application icon. The merged debug manifest contained no internet permission.

See [architecture](docs/ARCHITECTURE.md) and [development gates](docs/ROADMAP.md).
