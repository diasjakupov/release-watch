# Benchmarks

## Simulated results

All numbers below are SIMULATED. They come from synthetic iOS phased releases replayed hour by hour
through the real watcher, rules, alert policy and store, with only the Crashlytics API faked.
No real app or real crash data is involved. Seed: 42. Reproduce with `./gradlew benchmark`.

### Clean releases (false alarms)

| Scenario | Checks | Releases with any alert | Alerts per release |
|---|---|---|---|
| Clean release, 50,000 daily users, 0.4% of users crash per day (same as the previous version) (200 runs) | hourly (release-watch) | 2% | 0.02 |
| Clean release, 50,000 daily users, 0.4% of users crash per day (same as the previous version) (200 runs) | daily check, same rules | 1% | 0.01 |
| Clean release, small app with 2,000 daily users (200 runs) | hourly (release-watch) | 28% | 0.40 |
| Clean release, small app with 2,000 daily users (200 runs) | daily check, same rules | 16% | 0.16 |
| Clean release, 50,000 daily users, 25% of Crashlytics calls fail (200 runs) | hourly (release-watch) | 1% | 0.01 |
| Clean release, 50,000 daily users, 25% of Crashlytics calls fail (200 runs) | daily check, same rules | 0% | 0.00 |

### Bad releases (detection)

Hours are counted from the moment the bug starts crashing users. "Bug crashes before HALT" is how many users the bug had crashed when the HALT alert went out.

| Scenario | Checks | HALT alert sent | Hours to first alert (median) | Hours to HALT (median / p90) | Users on the build at HALT | Bug crashes before HALT | Bug crashes by day 7 if nobody acts |
|---|---|---|---|---|---|---|---|
| Bad build: a new crash hits 2% of users per day from the first hour (100 runs) | hourly (release-watch) | 100% | 17 | 19 / 34 | 397 | 5 | 1,434 |
| Bad build: a new crash hits 2% of users per day from the first hour (100 runs) | daily check, same rules | 100% | 31 | 35 / 50 | 800 | 12 | 1,434 |
| Same bad build in a small app with 2,000 daily users (100 runs) | hourly (release-watch) | 100% | 97 | 97 / 101 | 216 | 5 | 56 |
| Same bad build in a small app with 2,000 daily users (100 runs) | daily check, same rules | 100% | 109 | 110 / 119 | 338 | 8 | 56 |
| An older crash starts firing for 0.5% more users per day at hour 30, with no new-issue signal (100 runs) | hourly (release-watch) | 0% | 40 | - / - | - | - | 360 |
| An older crash starts firing for 0.5% more users per day at hour 30, with no new-issue signal (100 runs) | daily check, same rules | 0% | 63 | - / - | - | - | 360 |
| The 2% crash, with 25% of Crashlytics calls failing (100 runs) | hourly (release-watch) | 100% | 18 | 20 / 34 | 402 | 5 | 1,434 |
| The 2% crash, with 25% of Crashlytics calls failing (100 runs) | daily check, same rules | 100% | 37 | 42 / 62 | 888 | 16 | 1,434 |

### Model

- iOS phased release: 1, 2, 5, 10, 20, 50, 100% of daily users on days 1 to 7; people pick up the update with a 12-hour time constant.
- Every user has the same hourly chance to crash. Known causes crash 0.4% of users per day on both versions; a bug adds its own rate.
- The previous version is stable with 40,000 users. Default thresholds from config.example.yaml.
- The "daily check" row runs the same rules once every 24 hours at a random hour, as a stand-in for someone opening Crashlytics once a day. It doesn't model a person reading the numbers differently.
- Not modelled: Crashlytics reporting delay, the 72-hour window rolling past the release start, per-device differences, Play vitals.

### What the simulation says

- Checking every hour instead of once a day sends the HALT alert for a clear crash spike about 16 hours
  sooner (median), with half as many users on the bad build.
- Failing API calls barely change hourly detection, because a check with no data keeps the last
  verdict instead of reading as a recovery.
- Small apps are the weak spot: fixed percentage thresholds are noisy on a few hundred users, and a
  phased release takes days to reach `min_users`. Lower `min_users` and widen the HOLD thresholds,
  or accept more HOLD alerts.
- A slow regression with no new-issue signal raises a HOLD but not a HALT within a week, because the
  crash-free number is cumulative over the window and moves slowly.

### Reproduce or change it

```bash
./gradlew benchmark              # seed 42, writes build/benchmark/RESULTS.md
./gradlew benchmark -Pseed=7     # another seed
```

The scenarios are in `src/test/kotlin/io/github/diasjakupov/releasewatch/bench/ReleaseBenchmark.kt`.
If you change the rules or the alert policy, include the before and after tables in your pull request.

## Real-world results

None yet. This section will hold numbers from real releases once release-watch has run on a live app:
time from a bad build reaching users to the first alert, alerts on clean releases, and how often the
numbers matched the Firebase and Play consoles.

To add yours, open a "Share your release stats" issue or send a pull request with a row here:

| Platform | Daily users | Rollout | Release | First HOLD / HALT alert | Alerts not needed | Matched consoles | Version |
|---|---|---|---|---|---|---|---|
| | | | clean or bad | hours from start | | yes / partly / no | |
