# Contributing

Thanks for looking. The most useful contribution right now is a report from a real app.

## Reporting a run on a real app

Open an issue with:

- Which stores and sources you set up (Crashlytics, Play vitals, Play rollout, App Store Connect).
- The output of `check-keys` and `check-once`, with app ids and anything private removed.
- Whether the numbers in `get_release_health` match the Firebase and Play consoles, and which don't.

Never paste keys, tokens, webhook URLs or service account files into an issue.

## Code changes

1. Open an issue first for anything bigger than a bug fix.
2. `./gradlew test` must pass. Add a test with a faked API response for any new API call.
3. If you change the rules or the alert policy, run `./gradlew benchmark` and paste the before and
   after tables in the pull request.
4. Keep the safety defaults: writes off, `confirm: true` for every write, no secret in logs or
   tool output.

By contributing you agree that your code is released under the MIT license in [LICENSE](LICENSE).
