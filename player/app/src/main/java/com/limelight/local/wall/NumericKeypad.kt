package com.limelight.local.wall

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.limelight.R

/**
 * One key of the in-panel number pad: 62 tall, a ray target that never opens the system
 * keyboard. Fix Match's TMDB id entry and the 隐私密码 sheet share it.
 */
@Composable
internal fun KeypadButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDesc: String? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(source)
    val hot = hovered && enabled
    val bg by animateColorAsState(
        when {
            primary -> if (hot) Color.White else Wall.Text
            hot -> Wall.SurfaceHi
            else -> Wall.Surface
        },
        tween(100),
        label = "kp-bg",
    )
    Box(
        modifier = modifier
            .height(62.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .then(
                if (contentDesc != null) Modifier.semantics { contentDescription = contentDesc }
                else Modifier,
            )
            .then(if (enabled) Modifier.ray(source, onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = WallType.Label.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = if (primary) Wall.Bg else Wall.Text,
            maxLines = 1,
        )
    }
}

/**
 * The 隐私密码 pad: a row of dots for what has been typed, then 1–9, 退格 · 0 · [submitLabel].
 * [submitLabel] is the white key and takes [minLength] digits or more; nothing goes past
 * [maxLength]. The digits are never drawn, only how many there are.
 */
@Composable
internal fun PinPad(
    length: Int,
    maxLength: Int,
    minLength: Int,
    submitLabel: String,
    enabled: Boolean,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.width(372.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().height(56.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Four slots always, six once a fifth digit goes in: how long the PIN is stays private
            val slots = if (length > 4) maxLength else 4
            repeat(slots) { i ->
                Box(
                    Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(if (i < length) Wall.Text else Wall.Fill),
                )
            }
        }
        val rows = listOf("123", "456", "789")
        for (digits in rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (d in digits) {
                    KeypadButton(
                        label = d.toString(),
                        onClick = { onDigit(d) },
                        enabled = enabled && length < maxLength,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KeypadButton(
                label = "⌫",
                contentDesc = stringResource(R.string.fix_match_key_backspace),
                onClick = onBackspace,
                enabled = enabled && length > 0,
                modifier = Modifier.weight(1f),
            )
            KeypadButton(
                label = "0",
                onClick = { onDigit('0') },
                enabled = enabled && length < maxLength,
                modifier = Modifier.weight(1f),
            )
            KeypadButton(
                label = submitLabel,
                onClick = onSubmit,
                enabled = enabled && length >= minLength,
                primary = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
