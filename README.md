# release-watch

A self-hosted MCP server that watches your iOS and Android releases and tells any AI agent
(Claude, Cursor, Grok, anything that speaks MCP) whether a rollout is healthy.

Every hour it reads Crashlytics (both platforms), Google Play vitals and the rollout percentage of
your Play track, and the App Store Connect version and phased release state. It saves a snapshot,
gives each live release a verdict (GO, HOLD or HALT) against your thresholds, and posts to Slack or
Telegram when a release gets worse. Agents can ask for the same data at any time through MCP tools.

Your keys stay on your machine. The config only points at key files, which are mounted read-only,
and no tool ever returns a key, a path to one, or the config.

> Status: v0.1.0. Built and tested against fakes only. Nothing here has been run against the real
> Google or Apple APIs yet. See [What has not been checked](#what-has-not-been-checked).

## What agents can call

| Tool | What it does |
|---|---|
| `list_apps` | Apps in the config, which data sources are set up, whether writes are on |
| `get_release_status` | Live version, track, rollout % (Play) or phased release day and % (App Store) |
| `get_release_health` | Verdict with reasons: crash-free users vs previous version, Play crash and ANR rates, new fatal issues, plus any data that was missing |
| `get_issue` | One Crashlytics issue |
| `get_watch_log` | Recent checks, alerts and write actions |
| `halt_rollout` | Halt the Play rollout on the watched track |
| `set_rollout_percentage` | Change the Play staged rollout % |
| `pause_phased_release` / `resume_phased_release` | App Store phased release |

Every tool answers with four lists: `done`, `blocked_on_credential`, `needs_a_human` and
`waiting_for_your_yes`.

The four write tools are off unless `server.allow_writes: true`. Even then, a call without
`confirm: true` only returns a preview of the change. Every write is logged.

## Verdicts

- HOLD (waiting for data) until the new version has `min_users` users. No alert for this. While
  data is this thin, rates and shares are ignored (one crash among 20 users is 95% crash-free); only
  a new fatal issue that hits `new_issue_users_hold` users or more can still raise a HOLD.
- HALT when crash-free users fall below `crash_free_users_halt`, drop by `regression_halt_pp` or more
  versus the previous version, Play crash or ANR rate passes the "bad behaviour" line (1.09% / 0.47%),
  or a new fatal issue hits `new_issue_share_halt` % of the version's users.
- HOLD on the softer thresholds of the same checks.
- GO otherwise.

An alert goes out when a release moves to a worse verdict (GO to HOLD, HOLD to HALT). On Android a
release is identified by its version code, on iOS by its version string; a new one starts fresh.
Recovery to GO is posted too, unless `notify_recovery: false`. A version that flips between HOLD and
GO around a threshold isn't announced as HOLD again within `hold_repeat_hours` (default 6); HALT
always alerts.

If every data source fails during a check, that check records no verdict, so a passing outage
doesn't read as a recovery. If no alert channel accepts a message, the change is tried again on
the next check.

## Quick start with Docker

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

Then ask: "Is the Plimm Android rollout healthy?" or "Why is iOS on HOLD?"

## Security notes

- The HTTP server listens on 127.0.0.1 by default. In Docker it has to listen on 0.0.0.0 inside the
  container, so publish the port as `127.0.0.1:8686:8686`, not `8686:8686`.
- `/mcp` and `/check` need `Authorization: Bearer <token>`. `/healthz` doesn't.
- The Host header is checked (DNS rebinding protection). Add your hostname to `server.allowed_hosts`
  if you put the server behind a reverse proxy.
- To set the token yourself (for example from a secret manager), use `RELEASE_WATCH_TOKEN`
  (24 characters or more).
- Don't expose it to the internet without TLS in front. There is no OAuth in v1.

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

## What has not been checked

All of this is built from the public API docs and tested against fake responses. Expect fixes the
first time it meets real data.

- Crashlytics: uses the `v1alpha` REST API (`reports/topVersions`, `reports/topIssues`). It is an
  alpha API and the report names were taken from the discovery document, not from a live call.
- Play Reporting: crash and ANR rates are assumed to come back as fractions and are multiplied by
  100. Unchecked.
- Play Publisher: reading the track opens an edit and deletes it. Whether the read-only permissions
  above allow opening an edit is unchecked. The exact name of the release permission is unchecked.
- App Store Connect: which role is the minimum for phased release changes is unchecked.
- The full multi-stage Docker build was not run (the build machine couldn't reach Maven from inside
  Docker). The runtime image was built from a local `installDist` and smoke-tested.

## Development

```bash
./gradlew test          # 51 tests, all against fakes
./gradlew installDist
```

Kotlin 2.4, Ktor 3, the official MCP Kotlin SDK, SQLite. No code was taken from other release tools.
