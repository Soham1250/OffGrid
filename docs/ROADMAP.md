# Development gates
0. Bootstrap: buildable Android shell, capability check, permission flow, pure Kotlin boundaries, fake transport, docs; Gradle build and tests.
1. Direct BLE: two physical phones discover, connect, exchange test text both ways, fragment long UTF-8 messages, reconnect. Explicit developer-only plaintext warning.
2. Mesh: controlled flooding, persistent queue, dedup, expiry, recipient ACK, sync; simulate A-B-C, cycles, partitions, restart and ACK loss; then demonstrate 3 real phones.
3. Security: verified offline contacts, authenticated encryption and ACKs, protected keys, tamper/replay tests; enable private chat only after verification.
4. UX and reliability: chat, nearby, diagnostics, user-started foreground service, permission failures, Bluetooth toggles, screen-off tests; optional signed public SOS only if core stable.
5. Submission: measured benchmarks, reproducible offline demo, APK, README, architecture, short pitch and limitations. Verify actual hackathon rules and deadlines before submission. No fabricated results.

Before Phase 2, the owner requested a home screen, a required and revocable mesh participation choice, and RSA-3072 protection for direct sessions. This checkpoint does not enable forwarding or close the Phase 3 security gate.

Phase 2 now has a foreground mesh test that carries generated probes and unverified return receipts over successive BLE links. Use the three-device procedure in the README for the hardware gate. The outstanding two-phone direct BLE check and the three-phone mesh demonstration require physical devices. Phase 3 adds offline contact verification, encrypted mesh messages and signed recipient receipts. An independent security review and physical handset tests remain open.

The 0.4.0 field-test preview adds bounded link-state gossip, an all-pairs hop-count matrix, concurrent incoming/outgoing mesh links and signed preflight checks before private sends. Real handset concurrency and range remain hardware gates.

Phase 4 adds chat threads for verified contacts, Nearby scans, per-link diagnostics and a user-started foreground mesh service. On three Android 14 emulators, the relay forwarded a new encrypted chat message and its return receipt while its display was asleep. Radio loss, withdrawal of mesh consent and revocation of Nearby devices access stopped the service. Overnight standby, battery use and vendor-specific power management still require physical-phone testing.
