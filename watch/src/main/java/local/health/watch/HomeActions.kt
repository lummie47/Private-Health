package local.health.watch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Text

@Composable
internal fun HomeActions(pulse: () -> Unit, marks: () -> Unit) {
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep a full-width alternative when two readable targets no longer fit.
        if (maxWidth < 138.dp || scale > 1.3f) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Action(stringResource(R.string.spot_title), primary = true, onClick = pulse)
                Action(stringResource(R.string.quick_marks), onClick = marks)
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Shortcut(true, pulse)
                Shortcut(false, marks)
            }
        }
    }
}

@Composable
private fun RowScope.Shortcut(measure: Boolean, action: () -> Unit) {
    val ink = if (measure) Color(0xFF072D26) else Color.White
    val caption = stringResource(if (measure) R.string.spot_title else R.string.quick_marks)
    Column(Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(22.dp))
        .background(if (measure) Color(0xFF94E8CD) else Color(0xFF202329))
        .clickable(role = Role.Button, onClick = action)
        .semantics { if (measure) contentDescription = caption }
        .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
        Canvas(Modifier.size(18.dp)) {
            val u = size.width / 24
            val icon = Path().apply {
                if (measure) {
                    moveTo(u, 12*u)
                    lineTo(6*u, 12*u)
                    lineTo(10*u, 3*u)
                    lineTo(14*u, 21*u)
                    lineTo(18*u, 12*u)
                    lineTo(23*u, 12*u)
                } else {
                    moveTo(5*u, 21*u)
                    lineTo(5*u, 5*u)
                    quadraticTo(5*u, 3*u, 7*u, 3*u)
                    lineTo(17*u, 3*u)
                    quadraticTo(19*u, 3*u, 19*u, 5*u)
                    lineTo(19*u, 21*u)
                    lineTo(12*u, 17*u)
                    close()
                    moveTo(9*u, 10*u)
                    lineTo(15*u, 10*u)
                    moveTo(12*u, 7*u)
                    lineTo(12*u, 13*u)
                }
            }
            drawPath(icon, if (measure) ink else Color(0xFFFFCF87),
                style = Stroke(2.2f*u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        Text(if (measure) stringResource(R.string.hr) else caption,
            color = ink, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 15.sp)
    }
}
