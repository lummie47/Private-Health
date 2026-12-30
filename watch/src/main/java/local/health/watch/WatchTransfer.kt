package local.health.watch

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.*
import android.os.Process
import java.security.MessageDigest

internal const val OLD_WATCH = "local.health.watch.debug"
internal const val PERSONAL_WATCH = "local.health.watch.direct"
internal const val EXPORT_ACTIVITY = "local.health.watch.LegacyExportActivity"
internal const val IMPORT_ACTIVITY = "local.health.watch.WatchImportActivity"
internal const val ONCE = "local.health.watch.queue.ONCE"

/** Both fixed package names, both current single signers, this profile and no shared UID. */
internal fun Context.migrationPeer(sender: Boolean): Int {
    check(packageName==if (sender) OLD_WATCH else PERSONAL_WATCH)
    check(packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH))
    check(!getSystemService(KeyguardManager::class.java).isDeviceLocked)
    check(control().getString("lastAction","idle") in setOf("idle","stopped") &&
        !control().getBoolean("resume",false))
    val source=BuildConfig.LEGACY_PIN
    val recipient=BuildConfig.OWNER_PIN
    check(source.length==64 && recipient.length==64 && source!=recipient)
    fun uid(name: String, pin: String, debug: Boolean, minimum: Long): Int {
        val info=packageManager.getPackageInfo(name,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        val app=checkNotNull(info.applicationInfo)
        check(info.packageName==name && app.enabled && info.longVersionCode>=minimum)
        check((app.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0)==debug)
        check(UserHandle.getUserHandleForUid(app.uid)==Process.myUserHandle())
        check(packageManager.getPackagesForUid(app.uid)?.singleOrNull()==name)
        val signing=checkNotNull(info.signingInfo)
        val cert=signing.apkContentsSigners.single().toByteArray()
        val actual=MessageDigest.getInstance("SHA-256").digest(cert)
        val required=ByteArray(32) { pin.substring(2*it,2*it+2).toInt(16).toByte() }
        check(MessageDigest.isEqual(actual,required))
        return app.uid
    }
    val old=uid(OLD_WATCH,source,true,11)
    val personal=uid(PERSONAL_WATCH,recipient,false,36)
    check(old!=personal && Process.myUid()==if (sender) old else personal)
    return if (sender) personal else old
}

/** The Activity result carries only a short-lived Binder. The ciphertext has no filesystem name. */
internal class QueueOffer(
    private val reader: ParcelFileDescriptor,
    private val password: ByteArray,
    private val recipient: Int,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val authenticate: () -> Int
) : Binder(), AutoCloseable {
    private val expires=elapsed()+60_000
    private var used=false
    private val expiry=Runnable { close() }
    private val handler=Handler(Looper.getMainLooper())
    init { check(handler.postDelayed(expiry,60_000)) }

    @Synchronized override fun close() {
        if (used) return
        used=true
        handler.removeCallbacks(expiry)
        password.fill(0)
        reader.close()
    }

    @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code!=IBinder.FIRST_CALL_TRANSACTION || reply==null || (flags and IBinder.FLAG_ONEWAY)!=0 || used ||
            getCallingUid()!=recipient) return false
        return try {
            data.enforceInterface(ONCE)
            data.enforceNoDataAvail()
            check(elapsed()<expires && authenticate()==recipient)
            // Package and lock state checks may finish after the deadline, even
            // when the main thread has not yet run the delayed cleanup.
            check(!used && elapsed()<expires)
            reply.writeNoException()
            reply.writeTypedObject(reader,0)
            reply.writeByteArray(password)
            true
        } finally { close() }
    }
}

internal fun <T> collectOffer(handle: IBinder, receive: (ParcelFileDescriptor,ByteArray) -> T): T {
    val request=Parcel.obtain(handle)
    val reply=Parcel.obtain()
    try {
        request.writeInterfaceToken(ONCE)
        check(handle.transact(IBinder.FIRST_CALL_TRANSACTION,request,reply,0))
        reply.readException()
        val descriptor=checkNotNull(reply.readTypedObject(ParcelFileDescriptor.CREATOR))
        return descriptor.use {
            val secret=checkNotNull(reply.createByteArray())
            try {
                check(secret.size==44)
                reply.enforceNoDataAvail()
                receive(descriptor,secret)
            } finally { secret.fill(0) }
        }
    } finally {
        reply.recycle()
        request.recycle()
    }
}
