package com.ohmymeme.app

import android.annotation.SuppressLint
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * 应用默认外部目录与内部目录互转：迁移数据库、清单与 cache/thumbnails 原图/缩略图。
 * 迁移期间通过 [awaitIdle] 阻塞其他线程的数据库打开；目标位置先写入 staging，
 * 校验行数后替换，失败恢复目标原有数据。
 */
object StorageMigrator {

    private const val TAG = "OhMyMeme/StorageMigrator"
    private const val RESERVE_BYTES = 8L * 1024 * 1024
    private val FILE_ENTRIES = listOf("memes.db", "memes.db-wal", "memes.db-shm", "cloud-index.json")
    private val DIR_ENTRIES = listOf("cache", "thumbnails", "backups")

    private val gate = java.lang.Object()

    @Volatile
    private var migrating = false

    private var syncCount = 0

    data class Result(val ok: Boolean, val target: File?, val error: String?)

    private data class Entry(val source: File, val relative: String, val size: Long)

    fun isMigrating(): Boolean = migrating

    /** 迁移进行中时阻塞新的数据库打开；迁移线程自身用 get(..., true) 绕过 */
    internal fun awaitIdle() {
        if (!migrating) return
        synchronized(gate) {
            while (migrating) {
                try {
                    gate.wait(1000)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    /** 云同步/LAN 传输占用存储；迁移期间禁止开始，同步期间禁止迁移 */
    fun beginSync(): Boolean = synchronized(gate) {
        if (migrating) {
            false
        } else {
            syncCount++
            true
        }
    }

    fun endSync() {
        synchronized(gate) {
            if (syncCount > 0) syncCount--
        }
    }

    private fun begin(): Boolean = synchronized(gate) {
        if (migrating || syncCount > 0) {
            false
        } else {
            migrating = true
            true
        }
    }

    private fun end() {
        synchronized(gate) {
            migrating = false
            gate.notifyAll()
        }
    }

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
        if (!begin()) return Result(false, dest, "busy")

        var switched = false
        var targetBackedUp = false
        var promoted = false
        var staging: File? = null
        var backup: File? = null
        try {
            val expected = MemeDb.get(context, true).totalCount()
            MemeDb.get(context, true).checkpoint()
            MemeDb.close()

            val entries = collectEntries(source)
            val total = entries.sumOf { it.size }
            val usable = dest.usableSpace
            if (total > 0L && usable < total + RESERVE_BYTES) {
                throw IllegalStateException("not enough space")
            }

            val parent = dest.parentFile ?: throw IllegalStateException("no parent dir")
            staging = File(parent, ".${dest.name}.migrate-stage")
            backup = File(parent, ".${dest.name}.migrate-backup")
            staging.deleteRecursively()
            backup.deleteRecursively()
            if (!staging.mkdirs() && !staging.isDirectory) {
                throw IllegalStateException("mkdir staging failed")
            }

            var copied = 0L
            for (entry in entries) {
                val out = File(staging, entry.relative)
                val outParent = out.parentFile
                if (outParent != null && !outParent.exists() && !outParent.mkdirs()) {
                    throw IllegalStateException("mkdir failed: ${outParent.path}")
                }
                entry.source.inputStream().use { inp ->
                    out.outputStream().use { outp -> inp.copyTo(outp, 64 * 1024) }
                }
                copied += entry.size
                onProgress?.invoke(copied, total, entry.relative)
            }

            val copiedCount = databaseCount(File(staging, "memes.db"))
            if (copiedCount != expected) {
                throw IllegalStateException("copied db row count mismatch")
            }

            if (!moveEntries(dest, backup)) {
                throw IllegalStateException("backup target failed")
            }
            targetBackedUp = true
            if (!moveEntries(staging, dest)) {
                throw IllegalStateException("promote staging failed")
            }
            promoted = true

            if (!StoragePaths.setDataDir(context, dest)) {
                throw IllegalStateException("persist data dir failed")
            }
            switched = true
            MemeDb.get(context, true)
            val reopened = try {
                StoragePaths.dataDir(context).canonicalFile
            } catch (e: Exception) {
                StoragePaths.dataDir(context)
            }
            if (reopened != dest) {
                throw IllegalStateException("db reopened at unexpected path")
            }
            if (MemeDb.get(context, true).totalCount() != expected) {
                throw IllegalStateException("db row count changed after migration")
            }

            backup.deleteRecursively()
            staging.deleteRecursively()
            deleteSource(source, entries)
            return Result(true, dest, null)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "migrate failed: $e")
            if (switched) {
                try {
                    MemeDb.close()
                } catch (close: Exception) {
                    android.util.Log.w(TAG, "close failed db failed: $close")
                }
                if (!StoragePaths.setDataDir(context, source)) {
                    // 路径回退失败时保留 staging/备份与两端数据，不再删除或重开
                    return Result(
                        false,
                        dest,
                        "restore data dir failed; data kept at ${dest.absolutePath}" +
                            (backup?.let { " and ${it.absolutePath}" } ?: "")
                    )
                }
            }
            if (promoted) {
                deleteTargetEntries(dest)
            }
            val backupHasData = backup?.exists() == true &&
                (backup.listFiles()?.isNotEmpty() == true)
            if (targetBackedUp || backupHasData) {
                if (!restoreBackup(backup, dest)) {
                    try {
                        MemeDb.get(context, true)
                    } catch (reopen: Exception) {
                        android.util.Log.w(TAG, "reopen source db failed: $reopen")
                    }
                    return Result(
                        false,
                        dest,
                        "restore target failed; backup kept at ${backup?.absolutePath}"
                    )
                }
            }
            staging?.deleteRecursively()
            backup?.deleteRecursively()
            try {
                MemeDb.get(context, true)
            } catch (reopen: Exception) {
                android.util.Log.w(TAG, "reopen source db failed: $reopen")
            }
            return Result(false, dest, e.message ?: "migration failed")
        } finally {
            end()
        }
    }

    private fun collectEntries(source: File): List<Entry> {
        val out = mutableListOf<Entry>()
        for (name in FILE_ENTRIES) {
            val f = File(source, name)
            if (f.isFile) out.add(Entry(f, name, f.length()))
        }
        for (dirName in DIR_ENTRIES) {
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

    /** 同分区内逐项 rename；失败时把已移动项搬回，保证 source/target 至少一方完整 */
    private fun moveEntries(from: File, to: File): Boolean {
        if (!to.exists() && !to.mkdirs()) return false
        val moved = mutableListOf<Pair<File, File>>()
        for (name in FILE_ENTRIES + DIR_ENTRIES) {
            val src = File(from, name)
            if (!src.exists()) continue
            val dst = File(to, name)
            if (dst.exists()) dst.deleteRecursively()
            if (!src.renameTo(dst)) {
                moved.asReversed().forEach { (s, d) ->
                    if (d.exists()) d.renameTo(s)
                }
                return false
            }
            moved.add(src to dst)
        }
        return true
    }

    private fun deleteTargetEntries(target: File) {
        for (name in FILE_ENTRIES + DIR_ENTRIES) {
            File(target, name).deleteRecursively()
        }
    }

    private fun restoreBackup(backup: File?, target: File): Boolean {
        if (backup == null || !backup.exists()) return true
        val ok = moveEntries(backup, target)
        if (!ok) {
            android.util.Log.w(TAG, "restore target backup failed")
        }
        return ok
    }

    private fun deleteSource(source: File, entries: List<Entry>) {
        entries.forEach { entry ->
            try {
                entry.source.delete()
            } catch (e: Exception) {
                // ignore
            }
        }
        for (dirName in DIR_ENTRIES) {
            File(source, dirName).deleteRecursively()
        }
        File(source, ".nomedia").delete()
    }

    private fun databaseCount(dbFile: File): Int {
        if (!dbFile.isFile || dbFile.length() <= 0L) {
            throw IllegalStateException("db missing")
        }
        SQLiteDatabase.openDatabase(
            dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
        ).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM memes", null).use {
                return if (it.moveToFirst()) it.getInt(0) else 0
            }
        }
    }
}
