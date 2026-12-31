# Jannat

Native Android app (Kotlin + Jetpack Compose + WebRTC) and the signaling backend it pairs through.

```
.
├── android/                    Native app (applicationId app.jannat, minSdk 31, compile/target 36, Java 17)
│   ├── gradle/libs.versions.toml   Every version in one place (AGP, Kotlin + Compose plugin, SDKs, libs)
│   └── app/src/main/java/app/jannat/
│       ├── MainActivity.kt         Entry → Host / Viewer routing, edge-to-edge
│       ├── core/Prefs.kt           Permanent Host code, peer ids
│       ├── net/Signaling.kt        /api/health, hello, WebSocket→SSE stream, POST message, exp. backoff
│       ├── rtc/HostEngine.kt       One-way publisher (send-only transceivers: mic, camera, screen)
│       ├── rtc/ViewerEngine.kt     Receive-only peer, answers the Host's offer
│       ├── service/HostService.kt  Foreground service (START_STICKY), dynamic foregroundServiceType
│       ├── service/FgsTypes.kt     Android 12 → 16 type mask guarded by granted permissions
│       └── ui/                     Entry, locked Host permission screen, Viewer (controls, fullscreen, rotation)
├── src/app/api/                Next.js backend (Vercel + Neon PostgreSQL)
│   ├── health/                 GET  backend + DB check
│   └── signaling/{hello,stream,message}   room registration, inbox stream, relay
└── .github/workflows/android-apk.yml      :app:assembleDebug → unzip -t → upload app-debug.apk
```

## How pairing works

1. **Host** → generates an 8-character code once (kept until *Restart session*), starts `HostService`,
   verifies `GET /api/health`, then `POST /api/signaling/hello {role:"host"}` registers the room.
2. **Viewer** enters the code → `hello {role:"viewer"}`. The backend queues `peer-joined` for the Host.
3. The Host locks into the permission screen (Screen Share / Camera / Microphone only) and sends an SDP **offer**
   with three *send-only* transceivers. The Viewer answers; ICE candidates flow through `POST /message`
   and the per-peer inbox (`/stream`).
4. Viewer buttons send **commands** (`camera on/off`, `switch-camera`, `screen on/off`); the Host replies with
   its own **status**. The Host never renders or decodes anything from the Viewer.
5. Any signaling failure is retried forever with exponential backoff (1 s → 30 s, jitter). The WebRTC session
   recovers with ICE restart. The stream URL is tried as a WebSocket first and falls back to HTTPS SSE
   (Vercel serverless functions cannot terminate WebSocket upgrades).

## Backend deploy (Vercel + Neon)

The signaling routes create their own tables on first use (`create table if not exists`), so the only
requirement is the `DATABASE_URL` environment variable pointing at your Neon database.

```bash
vercel --prod            # or import the repo in the Vercel dashboard
curl https://greeting-app-tqi2.vercel.app/api/health     # → {"ok":true}
```

Optional local schema push: `npx drizzle-kit push`.

## Build the APK locally

```bash
cd android
./gradlew :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Override backend / TURN at build time: `-Pjannat.serverUrl=… -Pjannat.wsUrl=… -Pjannat.turnUrl=turn:host:3478 -Pjannat.turnUser=… -Pjannat.turnPass=…`

## Termux: push, build on GitHub Actions, download, verify

```bash
pkg update -y && pkg install -y git gh unzip coreutils
gh auth login                       # GitHub.com → HTTPS → login with a web browser / token
termux-setup-storage                # once, to copy the APK to Downloads

cd ~/jannat                         # this repository's root (contains android/ and .github/)
git init -b main 2>/dev/null || true
git add -A
git commit -m "Jannat: native Android app + signaling backend"
gh repo create jannat --private --source=. --remote=origin --push

# the push already triggers the workflow; to run it manually:
gh workflow run android-apk.yml

# wait for the latest run to finish (exits non-zero if the build fails)
RUN_ID=$(gh run list --workflow android-apk.yml --limit 1 --json databaseId -q '.[0].databaseId')
gh run watch "$RUN_ID" --exit-status

# download + verify
rm -rf ~/jannat-apk && mkdir -p ~/jannat-apk
gh run download "$RUN_ID" -n app-debug.apk -D ~/jannat-apk
unzip -t ~/jannat-apk/app-debug.apk | tail -n 3        # must end with "No errors detected"
sha256sum ~/jannat-apk/app-debug.apk
cp ~/jannat-apk/app-debug.apk ~/storage/downloads/Jannat-debug.apk
termux-open ~/jannat-apk/app-debug.apk                 # opens the system installer
```

## Platform notes (honest limits)

* Foreground service types are computed at runtime (`FgsTypes`): `camera` / `microphone` are only requested once
  their runtime permission is granted, `mediaProjection` only after the screen-capture consent. If Android
  refuses an upgrade (for example the service was restarted in the background), the service falls back to its
  base type and the UI shows a notice instead of crashing.
* `START_STICKY` plus a persisted code: if Android reclaims the process, the Host re-pairs with the same code;
  reopening the app re-attaches. A user *Force stop* (or an OEM that kills the app on swipe-away) ends every
  app process by design; the session resumes the next time the app is opened. No workaround is attempted.
* Screen capture needs a fresh Android consent each session (Android 14+ tokens are single-use).
* Peer-to-peer media across strict NATs / some mobile carriers needs a TURN relay; set `jannat.turn*` properties.
