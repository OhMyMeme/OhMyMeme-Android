package com.ohmymeme.app

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ZIP 备份/恢复：memes.db + config.json + cache/ + thumbnails/ 单文件打包。
 * 恢复先完整解包校验再落盘（DB 先 close 后替换），失败不动现有数据。
 */
object BackupManager {

    private const val TAG = "OhMyMeme/Backup"

    private const val ENTRY_META = "ohmymeme-backup.json"
    private const val ENTRY_DB = "memes.db"
    private const val ENTRY_CONFIG = "config.json"
    private const val ENTRY_CACHE = "cache/"
    private const val ENTRY_THUMB = "thumbnails/"
    private const val DEDUPE_BACKUP_PREFIX = "OhMyMeme-before-dedupe-"
    private const val DEDUPE_BACKUP_KEEP = 5

    class Stats(var files: Int = 0)

    fun backup(context: Context, out: OutputStream): Stats {
        val snapshot = File(context.cacheDir, "backup_snapshot_${System.nanoTime()}.db")
        try {
            MemeDb.get(context).snapshotTo(snapshot)
            val stats = Stats()
            ZipOutputStream(out.buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(ENTRY_META))
                zip.write("""{"app":"ohmymeme","format":1}""".toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                zip.putNextEntry(ZipEntry(ENTRY_DB))
                snapshot.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                stats.files++

                val cfg = StoragePaths.configFile(context)
                if (cfg.isFile) {
                    zip.putNextEntry(ZipEntry(ENTRY_CONFIG))
                    cfg.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    stats.files++
                }

                StoragePaths.cacheDir(context).listFilesRecursive().forEach { f ->
                    if (f.name == ".nomedia") return@forEach
                    zip.putNextEntry(ZipEntry(ENTRY_CACHE + f.name))
                    f.openInputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    stats.files++
                }
                StoragePaths.thumbnailDir(context).listFiles().forEach { f ->
                    if (f.isDirectory || f.name == ".nomedia") return@forEach
                    zip.putNextEntry(ZipEntry(ENTRY_THUMB + f.name))
                    f.openInputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    stats.files++
                }
            }
            return stats
        } finally {
            snapshot.delete()
        }
    }

    /** 分组查重修复前的自动备份，写入 dataDir/backups 并返回备份文件 */
    fun backupBeforeDedupe(context: Context): File {
        val dir = File(StoragePaths.dataDir(context), "backups").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val out = reserveDedupeBackup(dir, stamp)
        try {
            out.outputStream().use { backup(context, it) }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        pruneDedupeBackups(dir)
        return out
    }

    internal fun reserveDedupeBackup(dir: File, stamp: String): File {
        var index = 0
        while (true) {
            val suffix = if (index == 0) "" else "-$index"
            val out = File(dir, "$DEDUPE_BACKUP_PREFIX$stamp$suffix.zip")
            if (out.createNewFile()) return out
            index++
        }
    }

    /** 自动去重备份只保留最近 5 份，避免重复检查累积占满应用存储 */
    internal fun pruneDedupeBackups(dir: File) {
        val files = listDedupeBackups(dir)
        if (files.size <= DEDUPE_BACKUP_KEEP) return
        files.drop(DEDUPE_BACKUP_KEEP).forEach { it.delete() }
    }

    /** 设置页恢复列表：仅列自动去重备份，按最近修改时间倒序 */
    fun dedupeBackups(context: Context): List<File> =
        listDedupeBackups(File(StoragePaths.dataDir(context), "backups"))

    internal fun listDedupeBackups(dir: File): List<File> {
        val files = dir.listFiles { f ->
            f.isFile && f.name.startsWith(DEDUPE_BACKUP_PREFIX) && f.name.endsWith(".zip")
        } ?: return emptyList()
        return files.sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }
        )
    }

    fun restore(context: Context, src: File): Stats {
        val stats = Stats()
        val staging = File(context.cacheDir, "restore_staging_${System.nanoTime()}")
        try {
            staging.mkdirs()
            val dbStaged = File(staging, ENTRY_DB)
            val cfgStaged = File(staging, ENTRY_CONFIG)
            val cacheStaged = File(staging, "cache")
            val thumbStaged = File(staging, "thumbnails")
            var hasDb = false
            ZipInputStream(src.inputStream().buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (name.contains("..") || name.startsWith("/")) {
                        throw IOException("unsafe zip entry: $name")
                    }
                    when {
                        entry.isDirectory -> {}
                        name == ENTRY_DB -> {
                            dbStaged.outputStream().use { zip.copyTo(it) }
                            hasDb = true
                            stats.files++
                        }
                        name == ENTRY_CONFIG -> {
                            cfgStaged.outputStream().use { zip.copyTo(it) }
                            stats.files++
                        }
                        name.startsWith(ENTRY_CACHE) && name.length > ENTRY_CACHE.length -> {
                            extractTo(zip, File(cacheStaged, name.substring(ENTRY_CACHE.length)))
                            stats.files++
                        }
                        name.startsWith(ENTRY_THUMB) && name.length > ENTRY_THUMB.length -> {
                            extractTo(zip, File(thumbStaged, name.substring(ENTRY_THUMB.length)))
                            stats.files++
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            if (!hasDb) throw IOException("zip missing memes.db")

            // 校验通过后才动现有数据：关库 -> 换 DB -> 换配置 -> 换媒体文件
            MemeDb.close()
            val dbFile = StoragePaths.dbPath(context)
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            dbStaged.copyTo(dbFile, overwrite = true)

            if (cfgStaged.isFile) {
                cfgStaged.copyTo(StoragePaths.configFile(context), overwrite = true)
                ConfigStore.invalidate()
            }
            replaceStorDir(StoragePaths.cacheDir(context), cacheStaged)
            replaceStorDir(StoragePaths.thumbnailDir(context), thumbStaged)
            return stats
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extractTo(zip: ZipInputStream, dest: File) {
        dest.parentFile?.mkdirs()
        dest.outputStream().use { zip.copyTo(it) }
    }

    /** 清空目标目录后逐文件写入（真实路径与 SAF 双模式） */
    private fun replaceStorDir(target: StorFile, src: File) {
        target.listFiles().forEach { deleteStor(it) }
        src.listFiles()?.forEach { f ->
            if (f.isFile) {
                target.createFile(f.name, mimeOf(f.name)).writeFrom(f)
            }
        }
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    private fun deleteStor(f: StorFile) {
        if (f.isDirectory) f.listFiles().forEach { deleteStor(it) }
        f.delete()
    }
}
