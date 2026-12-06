package com.ohmymeme.app

import android.annotation.SuppressLint
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * 应用默认外部目录与内部目录互转：迁移数据库、清单与 cache/thumbnails 原图/缩略图。
 * 仅在非 SAF 自定义目录模式下可用；迁移失败时回滚到原目录。
 */
object StorageMigrator {

    private const val TAG = "OhMyMeme/StorageMigrator"
    private const val RESERVE_BYTES = 8L * 1024 * 1024

    data class Result(val ok: Boolean, val target: File?, val error: String?)

    private data class Entry(val source: File, val relative: String, val size: Long)

    @SuppressLint("UsableSpace")
    fun migrate(
        context: Context,
        target: File,
        onProgress: ((copied: Long, total: Long, name: String) -> Unit)? = null
    ): Result {
        if (!StoragePaths.canMigrateInternalExternal(context)) {
            return Result(false, target, "custom storage")
        }
        val sourceDir = StoragePaths.dataDir(context)
        val source = try {
            sourceDir.canonicalFile
        } catch (e: Exception) {
            sourceDir
        }
        val dest = try {
            target.canonicalFile
        } catch (e: Exception) {
            target
        }
        if (source == dest) return Result(true, dest, null)
        if (!StoragePaths.isUsableDataDir(dest)) {
            return Result(false, dest, "not writable")
        }

        // 先关闭数据库，保证 memes.db 是完整快照；close 后 WAL 可能被删除，因此条目在关闭后再枚举
        var switched = false
        val expectedCount = try {
            MemeDb.get(context).count()
        } catch (e: Exception) {
            -1
        }
        try {
            MemeDb.get(context).checkpoint()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "checkpoint failed: $e")
        }
        try {
            MemeDb.close()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "close db failed: $e")
        }

        val entries = collectEntries(source)
        val total = entries.sumOf { it.size }
        val usable = dest.usableSpace
        if (usable in 1 until (total + RESERVE_BYTES)) {
            MemeDb.get(context)
            return Result(false, dest, "no space")
        }

        try {
            clearTarget(dest)
            var copied = 0L
            for (entry in entries) {
                val out = File(dest, entry.relative)
                val parent = out.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw IllegalStateException("mkdir failed: ${parent.path}")
                }
                entry.source.inputStream().use { inp ->
                    out.outputStream().use { outp -> inp.copyTo(outp, 64 * 1024) }
                }
                copied += entry.size
                onProgress?.invoke(copied, total, entry.relative)
            }

            verifyDatabase(File(dest, "memes.db"))

            StoragePaths.setDataDir(context, dest)
            switched = true
            MemeDb.get(context) // 用新路径重新打开；失败会在 init 内回退默认目录
            val reopened = try {
                StoragePaths.dataDir(context).canonicalFile
            } catch (e: Exception) {
                StoragePaths.dataDir(context)
            }
            if (reopened != dest) {
                throw IllegalStateException("db reopened at unexpected path")
            }
            if (expectedCount >= 0 && MemeDb.get(context).count() != expectedCount) {
                throw IllegalStateException("db row count changed after migration")
            }
            deleteSource(source, entries)
            return Result(true, dest, null)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "migrate failed: $e")
            if (switched) {
                try {
                    StoragePaths.setDataDir(context, source)
                } catch (restore: Exception) {
                    android.util.Log.w(TAG, "restore data dir failed: $restore")
                }
            }
            try {
                MemeDb.get(context)
            } catch (reopen: Exception) {
                android.util.Log.w(TAG, "reopen db failed: $reopen")
            }
            clearTarget(dest)
            return Result(false, dest, e.message ?: "migration failed")
        }
    }

    private fun collectEntries(source: File): List<Entry> {
        val out = mutableListOf<Entry>()
        for (name in listOf("memes.db", "memes.db-wal", "memes.db-shm", "cloud-index.json")) {
            val f = File(source, name)
            if (f.isFile) out.add(Entry(f, name, f.length()))
        }
        for (dirName in listOf("cache", "thumbnails")) {
            val dir = File(source, dirName)
            if (!dir.isDirectory) continue
            dir.walkTopDown().forEach { f ->
                if (f.isFile) {
                    val rel = f.relativeTo(source).path
                    out.add(Entry(f, rel, f.length()))
                }
            }
        }
        return out
    }

    private fun clearTarget(target: File) {
        for (name in listOf("memes.db", "memes.db-wal", "memes.db-shm", "cloud-index.json")) {
            File(target, name).delete()
        }
        for (dirName in listOf("cache", "thumbnails")) {
            File(target, dirName).deleteRecursively()
        }
    }

    private fun deleteSource(source: File, entries: List<Entry>) {
        entries.forEach { entry ->
            try {
                entry.source.delete()
            } catch (e: Exception) {
                // ignore
            }
        }
        for (dirName in listOf("cache", "thumbnails")) {
            File(source, dirName).deleteRecursively()
        }
        File(source, ".nomedia").delete()
    }

    private fun verifyDatabase(dbFile: File) {
        if (!dbFile.isFile || dbFile.length() <= 0L) {
            throw IllegalStateException("db missing")
        }
        SQLiteDatabase.openDatabase(
            dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
        ).use { db ->
            db.rawQuery("SELECT count(*) FROM memes", null).use { it.moveToFirst() }
        }
    }
}
