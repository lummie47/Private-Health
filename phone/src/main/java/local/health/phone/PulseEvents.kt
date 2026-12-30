package local.health.phone

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import local.health.analytics.ActivityPoint
import local.health.analytics.Bucket
import local.health.analytics.Span
import java.time.Instant
import java.time.ZoneId

internal fun List<Bucket>.hourOf(at: Instant): Int {
    val ms=at.toEpochMilli()
    val found=binarySearchBy(ms) { it.start }
    val i=if (found>=0) found else -found-2
    require(i in indices && ms<get(i).end)
    return i
}

// The graph gives every bucket equal width, even on a day ending in a partial hour.
internal fun ActivityPoint.axisFraction(axis: List<Bucket>): Float {
    val i=axis.hourOf(at)
    val part=axis[i]
    val fraction=(at.toEpochMilli()-part.start).toDouble()/(part.end-part.start)
    return ((i+fraction)/axis.size).toFloat()
}

@Composable
internal fun PulseEvents(points: List<ActivityPoint>, axis: List<Bucket>, selected: Bucket,
                         active: ActivityPoint?, zone: ZoneId, position: ChartPosition,
                         choose: (Instant)->Unit) {
    val view=Span(Instant.ofEpochMilli(axis.first().start),Instant.ofEpochMilli(axis.last().end))
    val visible=remember(points,view) { points.filter { it.at in view } }
    var expanded by position.showEvents
    val current=if (active==null) -1 else points.indexOf(active)
    val before=if (current>=0) current-1 else points.indexOfLast { it.at.toEpochMilli()<selected.start }
    val after=if (current>=0) current+1 else points.indexOfFirst { it.at.toEpochMilli()>=selected.end }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Sign(Glyph.WATCH,MaterialTheme.colorScheme.primary,19.dp)
            Spacer(Modifier.width(6.dp))
            Text(label(R.string.watch_events),Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
            TextButton(onClick={ expanded=!expanded }) { Text(label(if (expanded) R.string.watch_hide else R.string.watch_show)) }
        }
        if (!expanded) return@Column
        EventDots(visible,view,visible.indexOfFirst { it==active },zone,axis,choose)
        Row(verticalAlignment=Alignment.CenterVertically) {
            val previous=label(R.string.watch_previous)
            val next=label(R.string.watch_next)
            IconButton(onClick={ points.getOrNull(before)?.let { choose(it.at) } },enabled=before in points.indices,
                modifier=Modifier.semantics { contentDescription=previous }) { Sign(Glyph.BACK) }
            Column(Modifier.weight(1f).semantics(mergeDescendants=true) { liveRegion=LiveRegionMode.Polite },
                horizontalAlignment=Alignment.CenterHorizontally) {
                if (active==null) {
                    Text(label(R.string.graph_event_absent),textAlign=TextAlign.Center,style=MaterialTheme.typography.bodyMedium)
                } else {
                    Text(label(active.caption()),style=MaterialTheme.typography.titleSmall,textAlign=TextAlign.Center)
                    Text(active.at.eventTime(zone),style=MaterialTheme.typography.bodyMedium,textAlign=TextAlign.Center)
                    Text(label(R.string.watch_index,current+1,points.size),color=MaterialTheme.colorScheme.primary,
                        style=MaterialTheme.typography.labelMedium)
                }
            }
            IconButton(onClick={ points.getOrNull(after)?.let { choose(it.at) } },enabled=after in points.indices,
                modifier=Modifier.semantics { contentDescription=next }) { Sign(Glyph.NEXT) }
        }
    }
}
