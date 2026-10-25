package com.lateapex.collie.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID

/** A private test graph never shares encrypted migration sidecars with its Ready host graph. */
internal class IsolatedAuthorityTestContext(base: Context) : ContextWrapper(base) {
    private val namespace = "authority-fixture-${UUID.randomUUID()}"
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$namespace-$name", mode)
    override fun getNoBackupFilesDir() = File(super.getNoBackupFilesDir(), namespace).apply { mkdirs() }
    override fun getFilesDir() = File(super.getFilesDir(), namespace).apply { mkdirs() }
    override fun getCacheDir() = File(super.getCacheDir(), namespace).apply { mkdirs() }
    override fun getDir(name: String, mode: Int) = super.getDir("$namespace-$name", mode)
    override fun getDatabasePath(name: String) = super.getDatabasePath("$namespace-$name")
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
        super.openOrCreateDatabase("$namespace-$name", mode, factory)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?) =
        super.openOrCreateDatabase("$namespace-$name", mode, factory, errorHandler)
    override fun deleteDatabase(name: String) = super.deleteDatabase("$namespace-$name")
}
