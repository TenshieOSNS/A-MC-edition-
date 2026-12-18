# CloudDesk Android client - status

**WRITTEN, NOT YET COMPILED.** The full client source now exists (below), but at the time this
file was updated no Gradle build, unit-test run, APK, emulator run or device run had been performed
for it. Expect compile errors on the first build (imports, nullability, org.webrtc / Compose
API-signature drift); they are hoped to be shallow, but that is a hope, not a result. Uncertain API
surfaces carry a `// VERIFY:` comment. No APK exists yet and none is claimed. The parent session
compiles next (JDK 17 + Android SDK + Gradle) and should update this file with what actually happened.

## Written

| Area | Files | State |
|---|---|---|
| Gradle project | `build.gradle.kts`, `settings.gradle.kts`, `app/build.gradle.kts`, `gradle/libs.versions.toml`, proguard | Pre-existing. Only catalog dependencies used (Compose Material3, lifecycle, OkHttp, kotlinx-serialization-json, coroutines, stream-webrtc-android, core-ktx, activity-compose). No navigation library. |
| core + input (pure Kotlin) | `core/*` (Permissions, Wire/JsonUtil, WirePath, ChunkFrame, Sha256, Backoff, ServerUrl, KeyMap, QualityPresets incl. separate ResolutionChoice/FpsChoice 15-120/BitrateChoice, WakeOnLan, Models, SignalMessages, ControlMessages, ErrorText, InputMode, ModifierLatch, SdpTools, StreamStats), `input/{TouchEngine,Viewport}` | Pre-existing. Not compiled. |
| Manifest + resources | `AndroidManifest.xml` (INTERNET, ACCESS_NETWORK_STATE, POST_NOTIFICATIONS, FOREGROUND_SERVICE + DATA_SYNC, WAKE_LOCK; MainActivity MAIN/LAUNCHER + SEND/SEND_MULTIPLE image/video/*; TransferService dataSync), `res/values/{themes,strings}.xml` (platform Material theme, no appcompat), `res/xml/network_security_config.xml` (no cleartext) + `src/debug` variant (loopback cleartext only), vector launcher + adaptive icon | Written this session. AAPT has not seen them. |
| data layer | `data/SessionStore.kt` (SharedPreferences: server/ws, tokens, user, viewer device id, installId, quality pickers, input mode, WoL MAC per host; **plain-prefs tokens = known limitation**, commented), `data/ApiClient.kt` (OkHttp + Wire.json; register/login/refresh/logout/forgot/reset, device register+list, turn-credentials; ErrorText mapping) | Written this session. Not compiled. |
| signaling | `signaling/SignalingClient.kt` (OkHttp WS; auth, auth_refresh ~60 s before expiry, Backoff reconnect except 4409/4403, one refresh on 4401, presence/policy, connect_request, offer/ICE, end/resume, transfer_start waiter by ref + progress/report/cancel; StateFlow + SharedFlow<SignalIn>) | Written this session. Not compiled. |
| WebRTC | `webrtc/ViewerPeer.kt` (factory + DefaultVideoEncoder/DecoderFactory + EglBase; cd-control reliable, cd-move unreliable maxRetransmits=0, cd-files binary; recvonly video; SdpTools.preferH264 on offer; ICE from session_accepted; 1 s getStats -> StreamStatsMath/TransportClassifier; SurfaceViewRenderer attach; bufferedAmount back-pressure) | Written this session. Not compiled. **Main VERIFY risk: org.webrtc signatures in stream-webrtc-android 1.1.1** (PeerConnection.Observer incl. onConnectionChange, DataChannel.Observer.onBufferedAmountChange(long), RtpTransceiverInit, RTCStatsReport.statsMap). |
| files | `files/FileTransferClient.kt` (fs_roots/fs_list/get/put/end/cancel rid correlation; streaming upload from ContentResolver, 15000-byte ChunkFrames, SHA-256 while sending, exists retry `name (2).ext`, put_r resume offset, transfer_start first so xid=transferId, progress/report; MediaStore IS_PENDING download to Pictures/Movies/Download CloudDesk, pre-Q fallback, hash verify, delete partial on mismatch; files_available parsing), `files/TransferService.kt` (foreground dataSync, progress notification, Cancel), `files/FileNames.kt`, `files/WakeOnLanSender.kt` (UDP broadcast port 9; same-LAN-only, stated in UI) | Written this session. Not compiled. |
| UI (Compose Material3, Midnight tokens) | `MainActivity.kt` (share queueing, video_pause on background), `CloudDeskApplication.kt`, `ui/Theme.kt`, `ui/AppViewModel.kt` (single state holder: auth/restore, devices/presence, session lifecycle, hello/stream/stats/clipboard/perm/bye, quality, monitors, files, WoL, queued shares, files-only 30 s idle end), `ui/CloudDeskApp.kt` (Login create/forgot, Devices + WoL, Files picker/documents/From PC/transfers, Settings), `ui/ViewerScreen.kt` (renderer + TouchEngine/Viewport, input-mode toggle, special-keys bar + ModifierLatch, soft-keyboard text/chords, quality sheet with SEPARATE resolution/FPS/bitrate pickers + presets, monitor switch, clipboard send, stats overlay, disconnect) | Written this session. Not compiled. |
| JVM unit tests | `VectorsTest` (wire-paths/chunks/keys from test classpath), `QualityPickersTest`, `WakeOnLanTest`, `MessagesRoundtripTest`, `FileNamesTest` | Written this session, junit4 only. **Never run.** |

## Design decisions

- Share-menu files are **queued** and uploaded to `transfers/From phone` once a session with the
  files permission is connected (hello received); UI prompts to connect. No silent session start
  (host approval required). Files-only session offered on Devices; ends after 30 s idle.
- Quality pickers send `preset:'custom'` with explicit w/h/fps/kbps (auto bitrate viewer-side);
  preset chips send the named preset. FPS 15/30/60/120; host clamps.
- Download completion needs both byte count and SHA-256 (`end` may precede last chunks);
  IS_PENDING cleared only after hash match.
- TransferService holds foreground priority + notification only; transfer runs in-process,
  Cancel is a process-local callback (process death = transfer gone, stated in code).
- Tokens in plain SharedPreferences (sandbox + allowBackup=false). Keystore storage needs a new
  dependency and was deliberately not added.

## Not done / not verified

- **Not compiled, tests not run, no APK.** Likely first-build errors: ViewerPeer org.webrtc drift,
  Compose experimental APIs (opt-in annotated).
- Nothing run against a real backend/host/phone/NAT/TURN.
- Notification small icon is a vector drawable (may render blank on some OEMs - VERIFY on device).
- BUILDING.md still does not exist.

## Update 2026-12-17: compiled + debug APK built
`assembleDebug` BUILD SUCCESSFUL on JDK17/Android SDK35/Gradle 8.10.2; `testDebugUnitTest` 20/20 pass.
APK: `../Release/android/CloudDesk-debug.apk` (debug-signed). Never installed/run on a device yet.

## Update 2026-12-18: same-account login (StarDesk-style), Android only
- Single default server in `core/CloudDeskConfig.kt`: `DEFAULT_SERVER_URL =
  "https://clouddesk.onrender.com"` marked CHANGE_ME (placeholder — replace with
  the real deployed backend URL; Windows host must use the same address).
  `resolveServerUrl()` = saved/typed address wins, blank/missing -> default.
- Login screen primary flow is now email + password + Create account only
  ("same account as CloudDesk Host on your PC"). Pairing QR/code and the server
  address moved to collapsed secondary sections ("Pair with your PC instead
  (QR / code)", "Advanced: server address" with Use-default reset; Advanced
  auto-opens if a custom server was previously saved). Public-http warning,
  forgot-password, queued-share notice unchanged.
- `SessionStore.serverUrl()` defaults to DEFAULT_SERVER_URL when empty/missing;
  `session()` re-derives a missing ws URL from the resolved server.
  `AppViewModel.login/forgotPassword` resolve blank -> default, so sign-in
  never requires a typed server. Pairing-code flow unchanged (its address wins
  and is saved).
- New `CloudDeskConfigTest` (3 tests: https placeholder + wss derivation,
  blank->default, custom kept). Existing tests untouched (23 -> 26 total).
- Verification this session: Gradle `testDebugUnitTest` could NOT run — Java
  proxy tunneling to Maven/Google fails in this VM (curl via proxy works;
  plugin resolution fails) and the Gradle dependency cache is gone, so no
  APK rebuild either; existing APK does not contain this change. Fallback
  checks with Gradle's embedded Kotlin compiler: CloudDeskConfig+ServerUrl
  compiled and a harness mirroring the new test assertions passed 10/10;
  SessionStore type-checked against android.jar (DTO stubs for the
  kotlinx-dependent Models.kt); CloudDeskApp/AppViewModel parse-checked with
  no syntax errors (unresolved Compose/kotlinx refs expected offline).
  Full compile + unit tests still need a machine/CI with network or cache.
