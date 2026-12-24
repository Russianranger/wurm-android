package io.github.russianranger.wurmlauncher

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.File

class AndroidWorldSettingsDatabase(private val file: File,readOnly: Boolean) : WorldSettingsDatabase {
    private val db=intact {
        SQLiteDatabase.openDatabase(file.path,null,
            // Android otherwise adds its own android_metadata table to Wurm's database.
            (if (readOnly) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE) or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            // Android's default handler deletes a database it considers damaged. This one holds the
            // world's logins, so it must stay exactly as it is.
            DatabaseErrorHandler { ManagedSession.log("[world-settings] DATABASE_DAMAGED ${file.name}; file left unchanged") })
    }
    private fun <T> intact(action: ()->T): T = try { action() } catch (damage: SQLiteDatabaseCorruptException) {
        throw IllegalStateException("${file.name} is damaged and was left unchanged. Restore a checkpoint on Server, or export the working server first to repair it.",damage)
    }
    override fun query(sql: String): List<Map<String,String?>> = intact { db.rawQuery(sql,null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.columnNames.mapIndexed { i,name -> name to if (cursor.isNull(i)) null else cursor.getString(i) }.toMap()) }
    } }
    override fun execute(sql: String,args: List<String>) { intact { db.execSQL(sql,args.toTypedArray()) } }
    override fun update(sql: String,args: List<String>): Int = intact { db.compileStatement(sql).use { statement ->
        args.forEachIndexed { i,value -> statement.bindString(i+1,value) }
        statement.executeUpdateDelete()
    } }
    override fun transaction(action: ()->Unit) = intact {
        db.beginTransaction()
        try { action(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    override fun close() { db.close() }
}
