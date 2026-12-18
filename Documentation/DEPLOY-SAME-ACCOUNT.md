# Deploy the CloudDesk backend free on Render (your own accounts)

This puts the **backend + signaling server** (accounts, device registry, WebSocket
signaling at `/ws`, health check at `/healthz`) on Render's free tier, under
**your** GitHub and **your** Render account — nobody else's. Render gives you an
`https://<name>.onrender.com` URL with TLS already handled, so the phone and the
PC can both reach it from anywhere. That solves "my PC is a cloud PC and I can't
open ports on it": neither device needs an open port for accounts/signaling.

**Status: packaged, not yet deployed.** `render.yaml` at the project root is a
Render Blueprint (one-click). The backend code already supports what Render
needs: it binds `0.0.0.0`, falls back to Render's injected `PORT` env var
(`CLOUDDESK_PORT` still wins if set), trusts Render's proxy via
`CLOUDDESK_TRUST_PROXY=1`, serves `/healthz`, and runs on pinned Node 22.14.0
(`node:sqlite` needs Node ≥ 22.13; see `engines` in `Backend/package.json`).
Nobody has run this exact Blueprint on a real Render account yet — expect the
first deploy to be the real test.

## Read this first: what "free" actually means here

| Limit | What it means for CloudDesk |
|---|---|
| **Sleeps after 15 min idle** | Render spins a free web service down after 15 minutes with no inbound traffic. The next request wakes it, which takes **up to ~1 minute**. First login/connect after a break will feel stuck — wait, then retry. Any live WebSocket session is dropped when it spins down. |
| **SQLite is ephemeral — no persistent disk on free** | The database file (accounts, devices, sessions) lives on a throwaway filesystem. **Every spin-down, restart, or redeploy wipes it.** You must re-register your account and re-pair devices afterwards. Treat this as a test/demo server, not your permanent account store. |
| 750 free instance-hours/month per workspace | Only counts while awake. If you burn through them, free services suspend until next month. |
| 512 MB RAM / 0.1 CPU, single instance | Fine for one person's signaling; not for many users. |
| No shell, no one-off jobs on free | Debugging is via the Logs tab only. |
| **No TURN relay included** | Render only exposes one HTTP/WebSocket port — it cannot host coturn (TURN needs UDP + a port range). The Blueprint sets free Google STUN (`stun:stun.l.google.com:19302`) for direct P2P. If direct connection fails (strict NAT on either side), you need a separate TURN relay — see [TURN options](#turn-relay-options-researched-not-wired) below. |
| No SMTP configured | Password-reset codes can't be emailed (they'd go to a file on the ephemeral disk you can't read). On the free tier, "forgot password" effectively doesn't work — and since the DB wipes anyway, just re-register. |

Sources (checked 2026-12-18): Render's free-tier docs
(<https://render-web.onrender.com/docs/free>), Node version docs
(<https://render.com/docs/node-version>), Blueprint docs
(<https://render.com/docs/infrastructure-as-code>).

**The honest upgrade path** when the wipes/sleep get annoying: a paid Render
instance (no sleep) **plus a persistent disk** mounted at the data dir, or move
the DB to a real hosted database (that needs code changes — the backend is
SQLite-only today). Or self-host with `docker-compose.yml` (see `DEPLOYMENT.md`),
which also gets you coturn. Don't try to defeat the sleep with a keep-alive
pinger: it burns your 750 hours and the DB still wipes on every redeploy.

## Step 0 — what you need

- A **GitHub account** (free). Render deploys from a git repo; **there is no
  zip-upload deploy on Render.** This project is not on GitHub yet, so Step 1
  creates the repo. (A zip is still useful as your own backup — it just can't
  be deployed directly.)
- A **Render account** (free; sign up with GitHub to make connecting easy).
- ~10 minutes, most of it waiting for the first build.

You only need to upload the **backend slice** of the project — that's the trick
that makes the GitHub web upload workable:

```
render.yaml
Backend/            (package.json, src/, migrations/, test/, Dockerfile, .gitignore)
SignalingServer/    (src/)
Documentation/DEPLOY-SAME-ACCOUNT.md   (optional, this file)
```

Do **not** upload `Release/` (APK/EXE/zips), `AndroidClient/`, `WindowsHost/`,
any `.env` file, `local.properties`, or a `data/` folder (that contains the
SQLite DB and `jwt.secret`). A **private** repo is fine — Render can deploy
from private repos you grant it access to. Private is recommended.

## Step 1 — create the GitHub repo

### Option 1a: GitHub website upload (no git install needed)

1. Go to <https://github.com/new>. Name it e.g. `clouddesk-backend`,
   choose **Private**, leave "Add a README" unchecked, click **Create repository**.
2. On the empty repo page click **uploading an existing file**.
3. Drag in `render.yaml`, the `Backend` folder, and the `SignalingServer`
   folder (drag whole folders — GitHub keeps the structure). If the drag
   refuses or drops files, upload one folder at a time.
4. Before committing, eyeball the file list: no `.env`, no `data/`, no
   `.sqlite`, no `jwt.secret`, no APK/EXE. (`Backend/.gitignore` covers these
   for git, but the web uploader ignores `.gitignore` — check manually.)
5. Click **Commit changes**. Confirm `render.yaml` sits at the repo **root**
   (not inside a subfolder) — the Blueprint must be at the root.

### Option 1b: git on your PC (better for future updates)

```bash
cd CloudDesk
git init -b main
# create a root .gitignore first so secrets/binaries never get committed:
printf '.env\ndata/\n*.sqlite*\njwt.secret\nRelease/\nAndroidClient/local.properties\n' > .gitignore
git add render.yaml Backend SignalingServer Documentation/DEPLOY-SAME-ACCOUNT.md .gitignore
git status        # CHECK this list before committing — no .env, no data/, no binaries
git commit -m "CloudDesk backend + Render blueprint"
git remote add origin https://github.com/<your-username>/clouddesk-backend.git
git push -u origin main
```

(If you later want the whole project in the repo, add the rest deliberately —
just keep `.env`, `data/`, and keystores out forever.)

## Step 2 — deploy on Render (Blueprint, one-click)

1. Sign up / log in at <https://dashboard.render.com> — **Continue with GitHub**
   is easiest.
2. Click **New +** → **Blueprint**.
3. Connect your GitHub account if asked, and grant Render access to the
   `clouddesk-backend` repo (you can limit it to just that repo).
4. Select the repo. Render finds `render.yaml` at the root and shows one
   service: `clouddesk-backend`, **Free** plan, Singapore region.
   - The Blueprint deliberately declares no secrets you must type in:
     `CLOUDDESK_JWT_SECRET` is `generateValue: true` (Render mints it once and
     keeps it across restarts), STUN/trust-proxy/data-dir are preset.
   - If the service name is taken, Render adds a suffix — that's fine, just
     note your actual URL.
5. Click **Apply** / **Create**. First build takes a few minutes.
6. When it says **Live**, open `https://<your-name>.onrender.com/healthz` in a
   browser. You should see JSON like `{"ok":true,...}`. (If the service had
   already gone to sleep, the first load may take ~1 minute — that's the wake-up.)
7. In the CloudDesk apps, set the server URL to `https://<your-name>.onrender.com`
   (no port, no trailing path). Register your account, pair the PC and phone.
   Remember: after the service sleeps/restarts, the account is gone — register
   again. That's the free tier, not a bug in your setup.

Updating later: push to the repo (or edit via GitHub web) and Render redeploys
automatically. Every redeploy also wipes the DB.

## Alternative: manual Web Service (no Blueprint)

**New +** → **Web Service** → connect the same repo, then set exactly:

| Setting | Value |
|---|---|
| Runtime / Language | Node |
| Branch | `main` |
| Root Directory | *(leave empty — repo root; `Backend` needs its `SignalingServer` sibling)* |
| Build Command | `cd Backend && npm install --omit=dev --ignore-scripts` |
| Start Command | `node --disable-warning=ExperimentalWarning Backend/src/server.js` |
| Instance Type | Free |
| Health Check Path | `/healthz` (Settings → Health Checks) |

Environment variables (Environment tab):

```
NODE_VERSION=22.14.0
NODE_ENV=production
CLOUDDESK_HOST=0.0.0.0
CLOUDDESK_TRUST_PROXY=1
CLOUDDESK_DATA_DIR=/tmp/clouddesk-data
CLOUDDESK_JWT_SECRET=<generate a long random value yourself, 32+ chars, paste it here only>
CLOUDDESK_STUN_URLS=stun:stun.l.google.com:19302
```

Do **not** set `PORT` or `CLOUDDESK_PORT` — Render injects `PORT` and the
server falls back to it.

## Alternative: Docker runtime on Render

Same repo, **New +** → **Web Service** → Runtime **Docker**, Dockerfile Path
`Backend/Dockerfile`, Docker Build Context `.` (repo root — the Dockerfile
copies both `Backend/` and `SignalingServer/`). The image pins
`node:22.14.0-bookworm-slim`, listens on `PORT`/`CLOUDDESK_PORT`/8080, and has
a `/healthz` healthcheck. Set the same env vars as above except `NODE_VERSION`
(the image already pins Node) and `CLOUDDESK_DATA_DIR=/data` (the image's data
dir — still ephemeral on free). Native Node (Blueprint/manual) is simpler and
builds faster; Docker is there if you prefer identical local/prod images.
Local check: `docker build -f Backend/Dockerfile -t clouddesk-backend .` then
`docker run -p 8080:8080 clouddesk-backend` → `curl localhost:8080/healthz`.

## TURN relay options (researched, not wired)

STUN (already set) only helps devices find a direct path. When direct P2P
fails — common with carrier-grade NAT on mobile data — media must relay
through a **TURN** server, and relayed video bandwidth is the expensive part
(~1–20 Mbit/s per session). Options found 2026-12-18:

| Option | Free allowance (as published) | Fits this backend today? |
|---|---|---|
| **Self-hosted coturn** (VPS or home server, `docker-compose.yml` in this repo) | Your bandwidth; a cheap VPS is the cost | ✅ **Yes, today.** Set `CLOUDDESK_TURN_URLS=turn:<host>:3478?transport=udp,turn:<host>:3478?transport=tcp` and `CLOUDDESK_TURN_SECRET=<coturn static-auth-secret, 16+ chars>` in Render's Environment tab. The backend mints ephemeral HMAC credentials (coturn `use-auth-secret` style) per user. |
| **Metered OpenRelay** (<https://www.metered.ca/tools/openrelay/>) | Advertised 20 GB/month free; their TURN pricing page (<https://www.metered.ca/stun-turn>) separately lists a 500 MB/month free-trial tier — **conflicting numbers; verify in your dashboard after signup** | ❌ Not by env vars alone. Metered issues a static username/password (or API key), but this backend only knows how to mint coturn-style HMAC credentials from a shared secret. Pasting Metered's password into `CLOUDDESK_TURN_SECRET` will **not** authenticate. Needs a small code change first (e.g. static-credential support via future `CLOUDDESK_TURN_USERNAME`/`CLOUDDESK_TURN_CREDENTIAL` — **not implemented**). |
| **Cloudflare Realtime TURN** (<https://developers.cloudflare.com:2053/calls/turn/>) | 1,000 GB/month egress free (shared with their SFU), then $0.05/GB; STUN free/unlimited. Whether a free Cloudflare account can create a TURN key without a card on file was **not verified** | ❌ Not by env vars alone. Cloudflare issues short-lived credentials via its API (TURN key ID + API token); the backend would need code to call that API (future `CLOUDDESK_CLOUDFLARE_TURN_KEY_ID`/`CLOUDDESK_CLOUDFLARE_TURN_API_TOKEN` — **not implemented**). Biggest free allowance, so it's the most attractive one to wire up later. |

No credentials are included anywhere in this repo — any TURN username/secret/
token comes from **your** account at whichever provider you pick, entered only
in Render's Environment tab (never committed to GitHub).

Practical order: deploy with STUN only → test phone↔PC on your real networks →
only add TURN if direct connections actually fail. If they do and you want
free, Cloudflare's allowance dwarfs the others but needs the code change;
coturn on a small VPS works today with zero code changes.

## Troubleshooting

- **Deploy fails: "No open ports detected" / service never goes Live** — the
  start command or root directory is wrong. It must run from the repo root:
  `node --disable-warning=ExperimentalWarning Backend/src/server.js`, and you
  must not set `PORT`/`CLOUDDESK_PORT` yourself.
- **`Cannot find module '../../SignalingServer/src/hub'`** — you uploaded
  `Backend/` without `SignalingServer/`, or set Root Directory to `Backend`
  in a way that excluded it. Both folders must be in the repo, side by side.
- **Node version errors / `node:sqlite` missing** — `NODE_VERSION` must be
  ≥ 22.13 (Blueprint pins 22.14.0). Check the first lines of the deploy log
  for the Node version Render actually used.
- **First request hangs ~1 minute, then works** — free-tier wake-up after
  15 min idle. Expected.
- **"Account not found" / devices unpaired after it worked yesterday** — the
  service slept/restarted and the ephemeral SQLite DB was wiped. Re-register
  and re-pair. Expected on free; see the limits table.
- **Connects on Wi-Fi, fails on mobile data** — direct P2P is being blocked
  by NAT; you need a TURN relay (see above). STUN alone can't fix that.
- **Password reset email never arrives** — no SMTP configured (by design in
  the Blueprint). Add `CLOUDDESK_SMTP_HOST/PORT/USER/PASS/FROM` in the
  Environment tab if you have an SMTP account, or just re-register.
