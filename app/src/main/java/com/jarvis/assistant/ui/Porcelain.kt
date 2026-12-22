package com.jarvis.assistant.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.jarvis.assistant.R

internal val Ink = Color(0xff292e29)
internal val Muted = Color(0xff686d64)
internal val Sage = Color(0xff7b896b)
internal val Paper = Color(0xfff7f4ed)
internal val Surface = Color(0xfffffdf7)
internal val Rule = Color(0x20465042)

@Composable
internal fun Copy(value: String, size: Int = 13, color: Color = Ink, modifier: Modifier = Modifier,
                  serif: Boolean = false, tracking: Float = 0f, medium: Boolean = false, align: TextAlign = TextAlign.Start) {
    BasicText(value, modifier, style = TextStyle(color, size.sp,
        fontFamily = if (serif) FontFamily.Serif else FontFamily.SansSerif,
        fontWeight = if (medium) FontWeight.Medium else FontWeight.Normal,
        textAlign = align, letterSpacing = tracking.em, lineHeight = (size * if (serif) 1.04f else 1.5f).sp))
}

@Composable
internal fun RuleLine() = Spacer(Modifier.fillMaxWidth().height(1.dp).background(Rule))

@Composable
internal fun Glyph(res: Int, description: String, onClick: () -> Unit, background: Color = Color.Transparent) {
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(44.dp).background(background, CircleShape), contentAlignment = Alignment.Center) {
            Image(painterResource(res), description, Modifier.size(21.dp),
                colorFilter = ColorFilter.tint(if (background == Color.Transparent) Ink else Paper))
        }
    }
}

@Composable
internal fun Masthead(home: Boolean, left: () -> Unit, settings: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Paper).padding(horizontal = 23.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Glyph(if (home) R.drawable.p_menu else R.drawable.p_back, if (home) "Меню" else "Назад", left)
            BasicText(buildAnnotatedString {
                append("jarvis")
                withStyle(SpanStyle(color = Sage)) { append(".") }
            }, style = TextStyle(Ink, 27.sp, fontFamily = FontFamily.Serif, letterSpacing = (-.05f).em))
            Glyph(R.drawable.p_settings, "Настройки", settings)
        }
        RuleLine()
    }
}

@Composable
internal fun Entry(label: String, detail: String = "", action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = action)
        .heightIn(min = 50.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Copy(label, modifier = Modifier.weight(1f))
        if (detail.isNotEmpty()) Copy(detail, 12, Muted, Modifier.weight(.9f).padding(start = 14.dp), align = TextAlign.End)
    }
    RuleLine()
}

@Composable
internal fun SectionLabel(label: String) =
    Copy(label, 11, Muted, Modifier.padding(top = 24.dp, bottom = 9.dp), tracking = .1f, medium = true)
