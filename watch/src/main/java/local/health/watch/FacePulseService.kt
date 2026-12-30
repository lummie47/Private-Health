package local.health.watch

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.wear.watchface.complications.data.*
import androidx.wear.watchface.complications.datasource.*
import kotlinx.coroutines.*
import local.health.model.*
import local.health.storage.Vault
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

class FacePulseService : ComplicationDataSourceService() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        if (type==ComplicationType.SHORT_TEXT) emptyReading() else null

    override fun onComplicationRequest(request: ComplicationRequest, listener: ComplicationRequestListener) {
        scope.launch {
            val data = try {
                withContext(Dispatchers.IO) { readCache() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            catch (_: LinkageError) { null }
            listener.onComplicationData(data ?: emptyReading())
        }
    }

    private fun plain(text: String) = PlainComplicationText.Builder(text).build()

    private fun emptyReading() = ShortTextComplicationData.Builder(
        plain("♥ —"),plain(getString(R.string.face_unavailable))).build()

    private fun readCache(): ComplicationData? {
        if (!allowed(heartPermission)) return null
        val now = System.currentTimeMillis()
        val row = Vault.open(applicationContext).latestToday(now-FACE_TTL_MS,now+1).first ?: return null
        val boot = Settings.Global.getInt(contentResolver,Settings.Global.BOOT_COUNT)
        val expiry = row.faceExpiry(System.currentTimeMillis(),SystemClock.elapsedRealtime(),boot) ?: return null
        val measured = Instant.ofEpochMilli(row.endMs)
        val time = measured.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
        val bpm = requireNotNull(row.value).roundToInt()
        return ShortTextComplicationData.Builder(plain(getString(R.string.face_value,bpm)),
            plain(getString(R.string.face_description,bpm,time)))
            .setTitle(plain(time))
            .setValidTimeRange(TimeRange.between(measured,Instant.ofEpochMilli(expiry)))
            .apply { protectReading() }
            .build()
    }
    // AndroidX API 1.3.0-rc01.txt lists both methods on ShortTextComplicationData.Builder.
    // Lint 8.13 incorrectly resolves their declaring type to the hidden generic BaseBuilder.
    @android.annotation.SuppressLint("RestrictedApi")
    private fun ShortTextComplicationData.Builder.protectReading() {
        setPersistencePolicy(ComplicationPersistencePolicies.DO_NOT_PERSIST)
        setDisplayPolicy(ComplicationDisplayPolicies.DO_NOT_SHOW_WHEN_DEVICE_LOCKED)
    }
}

/** Only an invalidation, never a measurement payload. No timer or scheduled work. */
internal object FaceUpdates {
    private var last: Long? = null

    @Synchronized fun notify(context: Context, immediate: Boolean) {
        if (BuildConfig.FLAVOR=="wrist") return
        val elapsed = SystemClock.elapsedRealtime()
        if (!immediate && last?.let { elapsed-it < 15*60_000L }==true) return
        // A complication failure must never mark an already committed batch as lost.
        try {
            ComplicationDataSourceUpdateRequester.create(context.applicationContext,
                ComponentName(context,FacePulseService::class.java)).requestUpdateAll()
            last=elapsed
        } catch (_: Exception) { }
        catch (_: LinkageError) { }
    }
}
