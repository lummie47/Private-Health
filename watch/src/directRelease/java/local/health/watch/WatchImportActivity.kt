package local.health.watch

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import local.health.documents.GuardedActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import local.health.direct.WatchRestore
import local.health.storage.Vault

class WatchImportActivity : GuardedActivity() {
    private val worker=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var phase by mutableStateOf(MigrationPhase.CHECKING)
    private var requestedUid: Int?=null

    private val source=registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val old=requestedUid
        requestedUid=null
        if (old==null || phase!=MigrationPhase.WAITING || result.resultCode!=Activity.RESULT_OK) {
            phase=MigrationPhase.CANCELLED
            return@registerForActivityResult
        }
        phase=MigrationPhase.WORKING
        val app=applicationContext
        worker.launch {
            phase=try {
                val handle=checkNotNull(result.data?.extras?.getBinder(ONCE))
                withContext(Dispatchers.IO) {
                    WatchRestore.guarded(app) {
                        check(app.migrationPeer(false)==old)
                        Vault.open(app).requireWatchRestoreTarget()
                        collectOffer(handle) { descriptor,password ->
                            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                                Vault.open(app).restoreWatchCopy(input,password)
                            }
                        }
                    }.get()
                }
                MigrationPhase.DONE
            } catch (_: Exception) { MigrationPhase.REFUSED }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureMigrationWindow()
        if (savedInstanceState!=null) {
            finish()
            return
        }
        val app=applicationContext
        setContent {
            LaunchedEffect(Unit) {
                phase=if (withContext(Dispatchers.IO) {
                    runCatching {
                        WatchRestore.guarded(app) {
                            Vault.open(app).requireWatchRestoreTarget()
                            app.migrationPeer(false)
                        }.get()
                    }.isSuccess
                }) MigrationPhase.ASK else MigrationPhase.REFUSED
            }
            MigrationPanel(false,phase,{
                if (phase==MigrationPhase.DONE) setResult(Activity.RESULT_OK)
                finish()
            }) {
                if (!hasWindowFocus() || phase!=MigrationPhase.ASK) return@MigrationPanel
                phase=MigrationPhase.WAITING
                try {
                    requestedUid=app.migrationPeer(false)
                    source.launch(Intent(ONCE).setClassName(OLD_WATCH,EXPORT_ACTIVITY))
                } catch (_: Exception) {
                    requestedUid=null
                    phase=MigrationPhase.REFUSED
                }
            }
        }
    }

    override fun onDestroy() {
        worker.cancel()
        super.onDestroy()
    }
}
