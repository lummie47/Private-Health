package local.health.phone

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import local.health.model.*
import local.health.storage.History
import java.time.*

// Debug preview only. No Context, Vault, navigation destination or file import.
@Preview(locale = "ru", widthDp = 412, heightDp = 900)
@Preview(locale = "ru", widthDp = 360, heightDp = 850, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Preview(locale = "ru", widthDp = 360, heightDp = 1050, fontScale = 1.4f)
@Composable
private fun SyntheticOverview() {
    val day = LocalDate.of(2024, 5, 15)
    val time = day.atTime(11, 42).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val pulse = Sample("a".repeat(64), Metric.HR, 72.0, Quality.VALID,
        time, time, time, 0, 0, 0, "ACCURACY_HIGH")
    val steps = Sample("b".repeat(64), Metric.STEPS_DAILY, 4628.0, Quality.UNKNOWN,
        time, time, time, 0, 0, 0, "UNSPECIFIED")
    val history = History(2, pulse, steps)
    HealthTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.demo))
                Overview(day,day,SummaryData(history,Duration.ofMinutes(427)),
                    false,{},{},{})
            }
        }
    }
}
