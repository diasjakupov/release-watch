package io.github.diasjakupov.releasewatch.store

import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant

/**
 * SQLite file with two tables: one row per health check (snapshots) and a log of what
 * the watcher saw and sent (watch_log). Plain JDBC; WAL mode so a stdio process can read
 * while the HTTP server writes.
 */
class Store(path: String) : AutoCloseable {
    private val connection: Connection

    init {
        if (path != ":memory:") Path.of(path).toAbsolutePath().parent?.let { Files.createDirectories(it) }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        connection.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA busy_timeout=5000")
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS snapshots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    app TEXT NOT NULL,
                    platform TEXT NOT NULL,
                    version TEXT,
                    taken_at TEXT NOT NULL,
                    verdict TEXT NOT NULL,
                    waiting_for_data INTEGER NOT NULL,
                    report_json TEXT NOT NULL
                )
                """.trimIndent(),
            )
            st.execute("CREATE INDEX IF NOT EXISTS snapshots_app ON snapshots(app, platform, id)")
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS watch_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    app TEXT,
                    platform TEXT,
                    at TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    message TEXT NOT NULL
                )
                """.trimIndent(),
            )
            st.execute("CREATE INDEX IF NOT EXISTS watch_log_app ON watch_log(app, id)")
        }
    }

    data class Snapshot(
        val app: String,
        val platform: Platform,
        val version: String?,
        val takenAt: Instant,
        val verdict: Verdict,
        val waitingForData: Boolean,
        val reportJson: String,
    )

    data class LogEntry(val app: String?, val platform: Platform?, val at: Instant, val kind: LogKind, val message: String)

    enum class LogKind { CHECK, ALERT, ALERT_FAILED, ERROR, WRITE }

    suspend fun saveSnapshot(s: Snapshot) = io {
        connection.prepareStatement(
            "INSERT INTO snapshots(app, platform, version, taken_at, verdict, waiting_for_data, report_json) VALUES (?,?,?,?,?,?,?)",
        ).use { ps ->
            ps.setString(1, s.app)
            ps.setString(2, s.platform.id)
            ps.setString(3, s.version)
            ps.setString(4, s.takenAt.toString())
            ps.setString(5, s.verdict.name)
            ps.setInt(6, if (s.waitingForData) 1 else 0)
            ps.setString(7, s.reportJson)
            ps.executeUpdate()
        }
    }

    suspend fun latestSnapshot(app: String, platform: Platform): Snapshot? = io {
        connection.prepareStatement(
            "SELECT app, platform, version, taken_at, verdict, waiting_for_data, report_json FROM snapshots WHERE app=? AND platform=? ORDER BY id DESC LIMIT 1",
        ).use { ps ->
            ps.setString(1, app)
            ps.setString(2, platform.id)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null
                else Snapshot(
                    app = rs.getString(1),
                    platform = Platform.parse(rs.getString(2)),
                    version = rs.getString(3),
                    takenAt = Instant.parse(rs.getString(4)),
                    verdict = Verdict.valueOf(rs.getString(5)),
                    waitingForData = rs.getInt(6) == 1,
                    reportJson = rs.getString(7),
                )
            }
        }
    }

    /**
     * The worst verdict recorded for this app, platform and version since a time, counting a
     * "waiting for data" HOLD as GO. Null when there is none.
     */
    suspend fun worstVerdictSince(app: String, platform: Platform, version: String?, since: Instant): Verdict? = io {
        connection.prepareStatement(
            "SELECT verdict, waiting_for_data FROM snapshots WHERE app=? AND platform=? AND version IS ? AND taken_at >= ?",
        ).use { ps ->
            ps.setString(1, app)
            ps.setString(2, platform.id)
            ps.setString(3, version)
            ps.setString(4, since.toString())
            ps.executeQuery().use { rs ->
                var worst: Verdict? = null
                while (rs.next()) {
                    val v = if (rs.getInt(2) == 1) Verdict.GO else Verdict.valueOf(rs.getString(1))
                    if (worst == null || v.severity > worst.severity) worst = v
                }
                worst
            }
        }
    }

    suspend fun log(app: String?, platform: Platform?, kind: LogKind, message: String, at: Instant = Instant.now()) = io {
        connection.prepareStatement("INSERT INTO watch_log(app, platform, at, kind, message) VALUES (?,?,?,?,?)").use { ps ->
            ps.setString(1, app)
            ps.setString(2, platform?.id)
            ps.setString(3, at.toString())
            ps.setString(4, kind.name)
            ps.setString(5, message)
            ps.executeUpdate()
        }
    }

    suspend fun recentLog(app: String?, limit: Int): List<LogEntry> = io {
        val sql = if (app == null) {
            "SELECT app, platform, at, kind, message FROM watch_log ORDER BY id DESC LIMIT ?"
        } else {
            "SELECT app, platform, at, kind, message FROM watch_log WHERE app=? OR app IS NULL ORDER BY id DESC LIMIT ?"
        }
        connection.prepareStatement(sql).use { ps ->
            var i = 1
            if (app != null) ps.setString(i++, app)
            ps.setInt(i, limit)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(
                        LogEntry(
                            app = rs.getString(1),
                            platform = rs.getString(2)?.let(Platform::parse),
                            at = Instant.parse(rs.getString(3)),
                            kind = LogKind.valueOf(rs.getString(4)),
                            message = rs.getString(5),
                        ),
                    )
                }
            }
        }
    }

    /** One connection shared by coroutines, so calls are serialised on it. */
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { synchronized(connection) { block() } }

    override fun close() = connection.close()
}
