package com.ohmymeme.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DedupeBackupTest {
    @Test
    fun reserveDedupeBackupUsesNextFreeName() {
        val dir = Files.createTempDirectory("dedupe-backup-test").toFile()
        try {
            val first = BackupManager.reserveDedupeBackup(dir, "20261227-120000")
            assertEquals("OhMyMeme-before-dedupe-20261227-120000.zip", first.name)
            assertTrue(first.exists())

            val second = BackupManager.reserveDedupeBackup(dir, "20261227-120000")
            assertEquals("OhMyMeme-before-dedupe-20261227-120000-1.zip", second.name)
            assertTrue(second.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pruneDedupeBackupsKeepsNewestFiveAndOtherFiles() {
        val dir = Files.createTempDirectory("dedupe-prune-test").toFile()
        try {
            val backups = (0 until 7).map { i ->
                File(dir, "OhMyMeme-before-dedupe-20261227-12000$i.zip").apply {
                    writeText("backup")
                    setLastModified((i + 1) * 1000L)
                }
            }
            val other = File(dir, "keep-me.zip").apply { writeText("other") }

            BackupManager.pruneDedupeBackups(dir)

            val remaining = dir.listFiles()!!.map { it.name }.toSet()
            assertEquals(
                (2 until 7).map { "OhMyMeme-before-dedupe-20261227-12000$it.zip" }.toSet() +
                    "keep-me.zip",
                remaining
            )
            assertFalse(backups[0].exists())
            assertFalse(backups[1].exists())
            assertTrue(other.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun listDedupeBackupsSortsNewestFirstAndIgnoresOtherFiles() {
        val dir = Files.createTempDirectory("dedupe-list-test").toFile()
        try {
            val older = File(dir, "OhMyMeme-before-dedupe-20261227-120000.zip").apply {
                writeText("older")
                setLastModified(1000L)
            }
            val newer = File(dir, "OhMyMeme-before-dedupe-20261227-120100.zip").apply {
                writeText("newer")
                setLastModified(2000L)
            }
            File(dir, "keep-me.zip").apply {
                writeText("other")
                setLastModified(3000L)
            }

            assertEquals(listOf(newer.name, older.name), BackupManager.listDedupeBackups(dir).map { it.name })
        } finally {
            dir.deleteRecursively()
        }
    }
}
