# farm

Steam hour farm as a headless JVM service. Same protocol as ASF / Idle Daddy: a JavaSteam client
stays logged in and keeps `ClientGamesPlayed` alive, so Valve's servers count playtime.

Built to run on [Render](https://render.com) free tier. The service opens `$PORT` (so the port scan
passes) and serves a dashboard there: your avatar and name, whether the farm is live, how long the
session has been running and which games are being farmed. `/api/status` returns the same as JSON. Log in with the panel password to manage the farm:
pause/resume, edit AppIDs and the friends status live, force a reconnect.

## Configure (env vars)

| Var | Required | What |
|---|---|---|
| `STEAM_USER` | yes | Steam login |
| `REFRESH_TOKEN` | one of these | Refresh token from a previous login. Recommended: Render wipes its disk on every restart |
| `STEAM_PASS` | | Password for the very first login (Steam Guard approved via push in the Steam app) |
| `FARM_APPS` | yes | AppIDs to farm, comma separated: `570,440,730` |
| `FARM_NAME` | | Custom "non-Steam app" name friends see instead of the game title |
| `PANEL_PASSWORD` | | Password for the web panel. Defaults to `STEAM_PASS` when unset |
| `PORT` | set by Render | HTTP keep-alive port, default 8080 |
| `TOKEN_FILE` | | Where to persist the token locally, default `token.txt` |

## Deploy on Render

1. New → Web Service → this repo.
2. Runtime **Docker** (Render has no native Java runtime). Leave Build Command and Start Command empty —
   the `Dockerfile` does both.
3. Add env vars. For the first login set `STEAM_PASS`, deploy, then **approve the login in the Steam mobile app**.
4. The log prints `Logged on … Farming [570]`. Done.

`render.yaml` has the same setup as a blueprint if you prefer that route.

## Run locally

```bash
./gradlew installDist
STEAM_USER=you STEAM_PASS=secret FARM_APPS=570 ./build/install/farm/bin/farm
```

Token is written to `token.txt`; next runs don't need the password.

## Notes

- Hours are counted by Valve's servers from session uptime — the service must stay online.
- Refresh tokens live ~200 days. When it dies the log says `Token dead`; log in again with `STEAM_PASS`.
- One account = one instance. A game launched in the real Steam client takes over the playtime until it is closed.
- Never commit `token.txt` — it is a full login credential (`.gitignore` already excludes it).
