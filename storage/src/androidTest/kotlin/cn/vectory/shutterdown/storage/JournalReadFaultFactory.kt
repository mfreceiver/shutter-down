// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.storage

import android.database.Cursor
import android.os.CancellationSignal
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/** A TEST-only read failure around real SQLite. It never replaces a write, transaction or durability operation. */
internal class JournalReadFaultFactory : SupportSQLiteOpenHelper.Factory {
    @Volatile var failJournalRead = false
    @Volatile var failedReads = 0
    private val delegate = FrameworkSQLiteOpenHelperFactory()

    private fun beforeRead(sql: String) {
        if (failJournalRead && sql.startsWith("SELECT * FROM asset_journal WHERE id=")) {
            failedReads++
            throw IllegalStateException("injected journal read unavailable")
        }
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = delegate.create(configuration)
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase: SupportSQLiteDatabase get() = wrap(helper.writableDatabase)
            override val readableDatabase: SupportSQLiteDatabase get() = wrap(helper.readableDatabase)
        }
    }

    private fun wrap(database: SupportSQLiteDatabase): SupportSQLiteDatabase = object : SupportSQLiteDatabase by database {
        override fun compileStatement(sql: String): SupportSQLiteStatement {
            beforeRead(sql)
            return database.compileStatement(sql)
        }
        override fun query(query: String): Cursor {
            beforeRead(query)
            return database.query(query)
        }
        override fun query(query: String, bindArgs: Array<out Any?>): Cursor {
            beforeRead(query)
            return database.query(query, bindArgs)
        }
        override fun query(query: SupportSQLiteQuery): Cursor {
            beforeRead(query.sql)
            return database.query(query)
        }
        override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor {
            beforeRead(query.sql)
            return database.query(query, cancellationSignal)
        }
    }
}
