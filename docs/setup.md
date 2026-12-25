# Setup guide

## Run with Docker

```bash
mkdir -p release-watch/{config,keys,data}
cd release-watch
cp /path/to/repo/config.example.yaml config/config.yaml   # then edit it
# put your key files in ./keys (see the next section)
sudo chown 10001 data    # the container runs as uid 10001
chmod 644 keys/*         # key files must be readable by uid 10001 inside the container

docker build -t release-watch /path/to/repo

# 1. check the keys before anything else
docker run --rm \
  -v "$PWD/config:/config:ro" -v "$PWD/keys:/keys:ro" -v "$PWD/data:/data" \
  release-watch check-keys

# optional: send a test message to Slack/Telegram
docker run --rm \
  -v "$PWD/config:/config:ro" -v "$PWD/keys:/keys:ro" -v "$PWD/data:/data" \
  release-watch test-alert

# 2. run it, reachable from this machine only
docker run -d --name release-watch --restart unless-stopped \
  -p 127.0.0.1:8686:8686 \
  -v "$PWD/config:/config:ro" -v "$PWD/keys:/keys:ro" -v "$PWD/data:/data" \
  release-watch

docker logs release-watch   # the bearer token is printed here once, on first start
```

`check-keys` lists each credential as `ok`, `missing`, `failed` or `off`, and calls each API once to
prove the key works. It exits with 1 if anything configured is missing or failing.

Other commands: `check-once` (run one check for all apps, print verdicts, exit), `test-alert` (send
a test message to each alert channel), `stdio` (MCP over stdin/stdout for a local agent), `serve`
(default).

Before turning alerts on, run `check-once` and compare the numbers that `get_release_health` shows
with the Firebase and Play consoles. Two formats are not confirmed against real responses yet:
whether Crashlytics `topVersions` fills crash-free users and user counts per version, and whether
Play returns crash/ANR rates as fractions (the code multiplies by 100; if Play rates look 100 times
too big, that's `PlayReportingApi.toPercent`).

Without Docker: `./gradlew installDist`, then
`build/install/release-watch/bin/release-watch --config config.yaml serve`. Needs JDK 21.

## Keys, with the least access that works

Create these yourself. The server needs no more than this.

| Key | Where | Access to give |
|---|---|---|
| Firebase service account (JSON) | Google Cloud console, the Firebase project's IAM | `roles/firebasecrashlytics.viewer` only |
| Play service account (JSON, can be the same account) | Play Console > Users and permissions > Invite, by the service account's email | App permissions for the watched apps only: "View app information (read-only)" and "View app quality information (read-only)". Add the release permission only if you turn writes on |
| App Store Connect API key (.p8, key id, issuer id) | App Store Connect > Users and Access > Integrations | Apple has no read-only role. Use the lowest role that can read versions; phased release changes probably need App Manager |
| Sentry auth token (optional) | Sentry > Settings > Custom Integrations > Create New Integration > Internal Integration | `org:read` and `event:read` |
| Grafana service account token (optional) | Grafana > Administration > Service accounts | Viewer role, or only `datasources:query` on the data sources you use |
| Amplitude API key and secret key (optional) | Amplitude > Organization settings > API Keys, for the project that has the events | Needs a Manager or Admin. The secret key is shown once. Amplitude's docs list no read-only key, so guard the file |
| Slack incoming webhook URL (optional) | Slack app settings | One channel |
| Telegram bot token + chat id (optional) | @BotFather | One chat |

Enable the APIs first. A service account can only call APIs that are enabled in the Google Cloud
project it belongs to, or every call fails with 403 "has not been used in project ... or it is
disabled". In that project, enable:

- Firebase Crashlytics API (`firebasecrashlytics.googleapis.com`)
- Google Play Android Developer API (`androidpublisher.googleapis.com`)
- Google Play Developer Reporting API (`playdeveloperreporting.googleapis.com`)

New Play Console permissions can take a while to apply. If Play calls return 403 right after the
invite, wait and retry before debugging.

For an Android app that is only on a testing track, set `android.track` to that track (`alpha` is
the default closed track). Play vitals may stay empty for testing builds, and a small app may never
reach the default `min_users: 200`; lower it if needed.

Put the Slack URL and the Telegram token in their own files (they are secrets), and point the config
at them. Don't commit `keys/` or your `config.yaml`; `.gitignore` already skips them.

## Connect an agent

Claude Code, over HTTP:

```bash
claude mcp add --transport http release-watch http://127.0.0.1:8686/mcp \
  --header "Authorization: Bearer <token from docker logs>"
```

Any client that starts servers as a process (Claude Desktop, Cursor and others) can use stdio
instead, with no token and no port:

```json
{
  "mcpServers": {
    "release-watch": {
      "command": "docker",
      "args": ["run", "--rm", "-i",
        "-v", "/abs/path/config:/config:ro", "-v", "/abs/path/keys:/keys:ro",
        "-v", "/abs/path/data:/data", "release-watch", "stdio"]
    }
  }
}
```

To add Sentry, Grafana, Amplitude or another MCP server, see [sources.md](sources.md).

Then ask: "Is the Android rollout healthy?" or "Why is iOS on HOLD?"

## Security notes

- The HTTP server listens on 127.0.0.1 by default. In Docker it has to listen on 0.0.0.0 inside the
  container, so publish the port as `127.0.0.1:8686:8686`, not `8686:8686`.
- `/mcp` and `/check` need `Authorization: Bearer <token>`. `/healthz` doesn't.
- The Host header is checked (DNS rebinding protection). Add your hostname to `server.allowed_hosts`
  if you put the server behind a reverse proxy.
- To set the token yourself (for example from a secret manager), use `RELEASE_WATCH_TOKEN`
  (24 characters or more).
- Don't expose it to the internet without TLS in front. There is no OAuth yet.

## Running it somewhere else

VPS: same Docker command. Keep the port on 127.0.0.1 and reach it through an SSH tunnel, or put
Caddy or nginx with TLS in front and add the hostname to `allowed_hosts`.

Cloud Run: set `watch.enabled: false` and have Cloud Scheduler send `POST /check` with the bearer
header every hour. Mount the keys and config from Secret Manager as files, set
`RELEASE_WATCH_TOKEN` from a secret, `RELEASE_WATCH_PORT=8080`, and add the `run.app` hostname to
`allowed_hosts`. Cloud Run's disk is not kept between instances, so the SQLite history resets and an
alert can repeat after a cold start. A VPS doesn't have this problem.

Environment overrides: `RELEASE_WATCH_CONFIG`, `RELEASE_WATCH_HOST`, `RELEASE_WATCH_PORT`,
`RELEASE_WATCH_TOKEN`.
