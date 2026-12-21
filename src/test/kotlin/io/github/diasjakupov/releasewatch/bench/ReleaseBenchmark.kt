package io.github.diasjakupov.releasewatch.bench

import io.github.diasjakupov.releasewatch.FakeServer
import io.github.diasjakupov.releasewatch.alerts.AlertMessage
import io.github.diasjakupov.releasewatch.alerts.Notifier
import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.config.IosAppConfig
import io.github.diasjakupov.releasewatch.config.StorageConfig
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsApi
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.fakeTokens
import io.github.diasjakupov.releasewatch.json
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.store.Store
import io.github.diasjakupov.releasewatch.watch.Watcher
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Simulated release benchmark.
 *
 * Replays synthetic iOS phased releases hour by hour through the real Watcher, ReleaseService,
 * CrashlyticsSource, HealthEvaluator, AlertPolicy and SQLite store. Only the Crashlytics HTTP API is
 * replaced, by a fake that answers from the simulated crash data. Nothing here is real-world data.
 *
 * Run: ./gradlew benchmark   (writes build/benchmark/RESULTS.md)
 */

// ---------- simulation model ----------

/** iOS phased release: 1, 2, 5, 10, 20, 50, 100% on days 1..7. */
private val PHASED = doubleArrayOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0)
private const val HOURS = 7 * 24

data class Scenario(
    val name: String,
    val description: String,
    /** Daily active users of the app across all versions. */
    val audience: Int,
    /** Share of users who crash at least once per day, on any version, from known causes. */
    val baseDailyCrash: Double = 0.004,
    /** Extra share of users per day that the bug crashes, from bugStartHour on. Zero for a clean release. */
    val bugDailyCrash: Double = 0.0,
    val bugStartHour: Int = 0,
    /** True when Crashlytics flags the bug as a new issue first seen in this version. */
    val bugIsNewIssue: Boolean = true,
    /** Chance that a Crashlytics call fails with 503 in a given hour. */
    val apiFailureRate: Double = 0.0,
    val runs: Int,
) {
    val isBad get() = bugDailyCrash > 0
}

/** One simulated release: per hour, users on the new version and crashed users by cause. */
class Trajectory(val users: LongArray, val baseCrashed: LongArray, val bugCrashed: LongArray, val apiDown: BooleanArray)

private fun hazard(daily: Double) = -ln(1 - daily) / 24.0

fun simulate(s: Scenario, rng: Random): Trajectory {
    val users = LongArray(HOURS + 1)
    val base = LongArray(HOURS + 1)
    val bug = LongArray(HOURS + 1)
    val down = BooleanArray(HOURS + 1)
    var active = 0L
    var crashedBase = 0L
    var crashedBug = 0L
    val hBase = hazard(s.baseDailyCrash)
    val hBug = hazard(s.bugDailyCrash)
    for (h in 1..HOURS) {
        // Users who have this version: the phased share, picked up as people open the app (time constant 12h).
        val day = min((h - 1) / 24, 6)
        val sinceStep = h - day * 24
        val prevShare = if (day == 0) 0.0 else PHASED[day - 1]
        val share = prevShare + (PHASED[day] - prevShare) * (1 - exp(-sinceStep / 12.0))
        val target = (s.audience * share / 100.0).roundToLong()
        active = max(active, target)
        val healthy = active - crashedBase - crashedBug
        val newBase = binomial(healthy, 1 - exp(-hBase), rng)
        val newBug = if (s.isBad && h > s.bugStartHour) binomial(healthy - newBase, 1 - exp(-hBug), rng) else 0
        crashedBase += newBase
        crashedBug += newBug
        users[h] = active
        base[h] = crashedBase
        bug[h] = crashedBug
        down[h] = rng.nextDouble() < s.apiFailureRate
    }
    return Trajectory(users, base, bug, down)
}

/** Binomial draw: exact for small n*p, normal approximation otherwise. */
private fun binomial(n: Long, p: Double, rng: Random): Long {
    if (n <= 0 || p <= 0) return 0
    val mean = n * p
    if (mean < 30) {
        // Poisson approximation by Knuth's method; fine for small p.
        val l = exp(-mean)
        var k = 0L
        var prod = rng.nextDouble()
        while (prod > l) { k++; prod *= rng.nextDouble() }
        return min(k, n)
    }
    val sd = sqrt(mean * (1 - p))
    val u1 = rng.nextDouble().coerceAtLeast(1e-12)
    val u2 = rng.nextDouble()
    val z = sqrt(-2 * ln(u1)) * kotlin.math.cos(2 * Math.PI * u2)
    return (mean + z * sd).roundToLong().coerceIn(0, n)
}

// ---------- replay through the real watcher ----------

private class SimClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

private class RecordingNotifier : Notifier {
    override val name = "bench"
    var hour = 0
    val alerts = mutableListOf<Pair<Int, Verdict>>()
    val texts = mutableListOf<Pair<Int, String>>()
    override suspend fun send(message: AlertMessage) {
        alerts += hour to message.verdict
        texts += hour to message.plainText()
    }
}

data class RunResult(val alerts: List<Pair<Int, Verdict>>, val trajectory: Trajectory, val texts: List<Pair<Int, String>> = emptyList(), val verdicts: Map<Int, String> = emptyMap())

private val START: Instant = Instant.parse("2027-01-04T00:00:00Z")
private const val PREV_USERS = 40_000L

fun replay(s: Scenario, t: Trajectory, checkEveryHours: Int, firstCheckHour: Int = 1, lastHour: Int = HOURS): RunResult = runBlocking {
    val verdicts = sortedMapOf<Int, String>()
    val clock = SimClock(START)
    var hour = 0
    val server = FakeServer { req ->
        val path = req.url.encodedPath
        when {
            t.apiDown[hour] -> json("""{"error":{"message":"backend unavailable"}}""", HttpStatusCode.ServiceUnavailable)
            path.endsWith("/reports/topVersions") -> json(versionsJson(t, hour, s))
            path.endsWith("/reports/topIssues") -> json(issuesJson(t, hour, s))
            else -> json("""{"error":{"message":"not found"}}""", HttpStatusCode.NotFound)
        }
    }
    val config = Config(
        storage = StorageConfig(sqlitePath = ":memory:"),
        apps = listOf(AppConfig(id = "sim", name = "Sim", firebaseProject = "sim", ios = IosAppConfig(appStoreId = "1", firebaseAppId = "1:1:ios:sim"))),
    )
    val service = ReleaseService(config, CrashlyticsSource(CrashlyticsApi(server.client, fakeTokens), clock), null, null, null, clock)
    val notifier = RecordingNotifier()
    Store(":memory:").use { store ->
        val watcher = Watcher(config, service, store, listOf(notifier), clock)
        var h = firstCheckHour
        while (h <= lastHour) {
            hour = h
            notifier.hour = h
            clock.now = START.plusSeconds(h * 3600L)
            val o = watcher.checkAll().single()
            verdicts[h] = when {
                o.verdict == null -> "no data (API error), last verdict kept"
                o.waitingForData -> "${o.verdict} (waiting for data)"
                else -> o.verdict.name
            }
            h += checkEveryHours
        }
    }
    RunResult(notifier.alerts.toList(), t, notifier.texts.toList(), verdicts)
}

private fun versionsJson(t: Trajectory, h: Int, s: Scenario): String {
    val users = t.users[h]
    val crashed = t.baseCrashed[h] + t.bugCrashed[h]
    val cfu = if (users > 0) 100.0 * (users - crashed) / users else 100.0
    // Previous version: large and stable, at the base crash-free level over a 72h window.
    val prevCfu = 100.0 * (1 - (1 - exp(-hazard(s.baseDailyCrash) * 72)))
    return """{"groups":[
      {"version":{"displayVersion":"2.0.0","buildVersion":"200","displayName":"2.0.0 (200)"},
       "metrics":[{"crashFreeUsersPercentage":${fmt(cfu)},"totalUsersCount":"$users","impactedUsersCount":"$crashed"}]},
      {"version":{"displayVersion":"1.9.0","buildVersion":"190","displayName":"1.9.0 (190)"},
       "metrics":[{"crashFreeUsersPercentage":${fmt(prevCfu)},"totalUsersCount":"$PREV_USERS"}]}
    ]}"""
}

private fun issuesJson(t: Trajectory, h: Int, s: Scenario): String {
    val groups = mutableListOf<String>()
    // Known crash that every version has. Not new, not regressed.
    groups += """{"issue":{"id":"known","title":"Known crash","errorType":"FATAL","firstSeenVersion":"1.4.0"},
       "metrics":[{"impactedUsersCount":"${t.baseCrashed[h]}","eventsCount":"${t.baseCrashed[h] * 2}"}]}"""
    if (t.bugCrashed[h] > 0) {
        groups += if (s.bugIsNewIssue) {
            """{"issue":{"id":"bug","title":"Crash in the new code","errorType":"FATAL","firstSeenVersion":"2.0.0","signals":[{"signal":"SIGNAL_FRESH"}]},
               "metrics":[{"impactedUsersCount":"${t.bugCrashed[h]}","eventsCount":"${t.bugCrashed[h] * 2}"}]}"""
        } else {
            // A crash path that existed before and now fires more often: Crashlytics gives no new-issue signal.
            """{"issue":{"id":"old","title":"Older crash, now more common","errorType":"FATAL","firstSeenVersion":"1.7.0"},
               "metrics":[{"impactedUsersCount":"${t.bugCrashed[h]}","eventsCount":"${t.bugCrashed[h] * 2}"}]}"""
        }
    }
    return """{"groups":[${groups.joinToString(",")}]}"""
}

private fun fmt(v: Double) = String.format(Locale.ROOT, "%.4f", v)

// ---------- metrics ----------

data class Row(
    val scenario: Scenario,
    val strategy: String,
    val anyAlertRate: Double,
    val haltAlertRate: Double,
    val falseAlertsPerRelease: Double?,
    val medianHoursToHalt: Double?,
    val p90HoursToHalt: Double?,
    val medianHoursToFirstAlert: Double?,
    val medianUsersAtHalt: Double?,
    val medianBugCrashesBeforeHalt: Double?,
    val medianBugCrashesBy7d: Double?,
)

private fun median(xs: List<Double>) = percentile(xs, 0.5)
private fun percentile(xs: List<Double>, q: Double): Double? {
    if (xs.isEmpty()) return null
    val s = xs.sorted()
    val i = ((s.size - 1) * q)
    val lo = s[i.toInt()]
    val hi = s[min(i.toInt() + 1, s.size - 1)]
    return lo + (hi - lo) * (i - i.toInt())
}

fun measure(s: Scenario, strategy: String, everyHours: Int, seed: Int): Row {
    val haltDelays = mutableListOf<Double>()
    val firstDelays = mutableListOf<Double>()
    val usersAtHalt = mutableListOf<Double>()
    val crashesBeforeHalt = mutableListOf<Double>()
    val crashesBy7d = mutableListOf<Double>()
    var anyAlert = 0
    var halted = 0
    var falseAlerts = 0
    repeat(s.runs) { run ->
        val rng = Random(seed * 100_003 + run)
        val t = simulate(s, rng)
        // A daily check happens at a random hour of the first day, then every 24h.
        val first = if (everyHours == 1) 1 else 1 + Random(seed * 7 + run).nextInt(everyHours)
        val r = replay(s, t, everyHours, first)
        val alerts = r.alerts.filter { it.second != Verdict.GO }
        if (alerts.isNotEmpty()) anyAlert++
        if (!s.isBad) falseAlerts += alerts.size
        val onset = s.bugStartHour
        alerts.firstOrNull()?.let { firstDelays += (it.first - onset).toDouble() }
        val halt = alerts.firstOrNull { it.second == Verdict.HALT }
        if (halt != null) {
            halted++
            haltDelays += (halt.first - onset).toDouble()
            usersAtHalt += t.users[halt.first].toDouble()
            crashesBeforeHalt += t.bugCrashed[halt.first].toDouble()
        }
        if (s.isBad) crashesBy7d += t.bugCrashed[HOURS].toDouble()
    }
    return Row(
        scenario = s,
        strategy = strategy,
        anyAlertRate = anyAlert.toDouble() / s.runs,
        haltAlertRate = halted.toDouble() / s.runs,
        falseAlertsPerRelease = if (s.isBad) null else falseAlerts.toDouble() / s.runs,
        medianHoursToHalt = median(haltDelays),
        p90HoursToHalt = percentile(haltDelays, 0.9),
        medianHoursToFirstAlert = median(firstDelays),
        medianUsersAtHalt = median(usersAtHalt),
        medianBugCrashesBeforeHalt = median(crashesBeforeHalt),
        medianBugCrashesBy7d = median(crashesBy7d),
    )
}

// ---------- scenarios and report ----------

val SCENARIOS = listOf(
    Scenario("clean", "Clean release, 50,000 daily users, 0.4% of users crash per day (same as the previous version)", audience = 50_000, runs = 200),
    Scenario("clean-small", "Clean release, small app with 2,000 daily users", audience = 2_000, runs = 200),
    Scenario("clean-flaky", "Clean release, 50,000 daily users, 25% of Crashlytics calls fail", audience = 50_000, apiFailureRate = 0.25, runs = 200),
    Scenario("crash-spike", "Bad build: a new crash hits 2% of users per day from the first hour", audience = 50_000, bugDailyCrash = 0.02, runs = 100),
    Scenario("crash-spike-small", "Same bad build in a small app with 2,000 daily users", audience = 2_000, bugDailyCrash = 0.02, runs = 100),
    Scenario("slow-regression", "An older crash starts firing for 0.5% more users per day at hour 30, with no new-issue signal", audience = 50_000, bugDailyCrash = 0.005, bugStartHour = 30, bugIsNewIssue = false, runs = 100),
    Scenario("crash-spike-flaky", "The 2% crash, with 25% of Crashlytics calls failing", audience = 50_000, bugDailyCrash = 0.02, apiFailureRate = 0.25, runs = 100),
)

fun main(args: Array<String>) {
    val seed = args.firstOrNull()?.toIntOrNull() ?: 42
    val out = File(args.getOrNull(1) ?: "build/benchmark/RESULTS.md")
    val rows = SCENARIOS.flatMap { s ->
        listOf(measure(s, "hourly (release-watch)", 1, seed), measure(s, "daily check, same rules", 24, seed))
    }
    val text = report(rows, seed)
    out.parentFile.mkdirs()
    out.writeText(text)
    println(text)
    println("Written to ${out.path}")
}

private fun n(v: Double?, digits: Int = 0) = v?.let { String.format(Locale.ROOT, "%,.${digits}f", it) } ?: "-"
private fun pc(v: Double) = String.format(Locale.ROOT, "%.0f%%", v * 100)

fun report(rows: List<Row>, seed: Int): String = buildString {
    appendLine("# Simulated release benchmark")
    appendLine()
    appendLine("All numbers below are SIMULATED. They come from synthetic iOS phased releases replayed hour by hour")
    appendLine("through the real watcher, rules, alert policy and store, with only the Crashlytics API faked.")
    appendLine("No real app or real crash data is involved. Seed: $seed. Reproduce with `./gradlew benchmark`.")
    appendLine()
    appendLine("## Clean releases (false alarms)")
    appendLine()
    appendLine("| Scenario | Checks | Releases with any alert | Alerts per release |")
    appendLine("|---|---|---|---|")
    rows.filter { !it.scenario.isBad }.forEach {
        appendLine("| ${it.scenario.description} (${it.scenario.runs} runs) | ${it.strategy} | ${pc(it.anyAlertRate)} | ${n(it.falseAlertsPerRelease, 2)} |")
    }
    appendLine()
    appendLine("## Bad releases (detection)")
    appendLine()
    appendLine("Hours are counted from the moment the bug starts crashing users. \"Bug crashes before HALT\" is how many users the bug had crashed when the HALT alert went out.")
    appendLine()
    appendLine("| Scenario | Checks | HALT alert sent | Hours to first alert (median) | Hours to HALT (median / p90) | Users on the build at HALT | Bug crashes before HALT | Bug crashes by day 7 if nobody acts |")
    appendLine("|---|---|---|---|---|---|---|---|")
    rows.filter { it.scenario.isBad }.forEach {
        appendLine("| ${it.scenario.description} (${it.scenario.runs} runs) | ${it.strategy} | ${pc(it.haltAlertRate)} | ${n(it.medianHoursToFirstAlert)} | ${n(it.medianHoursToHalt)} / ${n(it.p90HoursToHalt)} | ${n(it.medianUsersAtHalt)} | ${n(it.medianBugCrashesBeforeHalt)} | ${n(it.medianBugCrashesBy7d)} |")
    }
    appendLine()
    appendLine("## Model")
    appendLine()
    appendLine("- iOS phased release: 1, 2, 5, 10, 20, 50, 100% of daily users on days 1 to 7; people pick up the update with a 12-hour time constant.")
    appendLine("- Every user has the same hourly chance to crash. Known causes crash 0.4% of users per day on both versions; a bug adds its own rate.")
    appendLine("- The previous version is stable with 40,000 users. Default thresholds from config.example.yaml.")
    appendLine("- The \"daily check\" row runs the same rules once every 24 hours at a random hour, as a stand-in for someone opening Crashlytics once a day. It doesn't model a person reading the numbers differently.")
    appendLine("- Not modelled: Crashlytics reporting delay, the 72-hour window rolling past the release start, per-device differences, Play vitals.")
}

/** One hourly run of the crash-spike scenario as a plain transcript, for the demo GIF. */
object DemoTranscript {
    @JvmStatic fun main(args: Array<String>) {
        val s = SCENARIOS.first { it.name == "crash-spike" }
        val t = simulate(s, Random(args.firstOrNull()?.toIntOrNull() ?: 4242))
        val r = replay(s, t, 1, 1, lastHour = 36)
        val haltHour = r.alerts.firstOrNull { it.second == Verdict.HALT }?.first ?: 36
        val out = StringBuilder()
        for ((h, v) in r.verdicts) {
            if (h > haltHour) break
            val users = t.users[h]
            val crashed = t.baseCrashed[h] + t.bugCrashed[h]
            val cfu = if (users > 0) 100.0 * (users - crashed) / users else 100.0
            out.appendLine(String.format(Locale.ROOT, "CHECK|hour %2d  2.0.0  users %4d  crash-free %6.2f%%  %s", h, users, cfu, v))
            r.texts.filter { it.first == h }.forEach { (_, text) -> text.lines().forEach { out.appendLine("ALERT|$it") } }
        }
        val file = File(args.getOrNull(1) ?: "build/benchmark/demo.txt")
        file.parentFile.mkdirs()
        file.writeText(out.toString())
        print(out)
    }
}
