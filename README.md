# release-watch: release health for your AI agent

**Give your agent the facts about every iOS and Android rollout, so it can tell you whether a release is safe to push further, and pause it when it isn't.**

release-watch is a self-hosted [MCP](https://modelcontextprotocol.io) server. It reads your Play staged
rollout and App Store phased release, crash data from Crashlytics, Sentry and Google Play vitals, and the
numbers you pick from Grafana, Amplitude or any other MCP server. It turns them into one verdict per
release: **GO**, **HOLD** or **HALT**, with the reasons and the source of each. Your agent (Claude Code,
Claude Desktop, Cursor or any other MCP client) asks release-watch instead of you opening two
consoles. If you turn writes on, the agent can also halt a Play rollout or pause an App Store phased
release, always through a call with `confirm: true`.

release-watch also checks every hour on its own and posts to Slack or Telegram when a release gets
worse, so releases are still watched when no agent is running.

An example conversation (illustrative, not real output):

```text
You:    I want to take 3.2 to 50% on Play. Is it safe?
Agent:  Not yet. release-watch says HOLD for 3.2.0 (412) at 20% rollout:
        - crash-free users 99.2% vs 99.6% on 3.1.0, a 0.4 pp drop (hold line is 0.3 pp)
        - new crash "IllegalStateException in SyncWorker", 14 users, first seen in 3.2.0
        I'd keep it at 20%. Want the stack for that crash?
You:    Yes. And if it gets to HALT, stop the rollout.
Agent:  Here's the stack: ...

(two hours later)
You:    Check 3.2 again.
Agent:  It's HALT now: crash-free users fell to 97.9%. You asked me to stop it at HALT,
        so I called halt_rollout with confirm: true. The 3.2.0 rollout is halted at 20%.
```

Things to ask your agent:

- "Is the Android rollout safe to raise?"
- "Check every app and tell me anything that isn't GO."
- "Why is iOS on HOLD? Show me the top new crash."
- "If the iOS release reaches HALT, pause the phased release." (needs `allow_writes: true`)

![Hourly checks catching a bad build (simulated replay)](docs/demo.gif)

> **Status: alpha (v0.2).** The Grafana and MCP sources were run against a real Grafana. Everything else is
> built from the public API docs and tested against faked API responses. Connected to its
> first real app; no release watched there yet. See [Known gaps](#known-gaps) before you rely on it.

## Why

An agent can only make a release call if it can see the release. Today that means you open Play
Console, App Store Connect and Crashlytics and read the numbers to it. release-watch gives the agent
those numbers directly, already compared with the previous version, so "is it safe?" gets a checked
answer with reasons instead of a guess.

It's built for teams with a large audience, frequent releases and staged rollouts, where a bad build is
expensive and the signs are spread over several tools. If you ship to a small audience and read every
crash yourself, you probably don't need it.

What the agent gets:

- **One verdict per release, with reasons.** Crash-free users against the previous version, Play
  crash and ANR rates against Google's "bad behaviour" lines, new and regressed fatal issues.
- **More than crashes.** A release can be crash-free and still break checkout. Add API errors from Grafana
  or failed checkouts from Amplitude as signals, each with its own hold and halt lines, compared with the
  previous version. See [docs/sources.md](docs/sources.md).
- **Both stores in one place.** Play staged rollout % and App Store phased release day, next to the
  crash data for that exact build.
- **Actions it can take, only if you allow them.** Halt, change rollout %, pause or resume phased
  release only work with `allow_writes: true`, and every call without `confirm: true` is just a
  preview. Every write is logged.
- **Alerts when nobody asks.** The hourly check posts to Slack or Telegram when a release gets worse
  (GO to HOLD, HOLD to HALT, and back to GO). Thin data on a fresh rollout stays quiet, and an API
  outage doesn't read as a recovery.
- **Your keys stay on your machine.** Keys are mounted read-only, never logged, and no tool returns a
  key, a key path or the config.

In a simulated benchmark (below), hourly checks with the same rules sent the HALT alert about
**16 hours sooner** than a once-a-day check and caught the bad build with **half as many users** on it.

## How a release is rated

```mermaid
flowchart LR
    A[Hourly check] --> B{Enough users<br/>on this version?}
    B -- no --> W[HOLD, waiting for data<br/>no alert]
    B -- yes --> C{Crash-free below halt line,<br/>big drop vs previous version,<br/>Play rate over bad-behaviour line,<br/>or a new crash hitting 1%+ of users?}
    C -- yes --> H[HALT<br/>alert + suggest halt]
    C -- no --> D{Softer thresholds crossed?}
    D -- yes --> O[HOLD<br/>alert, don't raise rollout]
    D -- no --> G[GO<br/>safe to raise rollout]
```

Signals are rated the same way against their own lines, and the worst finding is the verdict. A number that
can't be tied to this version never halts it, and a source that stops answering never counts as healthy.

All thresholds are in the config. Defaults: halt below 98% crash-free users or a 1 pp drop versus the
previous version, hold below 99% or a 0.3 pp drop, Play crash rate 1.09% and ANR rate 0.47% to halt,
and at least 200 users before rates count. A new fatal issue that hits 10 users raises a HOLD even
on thin data.

## Quick start

```bash
git clone https://github.com/diasjakupov/release-watch && cd release-watch
mkdir -p config keys data
cp config.example.yaml config/config.yaml        # add your apps' ids
# put your key files in ./keys (see docs/setup.md for least-privilege keys)

docker build -t release-watch .
docker run --rm -v "$PWD/config:/config:ro" -v "$PWD/keys:/keys:ro" -v "$PWD/data:/data" \
  release-watch check-keys                       # proves each key works
docker run -d --name release-watch -p 127.0.0.1:8686:8686 \
  -v "$PWD/config:/config:ro" -v "$PWD/keys:/keys:ro" -v "$PWD/data:/data" release-watch
docker logs release-watch                        # the bearer token is printed once

claude mcp add --transport http release-watch http://127.0.0.1:8686/mcp \
  --header "Authorization: Bearer <token>"
```

No Docker: `./gradlew installDist`, then
`build/install/release-watch/bin/release-watch --config config/config.yaml serve` (JDK 21).
Stdio for local agents, Cloud Run, VPS and the key table are in [docs/setup.md](docs/setup.md).

## Tools

| Tool | What it does |
|---|---|
| `list_apps` | Apps in the config, which data sources are set up, whether writes are on |
| `get_release_status` | Live version, track, rollout % (Play), phased release day and % (App Store) |
| `get_release_health` | One verdict across every source, with reasons, crash numbers, signals, new or regressed issues and what couldn't be read |
| `get_issue` | One Crashlytics issue with a short stack |
| `get_watch_log` | Recent checks, alerts and write actions |
| `halt_rollout` | Halt the Play rollout on the watched track |
| `set_rollout_percentage` | Change the Play staged rollout % |
| `pause_phased_release` / `resume_phased_release` | App Store phased release |

The four rollout tools answer with four lists: `done`, `blocked_on_credential`, `needs_a_human` and
`waiting_for_your_yes`, so an agent knows what it did and what it has to ask you.

## Benchmarks

> **These numbers are simulated.** No real app is involved yet. Synthetic iOS phased releases are
> replayed hour by hour through the real watcher, rules, alert policy and database, with only the
> Crashlytics API faked. Reproduce with `./gradlew benchmark` (seed 42). The model and the full
> tables are in [docs/benchmarks.md](docs/benchmarks.md).

A bad build where a new crash hits 2% of users per day, in an app with 50,000 daily users (100 runs):

| | release-watch, hourly | Same rules, checked once a day |
|---|---|---|
| HALT alert sent | 100% of runs | 100% of runs |
| Hours from the bug to the HALT alert (median / p90) | **19 / 34** | 35 / 50 |
| Users on the bad build at HALT (median) | **397** | 800 |
| Users the bug had crashed by then (median) | **5** | 12 |
| Same, with 25% of Crashlytics calls failing: hours to HALT | **20** | 42 |

Clean releases, same app (200 runs): 2% of releases got an alert they didn't need.

Where it does worse, also from the same simulation:

- **Small apps are noisy.** With 2,000 daily users, 28% of clean releases got at least one HOLD alert,
  and a bad build took about 4 days to reach a HALT because the rollout needs that long to pass
  `min_users`. Tune `min_users` and the HOLD thresholds for small apps.
- **Slow regressions show up late.** An older crash that starts firing for 0.5% more users per day
  raised a HOLD about 40 hours later and never reached HALT within the week.

### Share your numbers

Real numbers from live apps will replace the simulation over time, and they decide which rules get
tuned first. If you run release-watch on a real release, please share what happened: open a
["Share your release stats" issue](https://github.com/diasjakupov/release-watch/issues/new?template=release-stats.yml),
post in [Discussions](https://github.com/diasjakupov/release-watch/discussions), or send a pull request
that adds your row to [docs/benchmarks.md](docs/benchmarks.md#real-world-results). Platform, rough
user count, verdicts seen and time to HALT (or alerts you didn't need) are enough. Leave out app ids
and anything private.

## FAQ

### How do I stop a bad Google Play staged rollout automatically when crashes spike?

release-watch checks the release every hour and rates it HALT when crash-free users drop, Play crash
or ANR rates pass Google's bad-behaviour lines, or a new fatal crash spreads. It alerts Slack or
Telegram right away. With `allow_writes: true`, your AI agent can then call `halt_rollout` with
`confirm: true`. It never halts on its own without that confirmed call.

### Can it pause an App Store phased release on a crash spike?

Yes, the same way: the agent calls `pause_phased_release` with `confirm: true`, and
`resume_phased_release` once a fix is out. This needs an App Store Connect API key.

### Does it work with Claude Code, Claude Desktop, Cursor or other AI agents?

It works with any MCP client that supports Streamable HTTP or stdio. The README shows the Claude Code
command; [docs/setup.md](docs/setup.md) has a stdio config for clients that start servers themselves.

### Is it self-hosted? What data leaves my server?

Yes. Your keys stay on your machine. The server only calls the Crashlytics, Google Play and App Store
Connect APIs, plus the sources and alert channels you set up. Whatever your agent asks for (crash numbers,
issue titles, a short stack) goes to that agent and the model behind it, so pick an agent you trust
with crash data.

### Is this a release automation tool like fastlane?

No. It doesn't build, sign or upload anything. It watches what you already shipped and works next to
fastlane or any CI.

### How is it different from Crashlytics alerts?

Crashlytics can tell you about new or trending issues. release-watch adds one verdict per release that
combines crash numbers with the rollout state on both stores, compares against the previous version,
and lets an agent act on it.

### Why not just give my agent the Grafana, Amplitude and Sentry MCP servers?

Do, they are good for digging into a problem. release-watch answers a narrower question: is this release
safe to push further? It fetches the same few numbers every hour, for this version and the one before it,
applies fixed rules, and alerts you when no agent is running. An agent with three separate servers has to
work that out again each time.

### How is it different from Runway?

[Runway](https://www.runway.team/use-case/rollouts) is a hosted commercial product that covers the whole
release process, and it can pause an unhealthy rollout by itself. If you want that, look at it first.
release-watch does one part, for free, on your own server: the health verdict, with rules you can read
and any PromQL query as an input. It never changes a rollout without a confirmed call.

### Do I need all of Crashlytics, Play and App Store Connect?

No. Each source is optional. The verdict uses what you configure and lists what was missing.

### Is it ready for production?

Not yet. It's alpha and hasn't watched a release on a real app. See the known gaps below.

## Known gaps

- Crashlytics data comes from the **v1alpha** REST API (`reports/topVersions`, `reports/topIssues`).
  Whether it fills crash-free users and user counts per version hasn't been confirmed live.
- Sentry and Amplitude haven't been run against their real APIs. For Amplitude, check that an event nobody
  triggered comes back as 0 and not as an empty answer, which release-watch reads as "no data".
- Grafana signals work with Prometheus data sources. Loki and SQL data sources aren't supported yet.
- `get_issue` only opens Crashlytics issues. Sentry issues come with a link.
- Play Reporting crash and ANR rates are assumed to be fractions and are multiplied by 100.
- Whether Play's read-only permissions are enough to read the rollout (it opens and deletes an edit),
  and the exact name of the release permission, are unconfirmed.
- The minimum App Store Connect role for phased release changes is unconfirmed.
- The full multi-stage `docker build` hasn't been run end to end; the runtime image has.
- No OAuth or public hosting mode yet. Run it on localhost or behind TLS.

## Feedback welcome

This is my first open source project, so feedback of any kind is very welcome: bugs, confusing docs,
a rule that fires too often, or a feature you'd want before trying it. Open an
[issue](https://github.com/diasjakupov/release-watch/issues) or start a
[discussion](https://github.com/diasjakupov/release-watch/discussions).

If you run it on a real app, telling me what matched the Firebase and Play consoles and what didn't is
the most useful thing you can send. See [CONTRIBUTING.md](CONTRIBUTING.md).

## Development

```bash
./gradlew test        # unit tests, all against fakes
./gradlew benchmark   # simulated release benchmark, writes build/benchmark/RESULTS.md
```

Kotlin 2.4, Ktor 3, the official MCP Kotlin SDK and SQLite. [MIT licensed](LICENSE).
