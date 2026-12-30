package local.health.watch

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme

internal enum class MigrationPhase { CHECKING, ASK, WAITING, WORKING, CANCELLED, REFUSED, DONE }

internal fun ComponentActivity.secureMigrationWindow() {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    window.decorView.filterTouchesWhenObscured=true
}

@Composable
internal fun MigrationPanel(sender: Boolean, phase: MigrationPhase, close: () -> Unit,
                            proceed: () -> Unit) {
    val working=phase==MigrationPhase.WORKING
    BackHandler { if (!working) close() }
    val view=androidx.compose.ui.platform.LocalView.current
    DisposableEffect(working) {
        val prior=view.keepScreenOn
        if (working) view.keepScreenOn=true
        onDispose { view.keepScreenOn=prior }
    }
    MaterialTheme {
        val list=rememberLazyListState()
        LaunchedEffect(phase) { list.scrollToItem(0) }
        LazyColumn(Modifier.fillMaxSize().background(Color.Black).bezel(list),state=list,
            contentPadding=PaddingValues(horizontal=24.dp,vertical=28.dp),
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
            item { Heading(label(when {
                phase==MigrationPhase.DONE -> R.string.moved
                sender -> R.string.copy_ask
                else -> R.string.copy_title
            })) }
            when (phase) {
                MigrationPhase.CHECKING -> item { Detail(label(R.string.checking)) }
                MigrationPhase.WAITING -> item { Detail(label(R.string.copy_wait)) }
                MigrationPhase.ASK -> {
                    item { Detail(label(if (sender) R.string.copy_to else R.string.copy_from)) }
                    item { Action(label(if (sender) R.string.copy_allow else R.string.copy_open),primary=true) { proceed() } }
                }
                MigrationPhase.WORKING -> item { Detail(label(R.string.copy_busy)) }
                MigrationPhase.REFUSED -> item { Detail(label(R.string.copy_denied)) }
                MigrationPhase.CANCELLED -> item { Detail(label(R.string.copy_cancelled)) }
                MigrationPhase.DONE -> {
                    item { Detail(label(R.string.copy_next)) }
                }
            }
            if (!working) item {
                Action(label(if (phase==MigrationPhase.ASK) R.string.copy_cancel else R.string.back)) { close() }
            }
        }
    }
}
