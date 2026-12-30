package local.health.storage

import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Shared SQLCipher envelope. The first record identifies the role and format. */
internal abstract class EncryptedSnapshot(protected val local: SQLiteDatabase, private val dir: File) {
    protected val none = emptyArray<String>()
    private val schema = "CREATE TABLE snapshot(n INTEGER PRIMARY KEY,section TEXT NOT NULL,body TEXT NOT NULL)"
    private val limit = 512L * 1024 * 1024
    private val reserve = 64L * 1024 * 1024

    protected abstract fun dump(append: (String, String) -> Unit)
    protected abstract fun readSnapshot(archive: SQLiteDatabase, restore: Boolean): Int

    // Re-read the destination through the same projection as export, before commit.
    // Compare incrementally without materializing either history as a list.
    protected fun verifyRestored(archive: SQLiteDatabase, count: Int) {
        archive.rawQuery("SELECT section,body FROM snapshot ORDER BY n",none).use { c ->
            dump { section,body ->
                check(c.moveToNext() && section==c.getString(0) && body==c.getString(1))
            }
            check(c.moveToNext() && c.getString(0)=="END" && c.getString(1)==count.toString() && !c.moveToNext())
        }
    }

    protected inline fun <T> SQLiteDatabase.atomic(body: () -> T): T {
        beginTransaction()
        try {
            val value=body()
            setTransactionSuccessful()
            return value
        } finally { endTransaction() }
    }

    protected fun SQLiteDatabase.scalar(sql: String) = rawQuery(sql,none).use {
        check(it.moveToFirst())
        it.getLong(0)
    }

    // Called inside the snapshot transaction. A missing pairing file alone cannot
    // prove the database is unused. Even an interrupted stop must be resolved first.
    protected fun requireUnusedLink() {
        check(local.scalar("""SELECT COUNT(*) FROM sync_state WHERE slot=1 AND peer IS NULL AND sender IS NULL
            AND committed=0 AND flight IS NULL AND digest IS NULL AND confirmed IS NULL
            AND attempt_boot IS NULL AND attempt_elapsed IS NULL""")==1L)
        check(local.scalar("SELECT COUNT(*) FROM activity_session")==0L)
        for (table in listOf("auto_session","auto_boot","auto_stop","auto_window"))
            if (local.scalar("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$table'")!=0L)
                check(local.scalar("SELECT COUNT(*) FROM $table")==0L)
    }

    private inline fun <T> temporary(password: ByteArray, block: (File) -> T): T {
        try {
            require(password.size in 12..512 && password.none { it == 0.toByte() })
            check(dir.usableSpace > reserve)
            val file = File.createTempFile("portable-", ".phdb", dir)
            try { return block(file) }
            finally {
                for (suffix in listOf("-journal","-wal","-shm","")) File(file.path+suffix).delete()
            }
        } finally { password.fill(0) }
    }

    // Always use SQLCipher passphrase mode, including when a password resembles a raw key.
    private fun open(file: File, password: ByteArray, create: Boolean): SQLiteDatabase {
        val key = "PrivateHealth/1/".encodeToByteArray() + password
        val flags = if (create) SQLiteDatabase.CREATE_IF_NECESSARY else SQLiteDatabase.OPEN_READONLY
        return try {
            SQLiteDatabase.openDatabase(file.path,key,null,flags,
                { _, _ -> error("Archive unavailable") },null)
        } finally { key.fill(0) }
    }

    fun write(out: OutputStream, password: ByteArray): Int = temporary(password) { file ->
        val count = open(file,password,true).use { archive ->
            archive.execSQL("PRAGMA synchronous=FULL")
            archive.atomic {
                archive.execSQL(schema)
                var index=0
                fun append(section: String, body: String) {
                    archive.execSQL("INSERT INTO snapshot VALUES(?,?,?)",
                        arrayOf<Any>(++index,section,body))
                    if (index % 256 == 0) check(file.length() <= limit && dir.usableSpace > reserve)
                }
                local.atomic { dump(::append) }
                val rows=index-1
                append("END",rows.toString())
                rows
            }
        }
        check(file.length() in 1..limit && read(file,password,false)==count)
        file.inputStream().use { check(it.copyTo(out)==file.length()) }
        out.flush()
        count
    }

    fun load(input: InputStream, password: ByteArray, restore: Boolean): Int = temporary(password) { file ->
        file.outputStream().use { out ->
            val buffer=ByteArray(65536)
            var total=0L
            while (true) {
                val n=input.read(buffer)
                if (n<0) break
                total+=n
                check(n>0 && total<=limit && dir.usableSpace>reserve)
                out.write(buffer,0,n)
            }
            check(total>0)
        }
        if (restore) check(dir.usableSpace>reserve+file.length())
        read(file,password,restore)
    }

    private fun read(file: File, password: ByteArray, restore: Boolean): Int =
        open(file,password,false).use { archive ->
            archive.execSQL("PRAGMA trusted_schema=OFF")
            archive.rawQuery("SELECT sql FROM sqlite_master WHERE name!='android_metadata'",none).use {
                check(it.moveToFirst() && it.getString(0)==schema && !it.moveToNext())
            }
            check(archive.scalar("PRAGMA page_count")*archive.scalar("PRAGMA page_size")==file.length())
            archive.rawQuery("PRAGMA cipher_integrity_check",none).use { check(!it.moveToFirst()) }
            archive.rawQuery("PRAGMA quick_check",none).use {
                check(it.moveToFirst() && it.getString(0)=="ok" && !it.moveToNext())
            }
            readSnapshot(archive,restore)
        }
}
