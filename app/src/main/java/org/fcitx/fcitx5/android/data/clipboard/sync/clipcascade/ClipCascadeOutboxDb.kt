/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class OutboxEntry(
    val id: Long,
    val owner: String,
    val content: String,
    val createdAtMs: Long,
    val retryCount: Int
)

/**
 * Isolated SQLite outbox queue for ClipCascade offline text pushes.
 * Kept separate from fcitx5 Room `clbdb` so Room migrations, backups, and downgrades remain untouched.
 */
class ClipCascadeOutboxDb(
    context: Context,
    dbName: String = DB_NAME
) : SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

    private val dbLock = Any()

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    @Volatile
    private var activeOwner: String = ""

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sync_outbox (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                owner TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                retry_count INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_outbox_owner_id ON sync_outbox(owner, id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun setActiveOwner(owner: String) {
        activeOwner = owner
        refreshPendingCount()
    }

    fun refreshPendingCount(owner: String = activeOwner): Int = synchronized(dbLock) {
        if (owner.isBlank()) {
            _pendingCount.value = 0
            return@synchronized 0
        }
        val count = runCatching {
            readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM sync_outbox WHERE owner = ?",
                arrayOf(owner)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        }.getOrDefault(0)
        if (owner == activeOwner) {
            _pendingCount.value = count
        }
        count
    }

    fun enqueue(owner: String, content: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (owner.isBlank() || content.isBlank()) return false
        val byteLen = content.toByteArray(Charsets.UTF_8).size
        if (byteLen > MAX_OUTBOX_CONTENT_BYTES) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WARN,
                "Offline outbox skipped oversized text (${byteLen}B > ${MAX_OUTBOX_CONTENT_BYTES}B)"
            )
            return false
        }
        return synchronized(dbLock) {
            runCatching {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    // Deduplicate against the latest queued item for this owner.
                    val latestContent = db.rawQuery(
                        "SELECT content FROM sync_outbox WHERE owner = ? ORDER BY id DESC LIMIT 1",
                        arrayOf(owner)
                    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

                    if (latestContent == content) {
                        db.setTransactionSuccessful()
                        return@runCatching true
                    }

                    val cv = ContentValues().apply {
                        put("owner", owner)
                        put("content", content)
                        put("created_at_ms", nowMs)
                        put("retry_count", 0)
                    }
                    val rowId = db.insert("sync_outbox", null, cv)
                    if (rowId == -1L) return@runCatching false

                    // Enforce per-owner cap (keep newest MAX_OUTBOX_PER_OWNER rows).
                    db.execSQL(
                        """
                        DELETE FROM sync_outbox
                        WHERE owner = ? AND id NOT IN (
                            SELECT id FROM sync_outbox WHERE owner = ? ORDER BY id DESC LIMIT $MAX_OUTBOX_PER_OWNER
                        )
                        """.trimIndent(),
                        arrayOf(owner, owner)
                    )
                    db.setTransactionSuccessful()
                    true
                } finally {
                    db.endTransaction()
                }
            }.getOrDefault(false).also {
                refreshPendingCount(owner)
            }
        }
    }

    fun getEntries(owner: String): List<OutboxEntry> = synchronized(dbLock) {
        if (owner.isBlank()) return@synchronized emptyList()
        val list = mutableListOf<OutboxEntry>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, owner, content, created_at_ms, retry_count FROM sync_outbox WHERE owner = ? ORDER BY id ASC",
                arrayOf(owner)
            ).use { c ->
                while (c.moveToNext()) {
                    list.add(
                        OutboxEntry(
                            id = c.getLong(0),
                            owner = c.getString(1),
                            content = c.getString(2),
                            createdAtMs = c.getLong(3),
                            retryCount = c.getInt(4)
                        )
                    )
                }
            }
        }
        list
    }

    fun removeEntry(id: Long) = synchronized(dbLock) {
        runCatching {
            writableDatabase.delete("sync_outbox", "id = ?", arrayOf(id.toString()))
        }
        refreshPendingCount()
    }

    /**
     * Increments retry count and drops the entry if it reaches [maxRetries].
     * Returns true if the entry was dropped.
     */
    fun incrementRetryOrDrop(id: Long, maxRetries: Int): Boolean = synchronized(dbLock) {
        val dropped = runCatching {
            val db = writableDatabase
            val current = db.rawQuery(
                "SELECT retry_count FROM sync_outbox WHERE id = ?",
                arrayOf(id.toString())
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else null } ?: return@runCatching true

            val next = current + 1
            if (next >= maxRetries) {
                db.delete("sync_outbox", "id = ?", arrayOf(id.toString()))
                true
            } else {
                val cv = ContentValues().apply { put("retry_count", next) }
                db.update("sync_outbox", cv, "id = ?", arrayOf(id.toString()))
                false
            }
        }.getOrDefault(false)
        refreshPendingCount()
        dropped
    }

    fun purgeExpired(ttlMs: Long, nowMs: Long = System.currentTimeMillis()): Int = synchronized(dbLock) {
        val cutoff = nowMs - ttlMs
        val deleted = runCatching {
            writableDatabase.delete("sync_outbox", "created_at_ms < ?", arrayOf(cutoff.toString()))
        }.getOrDefault(0)
        if (deleted > 0) refreshPendingCount()
        deleted
    }

    fun clearOwner(owner: String) = synchronized(dbLock) {
        if (owner.isBlank()) return@synchronized
        runCatching {
            writableDatabase.delete("sync_outbox", "owner = ?", arrayOf(owner))
        }
        refreshPendingCount(owner)
    }

    fun clearAll() = synchronized(dbLock) {
        runCatching {
            writableDatabase.delete("sync_outbox", null, null)
        }
        _pendingCount.value = 0
    }

    companion object {
        const val DB_NAME = "clipcascade_outbox.db"
        private const val DB_VERSION = 1
        const val MAX_OUTBOX_PER_OWNER = 50
        // Safely below Android SQLite CursorWindow 2 MiB limit even with multi-byte UTF-8 text.
        const val MAX_OUTBOX_CONTENT_BYTES = 512 * 1024
    }
}
