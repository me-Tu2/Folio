package com.folio.translator

import android.app.Activity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

class TForm {
    var docId by mutableStateOf<String?>(null)
    var mode by mutableStateOf(Mode.BOOK)
    var lang by mutableStateOf(Lang.ROMAN_URDU)
    var tone by mutableStateOf(Tone.DESI)
    var all by mutableStateOf(true)
    var from by mutableStateOf("1")
    var to by mutableStateOf("20")
}

@Composable
fun FolioRoot() {
    var theme by remember { mutableStateOf(Repo.theme) }
    FolioTheme(theme) { Shell { n -> Repo.theme = n; theme = n } }
}

@Composable
private fun Shell(setTheme: (String) -> Unit) {
    val pal = LocalPal.current
    val view = LocalView.current
    SideEffect {
        val w = (view.context as Activity).window
        w.statusBarColor = pal.bg.toArgb()
        w.navigationBarColor = pal.bg.toArgb()
        val c = WindowCompat.getInsetsController(w, view)
        c.isAppearanceLightStatusBars = !pal.dark
        c.isAppearanceLightNavigationBars = !pal.dark
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var readerId by rememberSaveable { mutableStateOf<String?>(null) }
    var hideNav by remember { mutableStateOf(false) }
    val form = remember { TForm() }

    LaunchedEffect(tab) {
        if (tab != 2) hideNav = false
    }

    Box(Modifier.fillMaxSize().background(pal.bg)) {
        AnimatedContent(
            targetState = tab,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                (fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                    slideInVertically(spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)) { it / 28 }) togetherWith
                    fadeOut(spring(stiffness = Spring.StiffnessMedium))
            },
            label = "tab"
        ) { t ->
            when (t) {
                0 -> LibraryScreen(
                    onOpen = { Repo.touchOpened(it); readerId = it; tab = 2 },
                    onTheme = { setTheme(if (pal.dark) "light" else "dark") }
                )
                1 -> TranslateScreen(form) { Repo.touchOpened(it); readerId = it; tab = 2 }
                else -> ReaderScreen(
                    docId = readerId,
                    onHudChange = { visible -> hideNav = !visible }
                )
            }
        }

        AnimatedVisibility(
            visible = !hideNav,
            enter = slideInVertically(spring(dampingRatio = 0.78f, stiffness = 360f)) { it * 2 } + fadeIn(),
            exit = slideOutVertically(spring(stiffness = 380f)) { it * 2 } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            CompactGlassPillNav(
                tab = tab,
                onSelect = { tab = it }
            )
        }
    }
}

@Composable
private fun CompactGlassPillNav(tab: Int, onSelect: (Int) -> Unit) {
    val pal = LocalPal.current
    val glassFill = if (pal.dark) Color(0xCC191918) else Color(0xE8FFFFFF)
    val glassBorder = Brush.verticalGradient(
        if (pal.dark) listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.05f))
        else listOf(Color.White.copy(alpha = 0.96f), pal.bd)
    )
    val pillFill = if (pal.dark) pal.ac.copy(alpha = 0.18f) else pal.ac2
    val pillBorder = pal.ac.copy(alpha = if (pal.dark) 0.34f else 0.26f)
    val items = listOf(
        "Library" to Icons.Outlined.LibraryBooks,
        "Translate" to Icons.Outlined.Translate,
        "Reader" to Icons.Outlined.MenuBook
    )

    Box(
        Modifier
            .padding(bottom = 14.dp)
            .width(244.dp)
            .height(52.dp)
            .shadow(
                elevation = if (pal.dark) 20.dp else 12.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.35f),
                spotColor = Color.Black.copy(alpha = 0.45f)
            )
            .clip(CircleShape)
            .background(glassFill)
            .border(1.dp, glassBorder, CircleShape)
            .padding(4.dp)
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val tabW = maxWidth / items.size
            val offsetX by animateDpAsState(
                targetValue = tabW * tab,
                animationSpec = spring(dampingRatio = 0.70f, stiffness = 380f),
                label = "pill"
            )
            Box(
                Modifier
                    .offset(x = offsetX)
                    .width(tabW)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(pillFill)
                    .border(0.8.dp, pillBorder, CircleShape)
            )
            Row(Modifier.fillMaxSize()) {
                items.forEachIndexed { i, (label, icon) ->
                    val sel = i == tab
                    val sc by animateFloatAsState(
                        if (sel) 1.07f else 0.96f,
                        spring(dampingRatio = 0.58f, stiffness = 360f),
                        label = "navSc"
                    )
                    val tint by animateColorAsState(
                        if (sel) pal.ac else pal.mu,
                        spring(stiffness = Spring.StiffnessMedium),
                        label = "navCol"
                    )
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { onSelect(i) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            icon, label, tint = tint,
                            modifier = Modifier.size(19.dp).graphicsLayer { scaleX = sc; scaleY = sc }
                        )
                        Text(
                            label,
                            fontSize = 9.5.sp,
                            lineHeight = 10.sp,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                            color = tint
                        )
                    }
                }
            }
        }
    }
}
