package io.github.mangi.eta.agent.context

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Process
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.system.exitProcess
import org.json.JSONObject

/**
 * 由 Eta 已授权 Root 执行器通过 app_process 启动的只读 DMP SQLite 快照查询入口。
 * 仅复制目标资源数据库到临时目录后以只读模式执行，不触碰源库权限或内容。
 */
internal object DmpSqliteQueryMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val result: DmpQueryResult = try {
            executeFromStdin()
        } catch (_: Throwable) {
            DmpQueryResult.Failure("DMP_PROVIDER_ERROR")
        }
        val encoded = DmpSqliteProtocol.encodeResult(result).toString()
        val payload = if (encoded.toByteArray(Charsets.UTF_8).size <= DmpSqliteProtocol.MAX_OUTPUT_BYTES) {
            encoded
        } else {
            DmpSqliteProtocol.encodeResult(DmpQueryResult.Failure("DMP_OUTPUT_LIMIT")).toString()
        }
        println(DmpSqliteProtocol.MARKER + payload)
        exitProcess(0)
    }

    private fun executeFromStdin(): DmpQueryResult {
        if (Process.myUid() != 0) return DmpQueryResult.Failure("ROOT_REQUIRED")
        val input = System.`in`.readNBytes(DmpSqliteProtocol.MAX_INPUT_BYTES + 1)
        if (input.size > DmpSqliteProtocol.MAX_INPUT_BYTES) {
            return DmpQueryResult.Failure("DMP_INVALID_QUERY")
        }
        val requestJson = runCatching { JSONObject(input.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return DmpQueryResult.Failure("DMP_INVALID_QUERY")
        val request = DmpSqliteProtocol.decodeRequest(requestJson)
            ?: return DmpQueryResult.Failure("DMP_INVALID_QUERY")
        val sourcePath = DmpSqliteProtocol.resolveDatabasePath(request.userId, request.query.resource)
            ?: return DmpQueryResult.Failure("DMP_INVALID_QUERY")
        val sourceFile = File(sourcePath)
        val sourceNio = sourceFile.toPath()
        if (!Files.exists(sourceNio, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(sourceNio) ||
            !Files.isRegularFile(sourceNio, LinkOption.NOFOLLOW_LINKS)
        ) {
            return DmpQueryResult.Failure("DMP_RESOURCE_UNAVAILABLE")
        }
        val sourceSize = Files.size(sourceNio)
        if (sourceSize == 0L) return DmpQueryResult.Failure("DMP_RESOURCE_UNAVAILABLE")
        if (sourceSize > DmpSqliteProtocol.MAX_DATABASE_BYTES) {
            return DmpQueryResult.Failure("DMP_OUTPUT_LIMIT")
        }
        val header = ByteArray(16)
        val headerComplete = runCatching {
            sourceFile.inputStream().use { input ->
                var offset = 0
                while (offset < header.size) {
                    val count = input.read(header, offset, header.size - offset)
                    if (count < 0) break
                    offset += count
                }
                offset == header.size
            }
        }.getOrDefault(false)
        if (!headerComplete || !DmpSqliteProtocol.isPlaintextSqliteHeader(header)) {
            return DmpQueryResult.Failure("DMP_DATABASE_ENCRYPTED")
        }
        val snapshotDir = createSnapshotDir(request.userId)
            ?: return DmpQueryResult.Failure("DMP_PROVIDER_ERROR")
        return try {
            val snapshotDb = File(snapshotDir, "snapshot.db")
            createConsistentSnapshot(sourceFile, snapshotDb)
            openAndQuery(snapshotDb, request.query)
        } finally {
            if (!deleteRecursively(snapshotDir)) {
                System.err.println("DMP_SNAPSHOT_CLEANUP_FAILED:${snapshotDir.absolutePath}")
            }
        }
    }

    /** VACUUM INTO runs a SQLite read transaction and produces a self-contained, WAL-consistent DB. */
    private fun createConsistentSnapshot(source: File, destination: File) {
        val db = SQLiteDatabase.openDatabase(
            source.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        )
        db.use { database ->
            val escapedPath = destination.absolutePath.replace("'", "''")
            database.execSQL("VACUUM INTO '$escapedPath'")
        }
        if (!destination.isFile || destination.length() <= 0L) {
            throw SQLiteException("SQLite snapshot was not created")
        }
    }

    private fun openAndQuery(snapshotDb: File, query: DmpQuery): DmpQueryResult {
        val db = try {
            SQLiteDatabase.openDatabase(
                snapshotDb.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
        } catch (_: SQLiteException) {
            return DmpQueryResult.Failure("DMP_PROVIDER_ERROR")
        }
        return db.use { database ->
            database.rawQuery("PRAGMA query_only = ON", null).use { it.moveToFirst() }
            try {
                executeQuery(database, query)
            } catch (exception: SQLiteException) {
                val message = exception.message
                when {
                    DmpSqliteProtocol.hasMissingColumn(message) -> DmpQueryResult.Failure(
                        "DMP_COLUMN_MISSING",
                        DmpSqliteProtocol.classifyMissingColumn(query, message.orEmpty()),
                    )
                    DmpSqliteProtocol.hasMissingTable(message) ->
                        DmpQueryResult.Failure("DMP_RESOURCE_UNAVAILABLE")
                    else -> DmpQueryResult.Failure("DMP_PROVIDER_ERROR")
                }
            }
        }
    }

    private fun executeQuery(database: SQLiteDatabase, query: DmpQuery): DmpQueryResult {
        val sql = DmpSqliteProtocol.buildSql(query.copy(limit = query.limit + 1))
        val rows = ArrayList<Map<String, String?>>()
        val truncatedFields = linkedSetOf<String>()
        database.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                if (rows.size >= query.limit) return DmpQueryResult.Failure("DMP_OUTPUT_LIMIT")
                val row = linkedMapOf<String, String?>()
                for (index in query.projection.indices) {
                    val projection = query.projection[index]
                    val raw: String? = when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index).toString()
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getString(index)
                        Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                        Cursor.FIELD_TYPE_BLOB -> return DmpQueryResult.Failure("DMP_BINARY_TEXT")
                        else -> return DmpQueryResult.Failure("DMP_OUTPUT_INVALID")
                    }
                    if (raw == null) {
                        row[projection.name] = null
                    } else {
                        if ('\u0000' in raw) return DmpQueryResult.Failure("DMP_BINARY_TEXT")
                        val (bounded, truncated) = DmpSqliteProtocol.truncateCellText(raw, projection.maxChars)
                        row[projection.name] = bounded
                        if (truncated) truncatedFields += projection.name
                    }
                }
                rows += row
            }
        }
        return DmpQueryResult.Success(rows, truncatedFields)
    }

    private fun createSnapshotDir(userId: Int): File? {
        val candidates = listOf(File("/data/user/$userId/${DmpSqliteProtocol.APP_PACKAGE}/cache"))
        val base = candidates.firstOrNull { dir ->
            val path = dir.toPath()
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)
        } ?: return null
        return runCatching {
            val dir = Files.createTempDirectory(base.toPath(), DmpSqliteProtocol.SNAPSHOT_PREFIX)
            Files.setPosixFilePermissions(dir, setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ))
            dir.toFile()
        }.getOrNull()
    }

    private fun deleteRecursively(dir: File): Boolean {
        return try {
            val children = dir.listFiles() ?: return !dir.exists()
            children.all { child -> !child.exists() || child.delete() } && (!dir.exists() || dir.delete())
        } catch (_: Exception) {
            false
        }
    }
}
