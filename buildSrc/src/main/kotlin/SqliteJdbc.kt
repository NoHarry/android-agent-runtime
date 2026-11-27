/**
 * The SQLite JDBC driver the session log's tests run on (`docs/design/log-as-source-detail.md` 1.2): the runtime and the
 * app server carry it only for their tests; a JVM host with storage adds it itself.
 */
const val SQLITE_JDBC_VERSION = "3.50.3.0"
