package com.ohmymeme.app

import android.content.Context
import java.io.File

/** 分组查重：检测重复分组、修复前备份、执行修复，以及启动时的一次性提示标记 */
object CollectionDedupe {
    private const val PREFS = "ohmymeme_prefs"
    private const val KEY_PROMPTED = "collection_duplicates_prompted"

    fun scan(context: Context): CollectionRepair.Report =
        MemeDb.get(context).duplicateCollections()

    fun backup(context: Context): File =
        BackupManager.backupBeforeDedupe(context)

    fun repair(context: Context): Int =
        MemeDb.get(context).repairDuplicateCollections()

    fun wasPrompted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PROMPTED, false)

    fun markPrompted(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PROMPTED, true)
            .apply()
    }

    fun formatGroups(context: Context, report: CollectionRepair.Report, maxGroups: Int = 8): String {
        val lines = report.groups.take(maxGroups).joinToString("\n") { group ->
            val label = if (group.parentName.isNullOrEmpty()) group.name
            else "${group.parentName} / ${group.name}"
            "· $label ×${group.rows}"
        }
        if (report.groups.size <= maxGroups) return lines
        return lines + "\n" + context.getString(
            R.string.dedupe_more_groups, report.groups.size - maxGroups
        )
    }

    fun promptMessage(
        context: Context,
        report: CollectionRepair.Report,
        backup: File
    ): String = context.getString(
        R.string.dedupe_prompt_message,
        report.extraRows,
        report.groups.size,
        formatGroups(context, report),
        backup.absolutePath
    )
}
