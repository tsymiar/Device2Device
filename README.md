[![Build Status](https://tsymiar.visualstudio.com/MyAutomatic/_apis/build/status/tsymiar.Device2Device?repoName=tsymiar%2FDevice2Device&branchName=main)](https://tsymiar.visualstudio.com/MyAutomatic/_build/latest?definitionId=72&repoName=tsymiar%2FDevice2Device&branchName=main)
[![Codacy Badge](https://app.codacy.com/project/badge/Grade/6cb8f83fb83d4e50a33bc39e470f2891)](https://app.codacy.com/gh/tsymiar/Device2Device/dashboard?utm_source=gh&utm_medium=referral&utm_content=&utm_campaign=Badge_grade)
[![Anny](https://img.shields.io/badge/GitHub-naver%2Fanny-1f8837?logo=github&logoColor=white)](https://github.com/naver/anny)
[![KCP](https://img.shields.io/badge/GitHub-skywind3000%2Fkcp-0969ca?logo=github&logoColor=white)](https://github.com/skywind3000/kcp)
[![MyAutomatic](https://img.shields.io/badge/GitHub-tsymiar%2Fscadup-8250ff?logo=github&logoColor=white)](https://github.com/tsymiar/scadup)

# Device2Device

Android P2P toolbox: Bluetooth serial, KCP LAN messenger, GPU/media pipelines, a parametric 3D
human model, AI chat, market quotes & widgets, a voice-deduction game, and HTTP / SSH servers.
UI in Java, heavy lifting in C++ via JNI.

---

## Architecture

![Architecture](image/device2device.png)

> Regenerate: `python3 tools/generate_diagram.py` (data-driven layer definitions in the script).

### Stack

| Category | Technologies |
| :------- | :----------- |
| Platform | Android **API 26+**, target / compile 31 |
| Language | Java, C++11 |
| Native | JNI, CMake 3.18.1, NDK 23, OpenGL ES 2.0, OpenSL ES, ARM NEON |
| Network | Bluetooth RFCOMM, TCP, UDP multicast, KCP, LAN messenger (KCP over UDP: text/image/voice), HTTP, SSH |
| Market Data | Keyless HTTPS: Tencent, Eastmoney, Sina, Binance, Frankfurter (ECB) |
| Media | AudioRecord/Track, MediaRecorder/Player (AAC m4a voice), MediaExtractor, YUV↔RGB, PCM↔WAV, native audio DSP (IIR filters, noise gate, voice / periodic-noise enhancement) |
| 3D | Parametric mesh + SDF/SurfaceNets, OBJ/MTL export |
| UI | Material Components, ConstraintLayout, custom views (pinch-zoom image preview), Day/Night |
| Build | Gradle 7.0.2 (AGP 4.1), JDK 8 / 11 |

### Layout

```
app/src/main/
├── java/com/tsymiar/device2device/
│   ├── activity/       # Main (dashboard) / Select / Market / Avatar / Texture /
│   │                   #   Wave / Graph / Sensor / Bt* / Bugger / MyGit / SshClient / Thanks
│   ├── service/        # Subscribe, Publish, Http (:8080) & Ssh (:2222) server,
│   │                   #   SshClientCore (interactive shell), SshClientService,
│   │                   #   FileMsg server, Receiver, Window, SaveData, Toast
│   ├── dialog/         # ChatBox (multi-provider AI), FileMsg, LanMsg,
│   │                   #   SshSessionList (bottom sheet), Game (deduction board)
│   ├── game/           # Deduction engine: propositions, voice samples, psych profile
│   ├── widget/         # Market widgets: list + chart + heatmap, compass (tap to measure)
│   ├── market/         # QuoteSource (11 sources), Quote, CapRow, Indicators
│   ├── avatar/         # AnnyModel/Targets/Params, MeshBuilder, HumanMesh, Renderer, PhotoAnalyzer
│   ├── acceleration/   # Sensor & voice modules
│   ├── entity/ event/  # Data entities (incl. SshConnection), observer bus
│   ├── utils/ view/    # Utilities (Atom, SoundRecord, LanVoiceMemo (AAC voice),
│   │                   #   HttpsRequest, Ssh session / key / known-hosts stores …),
│   │                   #   custom views (ZoomableImageView, KLineView,
│   │                   #   DeductionBoard / DeductionGameScreen …)
│   └── wrapper/        # JNI bridge: callback, network, view, media, time
└── cpp/                # JniMethods, bitmap, callback, codec, convert, display,
                        #   message, socket (kcp submodule), scadup (submodule),
                        #   test, time, utils
```

---

## Features

**Bluetooth** — scanning & pairing, bidirectional RFCOMM serial with directional commands, auto logging, draggable floating receive window.

**Networking** — TCP / UDP multicast / KCP reliable UDP, LAN messenger (KCP-over-UDP text / image / **voice** chat with UDP-broadcast peer discovery), Pub/Sub floating dialogs, chunked file transfer with per-chunk **CRC32 integrity check** and progress (LAN auto-discovery via UDP `8801` beacons), HTTP file server (FS + SAF, sortable listing, in-page viewer), SSH server on port 2222.

**LAN messenger** — `LanMsgDialog`: one KCP-over-UDP socket bound to `0.0.0.0:<port>` (default `39000`) is both client and server — no connect handshake, peers are addressed by IP; periodic UDP announcement (multicast `239.255.88.2` + global/subnet broadcast fallback on port `39001`, unicast reply so both sides pair in one round trip) with 45 s timeout eviction that tolerates Wi-Fi doze; a 3-char wire protocol — `WAN`/`WRP` announce/reply, `WMS` whole message (`WMS|type|id|device|ip|port|selfId|body`), `WFR` fragment; delivery is ACK-verified (up to 3 attempts, 3 s ACK / 15 s image-and-voice timeout) with id-based dedupe; oversized payloads are fragmented (32 KB chunks, ≤64 pieces, 30 s reassembly timeout). Message types: `C` text, `I` image, `V` voice; native events reach Java as `LAN_PEER` (`PAD`/`PDL`/`PCL`) and `LAN_MESSAGE` (`MLN`/`MST`/`MSI`/`MSA`/`MDV`/`MUD`/`MSF`/`MRT`/`MRI`/`MRA`) — new verbs are appended to the enum tail. Discovery address / port configurable.

**Voice messages** — push-to-record AAC/m4a (16 kHz mono, 32 kbps, ≤30 s / 256 KB base64), matching the Mac/Transfer peer. The wire carries only base64 (no duration): the sender uses its real record time, the receiver probes the m4a with `MediaPlayer` for the exact length. Bubbles show `▶ m:ss` and toggle play/pause; recording shows a live timer and auto-sends at the cap. **Image preview** is full-screen with pinch/double-tap zoom and pan on a translucent backdrop.

**File transfer integrity** — `FileHeader` carries a per-chunk `crc32` (network byte order; `0` skips the check for legacy peers). Both send and receive paths verify each 64 KB chunk with IEEE CRC32; a mismatch aborts the transfer, deletes the partial file and reports `FILE_EVT_TRANSFER_CANCELLED`.

**Market quotes** — `MarketActivity` + `KLineView`; keyless feeds from `auto` (smart pick + fallback), `tencent`, `eastmoney`, grouped A-share, gold, crude-oil and USD sources, plus `binance`. Code / name / pinyin picker, candles and intraday trend line, MA + MACD / RSI / KDJ, nine-turn and rebound signals, drag-pan, pinch-zoom, crosshair with cap / float cap / turnover / PE, and a configurable refresh interval (default: 15 s during trading hours / 2 min when closed). Market widget symbol pickers use the same grouped source categories as the quote page.

**SSH client** — JuiceSSH-style terminal on MINA SSHD: bottom-sheet session list (password / private-key auth, pinned host keys), terminal-as-input-line editing with Tab completion, history recall and repeat-on-hold arrows, ANSI day/night themes with pinch-zoom, and background keep-alive via a foreground service.

**Market widgets** — three home-screen widgets bring quotes to the launcher without opening the app. The **quote list** (2×2, resizable) shows several watched symbols at once; rows land one by one as responses arrive, so the widget fills in progressively instead of flashing in all at once. The **quote chart** (2×2, resizable) draws a single symbol's trend as a sparkline, and gold symbols additionally annotate the CNY-per-gram price. The **market cap heatmap** (4×4) paints a squarified treemap of the top-30 A-shares: tile area encodes market cap, colour encodes the daily change, and a tap opens the full quote page. All three share one repaint path that follows day/night mode, size themselves adaptively to their host, and receive pushes whenever the in-app K-line view refreshes (interval configurable there); each widget ships a configuration activity for picking symbols and the chart interval. At the OS level widgets still update on Android's 30-minute minimum cadence.

**Compass widget** — tap-to-measure heading on the home screen: ticks, cardinal marks and needles rotate together with the measured azimuth, a fixed marker at the dial top points along the phone's forward direction, and the status text sits on a transparent band. The full-screen `CompassView` adds coordinates, 5° ticks and the same inward index line.

**Messaging (C++ ↔ Java)** — thread-safe queue + `MASSAGER` enum bridging native events (toast, status, file progress, texture, socket state) to the UI.

**Multimedia** — EGL/GLES2 and CPU image & video rendering; configurable WAV/PCM recording (sample rate, channels, output directory and filename) with live waveform; audio processing with low-/high-pass filters, noise-gate denoising, voice enhancement, periodic high-frequency interference suppression and true PCM gain (0.1×–3.0×), live preview and cancellable processing; WAV/MP4/OGG/MP3/AAC/AMR playback and built-in STT.

**Avatar** — fully on-device parametric body. Photo contributes appearance and silhouette; `Native` engine is SDF + SurfaceNets (procedural), `High-res` uses **Anny** ([naver/anny](https://github.com/naver/anny), Apache-2.0, MakeHuman/CC0) whose phenotype blendshapes are baked offline into `anny.mhb` and solved as `w = Π c`; falls back to `Native` when missing. Silhouette/color extraction, face shapes, 8 hairstyles, life-size measurements (BMI, girths, inseam), GL preview, OBJ+MTL export.

> Rebuild the bundle: `python3 tools/export_anny_targets.py export --anny-dir /path/to/anny --out app/src/main/assets/anny/anny.mhb`
> (`--synthetic` for a placeholder, `selftest` for byte-exactness).

**AI chat** — DeepSeek (built-in key fallback), Ollama (local host editable / Cloud), OpenRouter (free models only). Model lists are fetched per provider; selection is remembered.

**Deduction board** — *Voiceprint Deduction*: full-screen `GameDialog` hosting `DeductionGameScreen`; `DeductionEngine` builds propositions from voice samples (`DeductionAudio`) and tracks the three psychological traps — echo reinforcement, negative overwrite, self-learning; adaptive board text fitting.

**System** — observer event bus, native time sync, global toast, one-tap exit, sensor dashboard with 7.0 m/s² acceleration alert.

---

## Build

Requirements: SDK 31 + Build Tools 30.0.3, NDK 23.0.7599858, CMake 3.18.1, Gradle 7.0.2, JDK 8 / 11.
ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64`.

```bash
git submodule update --init --recursive   # app/src/main/cpp/scadup, app/src/main/cpp/socket/kcp
./build.sh                                # or: ./build.sh release | clean | cleanall
./build.sh install                        # build + install, with adb reconnect on transient failures
ADB_SERIAL=SERIAL ./build.sh install release      # pin a device (from adb devices) when several are attached
# ADB_RETRIES=5 ADB_WAIT_SECS=45 ./build.sh install  # tune reconnect settings
# BUILD_OFFLINE=1 ./build.sh
```

`build.sh` writes `local.properties` from your environment and copies the APKs to `dist/`. The `install` command auto-detects a single device, retries connection-level adb failures (reconnect → restart server), and stops immediately on package-level rejections such as signature or version errors.
CI (Azure Pipelines, `macos-latest`) checks out the repo plus the `tsymiar/scadup` submodule and builds all three ABIs.

Permissions: `BLUETOOTH*` (incl. `SCAN`/`CONNECT`/`ADVERTISE`), location (BT scan), `INTERNET`,
`ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, storage & media read,
`CAMERA`, `RECORD_AUDIO`, `VIBRATE`, `WAKE_LOCK`, `FOREGROUND_SERVICE`,
`SYSTEM_ALERT_WINDOW`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `ACTIVITY_RECOGNITION`,
`HIGH_SAMPLING_RATE_SENSORS`, `READ_PHONE_STATE`.

## Screenshots

<img src="image/MainActivity.jpg" title="MainActivity" height="50%" width="50%">

## License

MIT

## Recent Changes

- **2026-12:** LAN voice messages (AAC/m4a, `V`/`MSA`/`MRA`, real-duration probe) and zoomable image preview; per-chunk CRC32 in file transfer; Mac/Transfer protocol sync (chat port 39000 / discovery 39001, multicast 239.255.88.2); `./build.sh install` with adb reconnect/retry; WAV/PCM recording and audio DSP controls; market source grouping and K-line polish; file picker / sharing improvements; UI tweaks.
- **2026-11:** LAN chat protocol (KCP discovery, ACK/dedupe, fragments) and UI; FileMsg transfer / discovery / share flow; SSH client; configurable market refresh, widgets, compass and general polish.
- **2026-10:** KCP messenger, voiceprint deduction board, market heatmap and widgets, AI chat providers, system / avatar / sensor updates.
- **2026-09:** Anny avatar, K-line and quote widgets, SSH server / HTTP / SAF fixes, sensor UI.
- **2026-06:** messaging hardening (`MSG_HINT`, pub/sub, buffer and port parsing).
