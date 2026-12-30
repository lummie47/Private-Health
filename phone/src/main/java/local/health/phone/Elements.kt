package local.health.phone

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

@Composable
internal fun HealthTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (dark) darkColorScheme(
        background = Color.Black, surface = Color(0xFF15171E), surfaceContainer = Color(0xFF181B22),
        primary = Color(0xFF98E7D1), onPrimary = Color(0xFF05352E), secondaryContainer = Color(0xFF1F4440),
        onSecondaryContainer = Color(0xFFAAF2DB), onSurface = Color(0xFFF4F4FA),
        onBackground = Color(0xFFF4F4FA), onSurfaceVariant = Color(0xFFB7B9C9), outlineVariant = Color(0xFF333640))
    else lightColorScheme(background = Color(0xFFF2F4F8), surface = Color.White,
        surfaceContainer = Color.White, primary = Color(0xFF006B5A), onPrimary = Color.White,
        secondaryContainer = Color(0xFFD4F5EB), onSecondaryContainer = Color(0xFF075949),
        onBackground = Color(0xFF171B2A), onSurface = Color(0xFF171B2A),
        onSurfaceVariant = Color(0xFF565C70), outlineVariant = Color(0xFFE2E5EF))
    MaterialTheme(colorScheme = colors, content = content)
}

internal enum class Glyph { HOME, MOON, HEART, STEPS, DATA, BACK, NEXT, HISTORY, BOOK, PLUS, WATCH }

@Composable
internal fun HealthNavigation(page: Int, select: (Int) -> Unit) {
    val tabs = listOf(R.string.overview to Glyph.HOME, R.string.sleep to Glyph.MOON,
        R.string.log_title to Glyph.HISTORY, R.string.data to Glyph.DATA,
        R.string.journal to Glyph.BOOK)
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
        tabs.forEachIndexed { index, (name, glyph) ->
            val colors=MaterialTheme.colorScheme
            NavigationBarItem(selected = page == index, onClick = { select(index) },
                colors=NavigationBarItemDefaults.colors(
                    indicatorColor=colors.secondaryContainer,selectedIconColor=colors.onSecondaryContainer,
                    selectedTextColor=colors.primary,unselectedIconColor=colors.onSurfaceVariant,
                    unselectedTextColor=colors.onSurfaceVariant),
                icon = { Sign(glyph) }, label = { Text(label(name),textAlign=androidx.compose.ui.text.style.TextAlign.Center) })
        }
    }
}

@Composable
internal fun Sign(which: Glyph, tint: Color = LocalContentColor.current, side: Dp = 24.dp) {
    Canvas(Modifier.size(side)) {
        val u = size.width / 24
        val pen = Stroke(1.9f*u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun p(x:Int,y:Int) = Offset(x*u,y*u)
        fun line(vararg xy:Int) {
            val path=Path().apply {
                moveTo(xy[0]*u,xy[1]*u)
                for(i in 2 until xy.size step 2) lineTo(xy[i]*u,xy[i+1]*u)
            }
            drawPath(path,tint,style=pen)
        }
        when(which) {
            Glyph.WATCH -> {
                line(8,5,9,1,15,1,16,5)
                line(8,19,9,23,15,23,16,19)
                drawRoundRect(tint,p(5,5),Size(14*u,14*u),CornerRadius(5*u),style=pen)
                line(12,9,12,12,15,13)
            }
            Glyph.HOME -> { line(3,10,12,3,21,10,21,20,3,20,3,10); line(9,15,15,15) }
            Glyph.MOON -> {
                drawPath(Path().apply {
                    moveTo(10*u,3*u)
                    cubicTo(-2*u,7*u,4*u,25*u,16*u,20*u)
                    quadraticTo(20*u,18*u,21*u,14*u)
                    cubicTo(14*u,17*u,7*u,10*u,10*u,3*u)
                },tint,style=pen)
                line(17,3,17,8);line(14,5,20,5)
            }
            Glyph.HEART -> drawPath(Path().apply {
                moveTo(12*u,21*u)
                cubicTo(-8*u,9*u,7*u,-2*u,12*u,7*u)
                cubicTo(17*u,-2*u,32*u,9*u,12*u,21*u)
            },tint)
            Glyph.STEPS -> {
                drawOval(tint,p(4,7),Size(6*u,10*u))
                drawOval(tint,p(14,2),Size(6*u,10*u))
                drawCircle(tint,2.4f*u,p(7,20)); drawCircle(tint,2.4f*u,p(17,15))
            }
            Glyph.DATA -> {
                drawRoundRect(tint,p(4,3),Size(16*u,18*u),CornerRadius(3*u),style=pen)
                line(8,9,16,9);line(8,14,13,14)
            }
            Glyph.BACK -> line(15,6,9,12,15,18)
            Glyph.NEXT -> line(9,6,15,12,9,18)
            Glyph.HISTORY -> {drawCircle(tint,9*u,style=pen);line(12,7,12,12,16,14)}
            Glyph.BOOK -> {
                line(5,3,20,3,20,21,5,21,5,3)
                line(3,8,7,8); line(3,16,7,16); line(10,9,16,9); line(10,13,14,13)
            }
            Glyph.PLUS -> {line(12,4,12,20);line(4,12,20,12)}
        }
    }
}

@Composable
internal fun Section(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

// Decorative landscape only. Never encode a measurement in this illustration.
@Composable
internal fun NightPanel(title: String, main: String, caption: String, open: (() -> Unit)? = null) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp))
        .background(Brush.linearGradient(listOf(Color(0xFF232047),Color(0xFF484487),Color(0xFF6661A6))))
        .then(if (open == null) Modifier else Modifier.clickable(onClick = open))) {
        Canvas(Modifier.matchParentSize()) {
            val w=size.width
            val h=size.height
            val r=minOf(w*.083f,h*.18f)
            val moon=Offset(w*.818f,h*.36f)
            drawCircle(Brush.radialGradient(listOf(Color(0x50FFEBBD),Color.Transparent),moon,r*2.7f), r*2.7f, moon)
            drawCircle(Color(0xFFFFE7BB),r,moon)
            listOf(.56f to .19f,.65f to .4f,.91f to .13f,.95f to .47f,.71f to .12f,.58f to .61f).forEachIndexed { i,(x,y) ->
                drawCircle(Color(0xCFEEE8FF),if (i%2==0) 1.6.dp.toPx() else 1.dp.toPx(),Offset(w*x,h*y))
            }
            fun hill(start:Float,a:Float,b:Float,end:Float,color:Long) {
                drawPath(Path().apply {
                    moveTo(0f,h*start)
                    cubicTo(w*.44f,h*a,w*.67f,h*b,w,h*end)
                    lineTo(w,h);lineTo(0f,h); close()
                }, Color(color))
            }
            hill(1.1f,1.15f,.46f,.64f,0xFF7E75BA)
            hill(.84f,1.18f,.61f,.80f,0xFF514D91)
            hill(1.08f,.99f,1.08f,.69f,0xFF302C62)
            drawRect(Brush.horizontalGradient(listOf(Color(0xFF242144),Color.Transparent),endX=w*.85f))
        }
        Column(Modifier.fillMaxWidth(.73f).padding(start=22.dp,top=20.dp,bottom=22.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sign(Glyph.MOON, Color(0xFFE3DEFF), 20.dp)
                Spacer(Modifier.width(8.dp))
                Text(title, color=Color(0xFFE3DEFF), style=MaterialTheme.typography.titleSmall)
            }
            Text(main, color=Color.White, style=MaterialTheme.typography.headlineMedium, fontWeight=FontWeight.Bold)
            Text(caption, color=Color(0xFFEAE7FF), style=MaterialTheme.typography.bodyMedium)
        }
    }
}
