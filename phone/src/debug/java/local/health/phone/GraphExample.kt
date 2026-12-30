package local.health.phone

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.time.*
import local.health.analytics.*
import local.health.model.*

/** Debug-only, isolated example. No repository, file picker, sensor or persistence. */
@Composable
internal fun GraphExample(type: Series) {
    var show by remember { mutableStateOf(false) }
    OutlinedButton(onClick={show=true}) { Text(label(R.string.preview_plot)) }
    if (!show) return
    val window = remember { ChartWindow(LocalDate.of(2024,5,1),LocalDate.of(2024,5,30),ZoneOffset.UTC) }
    val chart = remember(type) {
        val b = TrendBuilder(type,window)
        val shape = listOf(4,5,3,7,10,8,2,1,6,9,5,2)
        repeat(window.days) { day ->
            if (day == 9 || day == 18) return@repeat
            val v = shape[day%shape.size]
            val t = window.from + day * 86_400_000L + 54_000_000L
            when (type) {
                Series.SLEEP -> b.sleep(day,Duration.ofMinutes(314L + 16*v))
                Series.STEPS -> b.observe(Sample("a".repeat(64),Metric.STEPS_DAILY,1400.0 + v*850,
                    Quality.UNKNOWN,t,t,t,0,0,0,"UNSPECIFIED"))
                Series.DISTANCE,Series.ELEVATION,Series.FLOORS,Series.CALORIES -> {
                    val daily=when (type) {
                        Series.DISTANCE -> 950.0 + v*600
                        Series.ELEVATION -> v*4.25
                        Series.FLOORS -> v*1.25
                        else -> 1320.0 + v*85
                    }
                    b.observe(Sample("c".repeat(64),requireNotNull(type.total),daily,
                        Quality.UNKNOWN,t,t,t,0,0,0,"UNSPECIFIED"))
                }
                Series.PULSE, Series.SPOT -> {
                    val mode = if (type==Series.SPOT) Acquisition.SPOT else Acquisition.PASSIVE
                    for (i in 0..2) {
                        val time=t+i*10000
                        b.observe(Sample("b".repeat(64),Metric.HR,52.0+v*3+i*8,Quality.VALID,
                            time,time,time,0,0,0,"ACCURACY_HIGH",mode))
                    }
                }
                Series.ALL -> Unit
            }
        }
        b.finish()
    }
    Dialog(onDismissRequest={show=false},properties=DialogProperties(
        securePolicy=SecureFlagPolicy.SecureOn,usePlatformDefaultWidth=false)) {
        Surface(modifier=Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                Text(label(R.string.demo),color=MaterialTheme.colorScheme.primary,
                    style=MaterialTheme.typography.titleMedium)
                TextButton(onClick={show=false}) { Text(label(R.string.close_demo)) }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    TrendPanel(chart,type,window,null)
                }
            }
        }
    }
}
