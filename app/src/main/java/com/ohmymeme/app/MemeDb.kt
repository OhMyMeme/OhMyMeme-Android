package com.ohmymeme.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import java.io.File
import java.text.Collator
import java.util.Locale

// 分组名自然排序键：对齐桌面端 database.py _name_sort_key——数字段按整数（2,10 而非 1,10,200），
// 其余段按拼音（Collator/ICU，环境无中文排序时退回原串小写）
object NameSorter {
    private val DIGIT = Regex("\\d+")
    private val collator: Collator? = try {
        Collator.getInstance(Locale.CHINA)
    } catch (_: Exception) {
        null
    }

    private class Token(val text: String, val digits: Boolean)

    private fun tokenize(s: String): List<Token> {
        val out = mutableListOf<Token>()
        var last = 0
        for (m in DIGIT.findAll(s)) {
            if (m.range.first > last) out.add(Token(s.substring(last, m.range.first), false))
            out.add(Token(m.value, true))
            last = m.range.last + 1
        }
        if (last < s.length) out.add(Token(s.substring(last), false))
        return out
    }

    private fun compareNumeric(a: String, b: String): Int {
        val x = a.trimStart('0').ifEmpty { "0" }
        val y = b.trimStart('0').ifEmpty { "0" }
        if (x.length != y.length) return x.length - y.length
        return x.compareTo(y)
    }

    private fun compareText(a: String, b: String): Int {
        val la = a.lowercase(Locale.ROOT)
        val lb = b.lowercase(Locale.ROOT)
        return collator?.compare(la, lb) ?: la.compareTo(lb)
    }

    fun compare(a: String, b: String): Int {
        val ta = tokenize(a)
        val tb = tokenize(b)
        val n = minOf(ta.size, tb.size)
        for (i in 0 until n) {
            val x = ta[i]
            val y = tb[i]
            if (x.digits != y.digits) return if (x.digits) -1 else 1
            val c = if (x.digits) compareNumeric(x.text, y.text) else compareText(x.text, y.text)
            if (c != 0) return c
        }
        return ta.size - tb.size
    }

    // (sort_order, 自然名) 复合比较，对齐桌面端 sorted(rows, key=(sort_order, _name_sort_key(name)))
    fun <T> comparator(sortOf: (T) -> Int, nameOf: (T) -> String): Comparator<T> {
        return Comparator { x, y ->
            val c = sortOf(x).compareTo(sortOf(y))
            if (c != 0) c else compare(nameOf(x), nameOf(y))
        }
    }
}

/**
 * 历史重复分组修复计划：按 (NOCASE 名称, 父分组) 归并，保留 id 最小的分组。
 * SQLite 的 COLLATE NOCASE 只折叠 ASCII A-Z，这里保持一致；plan 只做内存计算，由 MemeDb 落库。
 */
object CollectionRepair {
    data class Row(val id: Long, val name: String, val parentId: Long?)
    data class Plan(val canonical: Map<Long, Long>, val duplicates: List<Long>)
    data class DuplicateGroup(val name: String, val parentName: String?, val rows: Int)
    data class Report(val groups: List<DuplicateGroup>) {
        val extraRows: Int get() = groups.sumOf { it.rows - 1 }
    }

    fun plan(rows: List<Row>): Plan {
        val byId = rows.associateBy { it.id }
        val depthMemo = HashMap<Long, Int>()
        val visiting = HashSet<Long>()
        fun depthOf(id: Long): Int {
            depthMemo[id]?.let { return it }
            if (!visiting.add(id)) return 0
            val parent = byId[id]?.parentId?.takeIf { it != 0L && it in byId }
            val depth = if (parent == null) 0 else 1 + depthOf(parent)
            visiting.remove(id)
            depthMemo[id] = depth
            return depth
        }
        val ordered = rows.sortedWith(compareBy<Row>({ depthOf(it.id) }, { it.id }))
        val canonical = HashMap<Long, Long>()
        val keepByKey = HashMap<Pair<Long?, String>, Long>()
        val duplicates = ArrayList<Long>()
        for (row in ordered) {
            val rawParent = row.parentId?.takeIf { it != 0L }
            val parent = when {
                rawParent == null -> null
                rawParent in byId -> canonical[rawParent] ?: rawParent
                else -> rawParent
            }
            val key = parent to asciiLower(row.name)
            val kept = keepByKey[key]
            if (kept == null) {
                keepByKey[key] = row.id
                canonical[row.id] = row.id
            } else {
                canonical[row.id] = kept
                duplicates.add(row.id)
            }
        }
        duplicates.sort()
        return Plan(canonical, duplicates)
    }

    /** 只读汇总重复分组：groups 每个保留项一条，rows 为该组当前行数（含保留项） */
    fun report(rows: List<Row>): Report {
        val plan = plan(rows)
        if (plan.duplicates.isEmpty()) return Report(emptyList())
        val byId = rows.associateBy { it.id }
        val duplicateByKeep = LinkedHashMap<Long, Int>()
        for (dupId in plan.duplicates) {
            val keepId = plan.canonical[dupId] ?: continue
            duplicateByKeep[keepId] = (duplicateByKeep[keepId] ?: 0) + 1
        }
        val groups = ArrayList<DuplicateGroup>()
        for ((keepId, duplicateRows) in duplicateByKeep) {
            val kept = byId[keepId] ?: continue
            val rawParent = kept.parentId?.takeIf { it != 0L }
            val parent = rawParent?.let { byId[plan.canonical[it] ?: it] }
            groups.add(DuplicateGroup(kept.name, parent?.name, duplicateRows + 1))
        }
        groups.sortWith(compareBy({ it.parentName ?: "" }, { it.name }))
        return Report(groups)
    }

    private fun asciiLower(value: String): String {
        val out = StringBuilder(value.length)
        for (ch in value) out.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        return out.toString()
    }
}

class MemeDb(context: Context) {

    private val db: SQLiteDatabase

    companion object {
        private const val TAG = "OhMyMeme/MemeDb"

        @Volatile
        private var instance: MemeDb? = null

        fun get(context: Context, skipMigrationGate: Boolean = false): MemeDb {
            // 后台线程等待迁移结束，避免复制/切换期间打开旧库；主线程不阻塞（由迁移遮罩禁用操作）
            if (!skipMigrationGate && Looper.myLooper() != Looper.getMainLooper()) {
                StorageMigrator.awaitIdle()
            }
            return instance ?: synchronized(this) {
                instance ?: MemeDb(context.applicationContext).also { instance = it }
            }
        }

        fun close() {
            synchronized(this) {
                instance?.let {
                    android.util.Log.d(TAG, "closing database")
                    it.db.close()
                    instance = null
                }
            }
        }
    }

    /** 未过滤的 memes 行数（迁移前后完整性校验，包含 stego 行） */
    fun totalCount(): Int {
        db.rawQuery("SELECT COUNT(*) FROM memes", null).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    /** 把 WAL 内容并入主库文件，供存储迁移前拷贝 */
    fun checkpoint() {
        try {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)?.use { it.moveToFirst() }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "checkpoint failed: $e")
        }
    }

    private data class SchemaObject(val type: String, val name: String, val sql: String)

    /**
     * 把当前数据库导出为独立一致的快照文件（包含 WAL 中已提交的数据），用于备份。
     * 读取期间阻塞其他写者，保证各表来自同一时刻；输出为单文件，不含 -wal/-shm。
     */
    fun snapshotTo(outFile: File) {
        outFile.delete()
        val dest = SQLiteDatabase.openOrCreateDatabase(outFile, null)
        var ok = false
        try {
            dest.rawQuery("PRAGMA journal_mode=DELETE", null)?.use { it.moveToFirst() }
            dest.execSQL("PRAGMA foreign_keys=OFF")
            dest.beginTransaction()
            try {
                db.beginTransactionNonExclusive()
                try {
                    val objects = ArrayList<SchemaObject>()
                    db.rawQuery(
                        "SELECT type, name, sql FROM sqlite_master " +
                            "WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' " +
                            "AND name != 'android_metadata'",
                        null
                    ).use { cur ->
                        while (cur.moveToNext()) {
                            objects.add(SchemaObject(cur.getString(0), cur.getString(1), cur.getString(2)))
                        }
                    }
                    val tables = objects.filter { it.type == "table" }
                    val rest = objects.filter { it.type != "table" }
                    for (table in tables) dest.execSQL(table.sql)
                    for (table in tables) copyTable(table.name, dest)
                    copySequence(dest)
                    for (obj in rest) dest.execSQL(obj.sql)
                } finally {
                    db.endTransaction()
                }
                dest.setTransactionSuccessful()
            } finally {
                dest.endTransaction()
            }
            ok = true
        } finally {
            dest.close()
            if (!ok) outFile.delete()
        }
    }

    private fun copyTable(table: String, dest: SQLiteDatabase) {
        val columns = ArrayList<String>()
        db.rawQuery("PRAGMA table_info(${quoteIdentifier(table)})", null).use { cur ->
            while (cur.moveToNext()) columns.add(cur.getString(1))
        }
        if (columns.isEmpty()) return
        val select = "SELECT " + columns.joinToString(",") { quoteIdentifier(it) } +
            " FROM " + quoteIdentifier(table)
        db.rawQuery(select, null).use { cur ->
            while (cur.moveToNext()) {
                val values = ContentValues(columns.size)
                for (i in columns.indices) {
                    when (cur.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> values.putNull(columns[i])
                        Cursor.FIELD_TYPE_INTEGER -> values.put(columns[i], cur.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> values.put(columns[i], cur.getDouble(i))
                        Cursor.FIELD_TYPE_STRING -> values.put(columns[i], cur.getString(i))
                        Cursor.FIELD_TYPE_BLOB -> values.put(columns[i], cur.getBlob(i))
                    }
                }
                dest.insertOrThrow(table, null, values)
            }
        }
    }

    private fun quoteIdentifier(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

    private fun copySequence(dest: SQLiteDatabase) {
        val hasSequence = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_sequence' LIMIT 1",
            null
        ).use { it.moveToFirst() }
        if (!hasSequence) return
        dest.execSQL("DELETE FROM sqlite_sequence")
        db.rawQuery("SELECT name, seq FROM sqlite_sequence", null).use { cur ->
            while (cur.moveToNext()) {
                dest.execSQL(
                    "INSERT INTO sqlite_sequence(name, seq) VALUES(?,?)",
                    arrayOf<Any>(cur.getString(0), cur.getLong(1))
                )
            }
        }
    }

    init {
        db = try {
            SQLiteDatabase.openDatabase(
                StoragePaths.dbPath(context).absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY
            )
        } catch (e: android.database.sqlite.SQLiteException) {
            android.util.Log.w(TAG, "open DB failed, resetting dataDir to default: $e")
            StoragePaths.resetDataDir(context)
            SQLiteDatabase.openDatabase(
                StoragePaths.dbPath(context).absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY
            )
        }
        db.enableWriteAheadLogging()
        initSchema()
        android.util.Log.d(TAG, "opened ${db.path}")
    }

    private fun initSchema() {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS memes (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "filename TEXT NOT NULL," +
                "file_hash TEXT NOT NULL DEFAULT ''," +
                "original_name TEXT NOT NULL DEFAULT ''," +
                "width INTEGER DEFAULT 0," +
                "height INTEGER DEFAULT 0," +
                "file_size INTEGER DEFAULT 0," +
                "mime_type TEXT DEFAULT 'image/png'," +
                "sort_order INTEGER DEFAULT 0," +
                "stego_of_hash TEXT DEFAULT NULL," +
                "from_stego INTEGER DEFAULT 0," +
                "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime'))," +
                "updated_at TEXT NOT NULL DEFAULT (datetime('now','localtime'))" +
                ")"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS tags (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "name TEXT NOT NULL UNIQUE COLLATE NOCASE" +
                ")"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS meme_tags (" +
                "meme_id INTEGER NOT NULL REFERENCES memes(id) ON DELETE CASCADE," +
                "tag_id INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE," +
                "PRIMARY KEY (meme_id, tag_id)" +
                ")"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS collections (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "name TEXT NOT NULL COLLATE NOCASE," +
                "parent_id INTEGER DEFAULT NULL REFERENCES collections(id) ON DELETE CASCADE," +
                "sort_order INTEGER DEFAULT 0" +
                ")"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS meme_collections (" +
                "meme_id INTEGER NOT NULL REFERENCES memes(id) ON DELETE CASCADE," +
                "collection_id INTEGER NOT NULL REFERENCES collections(id) ON DELETE CASCADE," +
                "sort_order INTEGER DEFAULT 0," +
                "PRIMARY KEY (meme_id, collection_id)" +
                ")"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS favorites (" +
                "meme_id INTEGER PRIMARY KEY REFERENCES memes(id) ON DELETE CASCADE," +
                "added_at TEXT NOT NULL DEFAULT (datetime('now','localtime'))" +
                ")"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS recent_uses (" +
                "meme_id INTEGER NOT NULL REFERENCES memes(id) ON DELETE CASCADE," +
                "used_at TEXT NOT NULL DEFAULT (datetime('now','localtime'))," +
                "PRIMARY KEY (meme_id)" +
                ")"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memes_hash ON memes(file_hash)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memes_name ON memes(filename)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_recent_uses_at ON recent_uses(used_at)")
        migrateColumns()
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memes_stego ON memes(stego_of_hash)")
    }

    private fun migrateColumns() {
        val migrations = listOf(
            Triple("memes", "sort_order", "INTEGER DEFAULT 0"),
            Triple("memes", "stego_of_hash", "TEXT DEFAULT NULL"),
            Triple("memes", "from_stego", "INTEGER DEFAULT 0"),
            Triple(
                "collections",
                "parent_id",
                "INTEGER DEFAULT NULL REFERENCES collections(id) ON DELETE CASCADE"
            ),
            Triple("collections", "sort_order", "INTEGER DEFAULT 0"),
            Triple("meme_collections", "sort_order", "INTEGER DEFAULT 0")
        )
        for ((table, column, definition) in migrations) {
            try {
                db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
            } catch (e: Exception) {
                // 列已存在
            }
        }
    }

    private fun loadCollectionRows(): List<CollectionRepair.Row> {
        val rows = ArrayList<CollectionRepair.Row>()
        db.rawQuery("SELECT id, name, parent_id FROM collections", null).use { cur ->
            while (cur.moveToNext()) {
                val parent = if (cur.isNull(2)) null else cur.getLong(2)
                rows.add(CollectionRepair.Row(cur.getLong(0), cur.getString(1), parent))
            }
        }
        return rows
    }

    /** 只读检测重复分组，不修改数据库；非空时需由调用方先备份再询问用户是否修复 */
    fun duplicateCollections(): CollectionRepair.Report =
        CollectionRepair.report(loadCollectionRows())

    /** 合并历史重复分组并归一化根节点 parent_id，返回合并掉的重复行数 */
    fun repairDuplicateCollections(): Int {
        var merged = 0
        db.beginTransaction()
        try {
            val rows = loadCollectionRows()
            val plan = CollectionRepair.plan(rows)
            val hasZeroParent = rows.any { it.parentId == 0L }
            if (hasZeroParent) {
                db.execSQL("UPDATE collections SET parent_id=NULL WHERE parent_id=0")
            }
            for (dupId in plan.duplicates) {
                val keepId = plan.canonical[dupId] ?: continue
                db.execSQL(
                    "INSERT OR IGNORE INTO meme_collections (meme_id, collection_id, sort_order) " +
                        "SELECT meme_id, ?, sort_order FROM meme_collections WHERE collection_id=?",
                    arrayOf(keepId.toString(), dupId.toString())
                )
                db.execSQL(
                    "UPDATE collections SET parent_id=? WHERE parent_id=?",
                    arrayOf(keepId.toString(), dupId.toString())
                )
                db.execSQL(
                    "DELETE FROM meme_collections WHERE collection_id=?",
                    arrayOf(dupId.toString())
                )
                db.execSQL("DELETE FROM collections WHERE id=?", arrayOf(dupId.toString()))
            }
            merged = plan.duplicates.size
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (merged > 0) {
            android.util.Log.d(TAG, "merged $merged duplicate collections")
        }
        return merged
    }

    fun addMeme(
        filename: String,
        fileHash: String = "",
        width: Int = 0,
        height: Int = 0,
        fileSize: Long = 0,
        mimeType: String = "image/png",
        originalName: String = "",
        tags: List<String>? = null,
        stegoOfHash: String? = null,
        fromStego: Int = 0
    ): Long {
        val values = ContentValues().apply {
            put("filename", filename)
            put("file_hash", fileHash)
            put("width", width)
            put("height", height)
            put("file_size", fileSize)
            put("mime_type", mimeType)
            put("original_name", originalName)
            if (stegoOfHash != null) put("stego_of_hash", stegoOfHash)
            put("from_stego", fromStego)
        }
        val id = db.insert("memes", null, values)
        if (id != -1L && tags != null) {
            setMemeTags(id, tags)
        }
        android.util.Log.d(TAG, "addMeme id=$id filename=$filename")
        return id
    }

    fun deleteMeme(memeId: Long) {
        db.delete("memes", "id=?", arrayOf(memeId.toString()))
        android.util.Log.d(TAG, "deleteMeme id=$memeId")
    }

    fun deleteMemes(ids: List<Long>) {
        if (ids.isEmpty()) return
        val ph = ids.joinToString(",") { "?" }
        val args = ids.map { it.toString() }.toTypedArray()
        db.beginTransaction()
        try {
            db.delete("memes", "id IN ($ph)", args)
            db.delete("tags", "id NOT IN (SELECT DISTINCT tag_id FROM meme_tags)", null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        android.util.Log.d(TAG, "deleteMemes count=${ids.size}")
    }

    fun updateMeme(memeId: Long, updates: Map<String, Any>) {
        val allowed = setOf(
            "filename", "file_hash", "width", "height", "file_size",
            "mime_type", "original_name", "stego_of_hash", "from_stego"
        )
        val values = ContentValues()
        for ((k, v) in updates) {
            if (k !in allowed) continue
            when (v) {
                is String -> values.put(k, v)
                is Int -> values.put(k, v)
                is Long -> values.put(k, v)
                is Boolean -> values.put(k, if (v) 1 else 0)
            }
        }
        if (values.size() == 0) return
        db.update("memes", values, "id=?", arrayOf(memeId.toString()))
    }

    fun setMemeTags(memeId: Long, tags: List<String>) {
        db.beginTransaction()
        try {
            db.delete("meme_tags", "meme_id=?", arrayOf(memeId.toString()))
            for (raw in tags) {
                val tag = raw.trim()
                if (tag.isEmpty()) continue
                db.execSQL("INSERT OR IGNORE INTO tags (name) VALUES (?)", arrayOf(tag))
                val cur = db.rawQuery("SELECT id FROM tags WHERE name=?", arrayOf(tag))
                val tagId: Long? = if (cur.moveToFirst()) cur.getLong(0) else null
                cur.close()
                if (tagId != null) {
                    db.execSQL(
                        "INSERT OR IGNORE INTO meme_tags (meme_id, tag_id) VALUES (?, ?)",
                        arrayOf(memeId, tagId)
                    )
                }
            }
            db.execSQL("DELETE FROM tags WHERE id NOT IN (SELECT DISTINCT tag_id FROM meme_tags)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getMemeTags(memeId: Long): List<String> {
        val result = mutableListOf<String>()
        db.rawQuery(
            "SELECT t.name FROM tags t JOIN meme_tags mt ON mt.tag_id = t.id WHERE mt.meme_id = ?",
            arrayOf(memeId.toString())
        ).use { cur ->
            while (cur.moveToNext()) result.add(cur.getString(0))
        }
        return result
    }

    fun mergeMemeTags(memeId: Long, tags: List<String>) {
        val names = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (names.isEmpty()) return
        db.beginTransaction()
        try {
            for (tag in names) {
                db.execSQL("INSERT OR IGNORE INTO tags (name) VALUES (?)", arrayOf(tag))
                val cur = db.rawQuery("SELECT id FROM tags WHERE name=?", arrayOf(tag))
                val tagId: Long? = if (cur.moveToFirst()) cur.getLong(0) else null
                cur.close()
                if (tagId != null) {
                    db.execSQL(
                        "INSERT OR IGNORE INTO meme_tags (meme_id, tag_id) VALUES (?, ?)",
                        arrayOf(memeId, tagId)
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllTags(): List<String> {
        val result = mutableListOf<String>()
        db.rawQuery("SELECT name FROM tags ORDER BY name", null).use { cur ->
            while (cur.moveToNext()) result.add(cur.getString(0))
        }
        return result
    }

    fun memeIdsWithAllTags(tags: List<String>): Set<Long> {
        if (tags.isEmpty()) return emptySet()
        val placeholders = tags.joinToString(",") { "?" }
        val result = mutableSetOf<Long>()
        db.rawQuery(
            "SELECT mt.meme_id FROM meme_tags mt JOIN tags t ON t.id = mt.tag_id " +
                "WHERE t.name IN ($placeholders) GROUP BY mt.meme_id " +
                "HAVING COUNT(DISTINCT t.id) = ${tags.size}",
            tags.toTypedArray()
        ).use { cur ->
            while (cur.moveToNext()) result.add(cur.getLong(0))
        }
        return result
    }

    fun toggleFavorite(memeId: Long): Boolean {
        val cur = db.rawQuery("SELECT 1 FROM favorites WHERE meme_id=?", arrayOf(memeId.toString()))
        val exists = cur.moveToFirst()
        cur.close()
        return if (exists) {
            db.delete("favorites", "meme_id=?", arrayOf(memeId.toString()))
            false
        } else {
            db.insert("favorites", null, ContentValues().apply { put("meme_id", memeId) })
            true
        }
    }

    fun isFavorite(memeId: Long): Boolean {
        db.rawQuery("SELECT 1 FROM favorites WHERE meme_id=?", arrayOf(memeId.toString()))
            .use { return it.moveToFirst() }
    }

    fun addFavorite(memeId: Long) {
        db.execSQL("INSERT OR IGNORE INTO favorites (meme_id) VALUES (?)", arrayOf(memeId))
    }

    fun createCollection(name: String, parentId: Long? = null): Long {
        val parent = parentId?.takeIf { it > 0 }
        db.beginTransaction()
        try {
            val existing = findCollectionId(name, parent)
            if (existing >= 0) {
                db.setTransactionSuccessful()
                return existing
            }
            val values = ContentValues().apply {
                put("name", name)
                if (parent != null) put("parent_id", parent)
            }
            val id = db.insert("collections", null, values)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    private fun findCollectionId(name: String, parentId: Long?): Long {
        if (parentId != null) {
            db.rawQuery(
                "SELECT id FROM collections WHERE name=? AND parent_id=? ORDER BY id LIMIT 1",
                arrayOf(name, parentId.toString())
            ).use { cur ->
                if (cur.moveToFirst()) return cur.getLong(0)
            }
        } else {
            db.rawQuery(
                "SELECT id FROM collections WHERE name=? AND (parent_id IS NULL OR parent_id=0) " +
                    "ORDER BY id LIMIT 1",
                arrayOf(name)
            ).use { cur ->
                if (cur.moveToFirst()) return cur.getLong(0)
            }
        }
        return -1L
    }

    fun addToCollection(memeId: Long, collectionId: Long) {
        db.insertWithOnConflict(
            "meme_collections",
            null,
            ContentValues().apply {
                put("meme_id", memeId)
                put("collection_id", collectionId)
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    fun removeFromCollection(memeId: Long, collectionId: Long) {
        db.delete(
            "meme_collections",
            "meme_id=? AND collection_id=?",
            arrayOf(memeId.toString(), collectionId.toString())
        )
    }

    data class Collection(val id: Long, val name: String, val parentId: Long?, val sortOrder: Int)

    fun getCollections(): List<Collection> {
        val result = mutableListOf<Collection>()
        db.rawQuery(
            "SELECT id, name, parent_id, sort_order FROM collections",
            null
        ).use { cur ->
            while (cur.moveToNext()) {
                val parentId = if (cur.isNull(2)) null else cur.getLong(2)
                result.add(Collection(cur.getLong(0), cur.getString(1), parentId, cur.getInt(3)))
            }
        }
        return result.sortedWith(NameSorter.comparator({ it.sortOrder }, { it.name }))
    }

    fun getChildCollections(parentId: Long): List<Collection> {
        val result = mutableListOf<Collection>()
        db.rawQuery(
            "SELECT id, name, parent_id, sort_order FROM collections WHERE parent_id=?",
            arrayOf(parentId.toString())
        ).use { cur ->
            while (cur.moveToNext()) {
                result.add(Collection(cur.getLong(0), cur.getString(1), parentId, cur.getInt(3)))
            }
        }
        return result.sortedWith(NameSorter.comparator({ it.sortOrder }, { it.name }))
    }

    fun getCollectionDepth(cid: Long): Int {
        var depth = 0
        var cur = cid
        while (true) {
            db.rawQuery("SELECT parent_id FROM collections WHERE id=?", arrayOf(cur.toString()))
                .use { c ->
                    if (!c.moveToFirst() || c.isNull(0)) break
                    val pid = c.getLong(0)
                    if (pid == 0L) break
                    cur = pid
                    depth++
                }
        }
        return depth
    }

    fun deleteCollection(collectionId: Long) {
        db.delete("meme_collections", "collection_id=?", arrayOf(collectionId.toString()))
        db.delete("collections", "id=?", arrayOf(collectionId.toString()))
    }

    fun renameCollection(collectionId: Long, newName: String) {
        db.execSQL("UPDATE collections SET name=? WHERE id=?", arrayOf(newName, collectionId))
    }

    fun search(
        keyword: String = "",
        tags: List<String>? = null,
        collectionId: Long? = null,
        favoriteOnly: Boolean = false,
        uncategorizedOnly: Boolean = false,
        offset: Int = 0,
        limit: Int = 100
    ): List<Meme> {
        val where = mutableListOf("(m.stego_of_hash IS NULL OR m.stego_of_hash = '')")
        val params = mutableListOf<String>()

        if (keyword.isNotEmpty()) {
            where.add(
                "(m.filename LIKE ? ESCAPE '\\' OR m.original_name LIKE ? ESCAPE '\\' OR m.id IN " +
                    "(SELECT mt.meme_id FROM meme_tags mt JOIN tags t ON t.id = mt.tag_id " +
                    "WHERE t.name LIKE ? ESCAPE '\\'))"
            )
            val kw = SqlLike.contains(keyword)
            params.add(kw)
            params.add(kw)
            params.add(kw)
        }

        if (tags != null && tags.isNotEmpty()) {
            val placeholders = tags.joinToString(",") { "?" }
            where.add(
                "m.id IN (SELECT mt.meme_id FROM meme_tags mt JOIN tags t ON t.id = mt.tag_id " +
                    "WHERE t.name IN ($placeholders) GROUP BY mt.meme_id " +
                    "HAVING COUNT(DISTINCT t.id) = ${tags.size})"
            )
            params.addAll(tags)
        }

        if (collectionId != null) {
            where.add("m.id IN (SELECT mc.meme_id FROM meme_collections mc WHERE mc.collection_id = ?)")
            params.add(collectionId.toString())
        }

        if (favoriteOnly) {
            where.add("m.id IN (SELECT meme_id FROM favorites)")
        }

        if (uncategorizedOnly) {
            where.add("NOT EXISTS (SELECT 1 FROM meme_collections mc WHERE mc.meme_id = m.id)")
        }

        val orderBy: String
        if (collectionId != null) {
            orderBy = "ORDER BY (" +
                "SELECT mc.sort_order FROM meme_collections mc " +
                "WHERE mc.meme_id = m.id AND mc.collection_id = ?" +
                ") ASC, m.updated_at DESC"
            params.add(collectionId.toString())
        } else {
            orderBy = "ORDER BY m.sort_order ASC, m.updated_at DESC"
        }
        val sql = "SELECT m.* FROM memes m WHERE " + where.joinToString(" AND ") +
            " $orderBy LIMIT ? OFFSET ?"
        params.add(limit.toString())
        params.add(offset.toString())

        val result = mutableListOf<Meme>()
        db.rawQuery(sql, params.toTypedArray()).use { result.addAll(cursorToMemes(it)) }
        return result
    }

    fun count(
        keyword: String = "",
        collectionId: Long? = null,
        favoriteOnly: Boolean = false,
        uncategorizedOnly: Boolean = false
    ): Int {
        val where = mutableListOf("(stego_of_hash IS NULL OR stego_of_hash = '')")
        val params = mutableListOf<String>()
        if (keyword.isNotEmpty()) {
            where.add(
                "(filename LIKE ? ESCAPE '\\' OR original_name LIKE ? ESCAPE '\\' OR id IN " +
                    "(SELECT mt.meme_id FROM meme_tags mt JOIN tags t ON t.id = mt.tag_id " +
                    "WHERE t.name LIKE ? ESCAPE '\\'))"
            )
            val kw = "%$keyword%"
            params.add(kw)
            params.add(kw)
            params.add(kw)
        }
        if (collectionId != null) {
            where.add("id IN (SELECT meme_id FROM meme_collections WHERE collection_id = ?)")
            params.add(collectionId.toString())
        }
        if (favoriteOnly) {
            where.add("id IN (SELECT meme_id FROM favorites)")
        }
        if (uncategorizedOnly) {
            where.add("NOT EXISTS (SELECT 1 FROM meme_collections mc WHERE mc.meme_id = id)")
        }
        val sql = "SELECT COUNT(*) FROM memes WHERE " + where.joinToString(" AND ")
        db.rawQuery(sql, params.toTypedArray()).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    fun getByHash(fileHash: String): Meme? {
        return queryOne("SELECT * FROM memes WHERE file_hash=? LIMIT 1", arrayOf(fileHash))
    }

    /** 是否有待删除集合之外的行仍引用该哈希（缩略图按哈希共享，删除时不能误删） */
    fun hashReferencedOutside(fileHash: String, excludeIds: kotlin.collections.Collection<Long>): Boolean {
        if (fileHash.isEmpty()) return false
        val args = mutableListOf(fileHash)
        val sql = if (excludeIds.isEmpty()) {
            "SELECT 1 FROM memes WHERE file_hash=? LIMIT 1"
        } else {
            args.addAll(excludeIds.map { it.toString() })
            val placeholders = excludeIds.joinToString(",") { "?" }
            "SELECT 1 FROM memes WHERE file_hash=? AND id NOT IN ($placeholders) LIMIT 1"
        }
        return try {
            db.rawQuery(sql, args.toTypedArray()).use { it.moveToFirst() }
        } catch (e: Exception) {
            false
        }
    }

    fun getByStegoOf(fileHash: String): Meme? {
        return queryOne("SELECT * FROM memes WHERE stego_of_hash=? LIMIT 1", arrayOf(fileHash))
    }

    fun getById(memeId: Long): Meme? {
        return queryOne("SELECT * FROM memes WHERE id=?", arrayOf(memeId.toString()))
    }

    fun getByFilename(filename: String): Meme? {
        return queryOne("SELECT * FROM memes WHERE filename=? LIMIT 1", arrayOf(filename))
    }

    fun getAll(offset: Int = 0, limit: Int = 100): List<Meme> {
        val result = mutableListOf<Meme>()
        db.rawQuery(
            "SELECT * FROM memes ORDER BY sort_order ASC, updated_at DESC LIMIT ? OFFSET ?",
            arrayOf(limit.toString(), offset.toString())
        ).use { result.addAll(cursorToMemes(it)) }
        return result
    }

    fun getRecent(limit: Int = 50, keyword: String = ""): List<Meme> {
        val result = mutableListOf<Meme>()
        val params = mutableListOf<String>()
        val sql = StringBuilder(
            "SELECT m.* FROM memes m JOIN recent_uses r ON r.meme_id = m.id " +
                "WHERE (m.stego_of_hash IS NULL OR m.stego_of_hash = '')"
        )
        if (keyword.isNotEmpty()) {
            sql.append(
                " AND (m.filename LIKE ? ESCAPE '\\' OR m.original_name LIKE ? ESCAPE '\\' OR m.id IN " +
                    "(SELECT mt.meme_id FROM meme_tags mt JOIN tags t ON t.id = mt.tag_id " +
                    "WHERE t.name LIKE ? ESCAPE '\\'))"
            )
            val kw = SqlLike.contains(keyword)
            params.add(kw)
            params.add(kw)
            params.add(kw)
        }
        sql.append(" ORDER BY r.used_at DESC LIMIT ?")
        params.add(limit.toString())
        db.rawQuery(sql.toString(), params.toTypedArray()).use { result.addAll(cursorToMemes(it)) }
        return result
    }

    fun recordUse(memeId: Long) {
        db.execSQL(
            "INSERT OR REPLACE INTO recent_uses (meme_id, used_at) VALUES (?, datetime('now','localtime'))",
            arrayOf(memeId)
        )
        android.util.Log.d(TAG, "recordUse id=$memeId")
    }

    fun removeFromRecent(memeId: Long) {
        db.delete("recent_uses", "meme_id=?", arrayOf(memeId.toString()))
    }

    fun clearRecent() {
        db.delete("recent_uses", null, null)
    }

    fun deleteAll() {
        db.execSQL("DELETE FROM favorites")
        db.execSQL("DELETE FROM meme_collections")
        db.execSQL("DELETE FROM meme_tags")
        db.execSQL("DELETE FROM memes")
        db.execSQL("DELETE FROM collections")
        db.execSQL("DELETE FROM tags")
        android.util.Log.d(TAG, "deleteAll")
    }

    fun reorderMemes(memeIds: List<Long>) {
        db.beginTransaction()
        try {
            memeIds.forEachIndexed { i, mid ->
                db.execSQL("UPDATE memes SET sort_order=? WHERE id=?", arrayOf(i, mid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun reorderCollections(collectionIds: List<Long>) {
        db.beginTransaction()
        try {
            collectionIds.forEachIndexed { i, cid ->
                db.execSQL("UPDATE collections SET sort_order=? WHERE id=?", arrayOf(i, cid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun reorderCollectionMembers(collectionId: Long, memeIds: List<Long>) {
        db.beginTransaction()
        try {
            memeIds.forEachIndexed { i, mid ->
                db.execSQL(
                    "UPDATE meme_collections SET sort_order=? WHERE meme_id=? AND collection_id=?",
                    arrayOf(i, mid, collectionId)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun queryOne(sql: String, args: Array<String>): Meme? {
        db.rawQuery(sql, args).use { cur ->
            return if (cur.moveToFirst()) cursorToMeme(cur) else null
        }
    }

    private fun cursorToMemes(cur: android.database.Cursor): List<Meme> {
        val result = mutableListOf<Meme>()
        while (cur.moveToNext()) result.add(cursorToMeme(cur))
        return result
    }

    private fun cursorToMeme(cur: android.database.Cursor): Meme {
        return Meme(
            id = cur.getLong(cur.getColumnIndexOrThrow("id")),
            filename = cur.getString(cur.getColumnIndexOrThrow("filename")),
            fileHash = cur.getString(cur.getColumnIndexOrThrow("file_hash")),
            originalName = cur.getString(cur.getColumnIndexOrThrow("original_name")),
            width = cur.getInt(cur.getColumnIndexOrThrow("width")),
            height = cur.getInt(cur.getColumnIndexOrThrow("height")),
            fileSize = cur.getLong(cur.getColumnIndexOrThrow("file_size")),
            mimeType = cur.getString(cur.getColumnIndexOrThrow("mime_type")),
            sortOrder = cur.getInt(cur.getColumnIndexOrThrow("sort_order")),
            stegoOfHash = if (cur.isNull(cur.getColumnIndexOrThrow("stego_of_hash"))) {
                null
            } else {
                cur.getString(cur.getColumnIndexOrThrow("stego_of_hash"))
            },
            fromStego = cur.getInt(cur.getColumnIndexOrThrow("from_stego")),
            createdAt = cur.getString(cur.getColumnIndexOrThrow("created_at")),
            updatedAt = cur.getString(cur.getColumnIndexOrThrow("updated_at"))
        )
    }
}
