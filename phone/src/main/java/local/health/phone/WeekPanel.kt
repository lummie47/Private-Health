package local.health.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.text.NumberFormat

/** Weeks stay anchored on today so tapping a day never moves its column. */
internal fun weekEnding(day: LocalDate, today: LocalDate): LocalDate {
    val age=ChronoUnit.DAYS.between(day,today)
    return if (age<0) day else today.minusWeeks(age/7)
}

internal fun weekDates(day: LocalDate,today: LocalDate): List<LocalDate> {
    val end=weekEnding(day,today)
    return (6 downTo 0).map { end.minusDays(it.toLong()) }
}

@Composable
internal fun WeekPanel(day: LocalDate, today: LocalDate, values: Map<LocalDate,Long>?,
                       select: (LocalDate)->Unit) {
    val colors=MaterialTheme.colorScheme
    val dates=weekDates(day,today)
    val peak=dates.maxOf { values?.get(it) ?: 0L }.coerceAtLeast(1)
    val hasSteps=dates.any { values?.containsKey(it)==true }
    val prev=label(R.string.previous_seven)
    val next=label(R.string.next_seven)
    Surface(shape=RoundedCornerShape(26.dp),color=colors.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=8.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick={select(day.minusWeeks(1))},modifier=Modifier.semantics { contentDescription=prev }) {
                    Sign(Glyph.BACK,side=19.dp)
                }
                Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                    Text(label(R.string.week_steps),style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.Bold)
                    val format=DateTimeFormatter.ofPattern("d MMM",russian)
                    Text(dates.first().format(format)+" – "+dates.last().format(format),
                        color=colors.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
                }
                IconButton(enabled=dates.last()<today,onClick={select(day.plusWeeks(1).coerceAtMost(today))},
                    modifier=Modifier.semantics { contentDescription=next }) {
                    Sign(Glyph.NEXT,side=19.dp)
                }
            }
            Row(Modifier.fillMaxWidth().selectableGroup(),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
                for (date in dates) {
                    val active=date==day
                    val count=values?.get(date)
                    val tint=if (active) colors.primary else colors.onSurfaceVariant
                    val reading=when {
                        values==null -> ""
                        count==null -> label(R.string.empty)
                        else -> label(R.string.steps)+" · "+NumberFormat.getIntegerInstance(russian).format(count)
                    }
                    val caption=listOf(dateLabel(date),reading).filter { it.isNotEmpty() }.joinToString(", ")
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                        .background(if (active) colors.secondaryContainer else colors.surface)
                        .selectable(active,role=Role.RadioButton,onClick={select(date)})
                        .semantics { contentDescription=caption }
                        .padding(vertical=7.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        Text(date.format(DateTimeFormatter.ofPattern("EE",russian)).take(2),
                            style=MaterialTheme.typography.labelSmall,color=tint)
                        if (hasSteps) Box(Modifier.height(52.dp).padding(vertical=5.dp),contentAlignment=Alignment.BottomCenter) {
                            if (count==null || count==0L) {
                                Text(if (count==null) "—" else "0",fontSize=12.sp,color=tint)
                            } else {
                                val fraction=(count.toDouble()/peak).toFloat().coerceIn(0f,1f)
                                Box(Modifier.width(14.dp).height((42.dp*fraction).coerceAtLeast(2.dp))
                                    .background(colors.primary.copy(alpha=if (active) 1f else .56f),RoundedCornerShape(6.dp)))
                            }
                        }
                        Text(date.dayOfMonth.toString(),style=MaterialTheme.typography.titleSmall,
                            fontWeight=FontWeight.Bold,color=if (active) colors.onSecondaryContainer else colors.onSurface)
                    }
                }
            }
            if (values!=null && !hasSteps) {
                Text(label(R.string.week_empty),Modifier.align(Alignment.CenterHorizontally).padding(vertical=5.dp),
                    style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
            }
        }
    }
}
