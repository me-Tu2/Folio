package com.folio.translator

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class Pal(
    val bg: Color, val sf: Color, val bd: Color, val tx: Color, val mu: Color,
    val ac: Color, val ac2: Color, val out: Color, val dark: Boolean
)

val LightPal = Pal(
    Color(0xFFF7F6F2), Color(0xFFFFFFFF), Color(0xFFE3E1DA), Color(0xFF1D1C19), Color(0xFF7A776F),
    Color(0xFF3B6355), Color(0xFFE6EEE9), Color(0xFFE9E8E3), false
)
val DarkPal = Pal(
    Color(0xFF131312), Color(0xFF1B1B1A), Color(0xFF2B2B29), Color(0xFFECEBE6), Color(0xFF8F8C84),
    Color(0xFF9CC4B3), Color(0xFF222B27), Color(0xFF0C0C0B), true
)
val LocalPal = staticCompositionLocalOf { LightPal }

@Composable
fun FolioTheme(mode: String, content: @Composable () -> Unit) {
    val dark = when (mode) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val pal = if (dark) DarkPal else LightPal
    val cs = if (dark) darkColorScheme(
        primary = pal.ac, onPrimary = pal.bg, background = pal.bg, surface = pal.sf,
        onSurface = pal.tx, onBackground = pal.tx, outline = pal.bd
    ) else lightColorScheme(
        primary = pal.ac, onPrimary = pal.bg, background = pal.bg, surface = pal.sf,
        onSurface = pal.tx, onBackground = pal.tx, outline = pal.bd
    )
    CompositionLocalProvider(LocalPal provides pal) {
        MaterialTheme(colorScheme = cs) {
            Surface(Modifier.fillMaxSize(), color = pal.bg, contentColor = pal.tx, content = content)
        }
    }
}

/** Spring press-scale + click (+ optional long press). Put it FIRST in the modifier chain. */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.pressClick(onLong: (() -> Unit)? = null, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.96f else 1f, spring(dampingRatio = 0.5f, stiffness = 400f), label = "press")
    this
        .graphicsLayer { scaleX = s; scaleY = s }
        .combinedClickable(interactionSource = src, indication = null, onLongClick = onLong, onClick = onClick)
}

@Composable
fun Title(t: String) {
    Text(
        t, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp, letterSpacing = (-0.3).sp, color = LocalPal.current.tx
    )
}

@Composable
fun Lbl(t: String) {
    Text(
        t.uppercase(), fontSize = 11.sp, letterSpacing = 0.8.sp, color = LocalPal.current.mu,
        modifier = Modifier.padding(top = 24.dp, bottom = 8.dp)
    )
}

@Composable
fun IconBox(icon: ImageVector, desc: String, active: Boolean = false, onClick: () -> Unit) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier.pressClick(onClick = onClick).size(36.dp).clip(shape)
            .background(if (active) pal.ac2 else Color.Transparent)
            .border(1.dp, if (active) pal.ac2 else pal.bd, shape),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = if (active) pal.ac else pal.mu, modifier = Modifier.size(20.dp))
    }
}

@Composable
fun Seg(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(pal.sf).border(1.dp, pal.bd, shape).padding(3.dp)
    ) {
        options.forEach { (v, label) ->
            val on = v == selected
            val bg by animateColorAsState(if (on) pal.ac2 else Color.Transparent, spring(), label = "seg")
            Box(
                Modifier.weight(1f).pressClick { onSelect(v) }.clip(RoundedCornerShape(9.dp)).background(bg)
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    label, fontSize = 14.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) pal.ac else pal.mu
                )
            }
        }
    }
}

@Composable
fun FChip(label: String, on: Boolean, onClick: () -> Unit) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(20.dp)
    val bg by animateColorAsState(if (on) pal.ac2 else pal.sf, spring(), label = "chip")
    Box(
        Modifier.pressClick(onClick = onClick).clip(shape).background(bg)
            .border(1.dp, if (on) pal.ac else pal.bd, shape)
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Text(
            label, fontSize = 14.sp, color = if (on) pal.ac else pal.tx,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
fun PrimaryBtn(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPal.current
    Box(
        modifier.pressClick(onClick = onClick).fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(pal.ac).padding(vertical = 15.dp),
        contentAlignment = Alignment.Center
    ) { Text(label, color = pal.bg, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
}

@Composable
fun OutlineBtn(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPal.current
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.pressClick(onClick = onClick).fillMaxWidth().clip(shape).border(1.dp, pal.bd, shape)
            .padding(vertical = 15.dp),
        contentAlignment = Alignment.Center
    ) { Text(label, color = pal.tx, fontWeight = FontWeight.Medium, fontSize = 15.sp) }
}

@Composable
fun tfColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = LocalPal.current.ac, unfocusedBorderColor = LocalPal.current.bd,
    focusedTextColor = LocalPal.current.tx, unfocusedTextColor = LocalPal.current.tx,
    cursorColor = LocalPal.current.ac
)

val COVERS = listOf(
    Color(0xFF33393E), Color(0xFF6A4D3A), Color(0xFF3B4A45),
    Color(0xFF4D4357), Color(0xFF5A5A46), Color(0xFF2F4350)
)
