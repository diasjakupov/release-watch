# Sources: how each tool counts towards the verdict

release-watch gives one GO, HOLD or HALT per release. Every source adds to that one verdict, the worst
finding wins, and each reason names the source it came from. All sources are read-only.

There are two kinds:

- **Crash sources** (Crashlytics, Sentry, Play vitals) know crash-free users per version. They share the
  lines under `thresholds`.
- **Signals** (Grafana, Amplitude, any MCP server) are numbers you choose, such as API errors or failed
  checkouts. Each signal has its own lines.

| Source | How it finds the version | Tested against |
|---|---|---|
| Crashlytics | Version code (Android) or version name (iOS) | Faked answers only |
| Play vitals | Version code | Faked answers only |
| Sentry | Release name `package@version+build`, the mobile SDKs' default | Faked answers only |
| Grafana (Prometheus data sources) | `$version` or `$build` in your PromQL | Grafana 13.4.1 with Prometheus |
| Amplitude | The built-in `version` user property, or one you name | Faked answers only |
| Any MCP server over HTTP | `$version` or `$build` in the tool's arguments | Grafana's own MCP server |

## Set up a source

Connections go under `sources`. Keys stay in files, one secret per file.

```yaml
sources:
  sentry:
    org: my-org
    token_file: /keys/sentry-token          # org:read and event:read
    # url: https://de.sentry.io             # EU data or self-hosted
    # environment: production
  grafana:
    main:                                   # any name; you can have several
      url: https://grafana.example.com
      token_file: /keys/grafana-token       # service account, Viewer role
  amplitude:
    app:
      region: us                            # or eu
      api_key_file: /keys/amplitude-api-key
      secret_key_file: /keys/amplitude-secret-key
  mcp:
    other-tool:
      url: https://mcp.example.com/mcp
      token_file: /keys/other-tool-token    # leave out if it needs none
```

For Sentry, that plus `sentry_project` on the app's `android` or `ios` section is all it needs.
Sentry can stand in for Crashlytics or run next to it.

## Add a signal

```yaml
apps:
  - id: myapp
    # android, ios ...
    signals:
      - name: API error rate
        hold: 2                # 2% or more
        halt: 5
        worse_by_hold: 1       # 1 point worse than the previous version
        grafana:
          datasource_uid: prometheus-main
          query: >-
            100 * sum(increase(http_requests_total{app_version="$version", status=~"5.."}[$window]))
            / sum(increase(http_requests_total{app_version="$version"}[$window]))
          samples_query: sum(increase(http_requests_total{app_version="$version"}[$window]))

      - name: Checkout failures
        platforms: [android]
        hold: 3
        halt: 8
        amplitude:
          event: Checkout Failed
          out_of: Checkout Started   # default: _active, any active user of that version

      - name: Slow starts
        hold: 5
        mcp:
          tool: query_metrics
          arguments: '{"query": "slow_starts{version=\"$version\"}"}'
          value_path: data.0.value
          samples_path: data.0.count
```

| Setting | Meaning |
|---|---|
| `hold`, `halt` | Fixed lines, in the signal's own unit |
| `worse_by_hold`, `worse_by_halt` | How much worse than the previous version, in the same unit |
| `bad_when` | `above` (default) or `below`, for numbers that should stay high |
| `min_samples` | Not judged below this many samples. Defaults to `thresholds.min_users` |
| `required` | `true` keeps the release at HOLD while the number is missing |
| `scope` | `version` (default) or `app` |
| `unit`, `platforms` | Shown in reasons; limits the signal to `android` or `ios` |

With no lines, a signal is reported and never moves the verdict. That is a good way to start.

Queries can use `$version`, `$build`, `$platform`, `$app_id` and `$window` (the watch window, e.g. `72h`).
A query must return one number, so wrap it in `sum()` or `max()`.

Run `check-keys` to test every connection, then `check-once` to see each signal's number for this version
and the one before it.

## When a number can't be tied to a version

This decides whether a verdict means anything, so the rules are strict:

- **The query has no `$version` or `$build`:** the config is refused, unless you set `scope: app`. An app-wide
  number can raise a HOLD, marked "may not be this release", and never a HALT. It can't earn a GO either.
- **The previous version is past the halt line too:** it looks like an outage, not this release, so the
  signal says HOLD and not HALT.
- **No data for this version or the one before it:** you get "check how the query picks the version",
  because the label or property is probably wrong.
- **Too few samples, or no sample count at all:** too few means not judged. With no count, the crash tool's
  user count decides, and if that is missing too, HOLD is the most the signal can say.
- **A source stops answering:** GO says what was not counted. If that source raised the last HOLD or HALT,
  its word stands until it answers again or a new version ships.

If your backend metrics have no app version yet, send the version as a request header and add it as a label.
Keep it to the version name, since every label value is a new time series.

## Why these talk to the APIs directly

Grafana, Amplitude and Sentry each have an MCP server, and an agent can use those next to this one.
release-watch calls the plain APIs because its checks run every hour with nobody there: a fixed read-only key
works unattended, the answer has a known shape, and there is one less server to run.

The `mcp` source is for everything else. It only takes a fixed bearer token, only calls the one tool you
name, and refuses a tool its server doesn't mark as read-only. Servers that need a browser sign-in won't work.

## Add a source in code

Implement `SignalSource` (one number for one version) or `CrashSource` (crash-free users per version), give it
a block in `SourcesConfig.kt`, and build it in `AppGraph.kt`. The rules, comparison and alerts come for free.
