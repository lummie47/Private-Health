package local.health.watch

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.focus.FocusRequester
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import local.health.round.RoundScroll

// Use the measured rows at both edges. Do not request measurements of offscreen
// items. Read the changing scroll state in the drawing pass only.
internal fun Modifier.roundEdges(state: ScrollableState): Modifier = drawWithCache {
    val edge=RoundScroll(density)
    onDrawWithContent {
        drawContent()
        val above=state.canScrollBackward
        val below=state.canScrollForward
        if (above || below) {
            val fraction=when {
                !above -> 0f
                !below -> 1f
                state is ScrollState -> state.value.toFloat()/state.maxValue.coerceAtLeast(1)
                state is LazyListState -> {
                    val layout=state.layoutInfo
                    val rows=layout.visibleItemsInfo
                    if (rows.isEmpty()) 0f else {
                        val first=rows.first()
                        val last=rows.last()
                        val before=first.index+(-first.offset).coerceAtLeast(0).toFloat()/
                            (first.size+layout.mainAxisItemSpacing).coerceAtLeast(1)
                        val remaining=last.offset+last.size+layout.afterContentPadding-layout.viewportEndOffset
                        val after=layout.totalItemsCount-last.index-1+remaining.coerceAtLeast(0).toFloat()/
                            (last.size+layout.mainAxisItemSpacing).coerceAtLeast(1)
                        before/(before+after).coerceAtLeast(0.001f)
                    }
                }
                else -> 0f
            }
            edge.draw(drawContext.canvas.nativeCanvas,size.width,size.height,above,below,fraction)
        }
    }
}

/** Let Wear Compose batch dial ticks, animate the scroll and coordinate with touch. */
@Composable
internal fun Modifier.bezel(state: ScrollableState): Modifier {
    val focus = remember { FocusRequester() }
    val behavior = RotaryScrollableDefaults.behavior(
        scrollableState = state,
        hapticFeedbackEnabled = false
    )
    LaunchedEffect(focus) { focus.requestFocus() }
    return roundEdges(state).rotaryScrollable(behavior, focus)
}
