package com.limelight.local.wall

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared VR filter, pill, chip, rail-item, and inline-search primitives (>= 44dp / 48dp hit targets)
 * reused across `SourceFilterSheet`, `LibraryFilterSheet`, `LibraryScreen`, `SearchScreen`,
 * `DetailScreen`, and `LibraryDetailScreen`.
 */

/**
 * Compact 48dp-tall VR inline search field shared by `GridScreen`, `LibraryScreen`, and
 * `SourceFilterSheet` (`searchable = true`).
 */
@Composable
internal fun InlineCompactSearchBox(
    text: String,
    placeholder: String,
    onTextChange: (String) -> Unit,
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier = modifier
            .height(48.dp)
            .clip(shape)
            .background(Wall.Surface)
            .border(1.dp, Color.White.copy(alpha = 0.14f), shape)
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(WallIcons.Search, null, Modifier.size(22.dp), tint = Wall.Text2)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                singleLine = true,
                textStyle = WallType.Caption.copy(color = Wall.Text, fontSize = 22.sp, lineHeight = 26.sp),
                cursorBrush = SolidColor(Wall.Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmit(text) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyUp &&
                            (ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                        ) {
                            onSubmit(text)
                            true
                        } else {
                            false
                        }
                    },
                decorationBox = { inner ->
                    if (text.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = WallType.Caption.copy(fontSize = 22.sp, lineHeight = 26.sp),
                            color = Wall.Text3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                },
            )
        }
        if (text.isNotEmpty()) {
            val clearSrc = remember { MutableInteractionSource() }
            val clearHovered by rememberRayHover(clearSrc)
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (clearHovered) Wall.FillHi else Color.Transparent)
                    .ray(clearSrc) {
                        onTextChange("")
                        onSubmit("")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(WallIcons.Close, null, Modifier.size(18.dp), tint = Wall.Text2)
            }
        }
    }
}

/** 48dp minimum touch target pill for top filter/sort bars. */
@Composable
internal fun CompactFilterPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    trailing: ImageVector? = null,
    selected: Boolean = false,
) {
    val src = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(src)
    val bg by animateColorAsState(
        when {
            selected && hovered -> Wall.Accent.copy(alpha = 0.28f)
            selected -> Wall.Accent.copy(alpha = 0.18f)
            hovered -> Wall.FillHi
            else -> Wall.Fill
        },
        tween(120),
        label = "pill-bg",
    )
    val border = if (selected) Wall.Accent.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.08f)
    val fg = when {
        selected -> Wall.Accent
        hovered -> Wall.Text
        else -> Wall.Text
    }
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier
            .height(48.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .ray(src, onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp), tint = fg)
        }
        Text(
            text = text,
            style = WallType.Caption.copy(
                fontSize = 22.sp,
                lineHeight = 26.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) {
            Icon(trailing, null, Modifier.size(18.dp), tint = fg)
        }
    }
}

@Composable
internal fun RemovableCriteriaPill(
    label: String,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val src = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(src)
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier = modifier
            .height(44.dp)
            .clip(shape)
            .background(if (hovered) Wall.Accent.copy(alpha = 0.26f) else Wall.Accent.copy(alpha = 0.16f))
            .border(1.dp, Wall.Accent.copy(alpha = 0.45f), shape)
            .ray(src, onRemove)
            .padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = WallType.Caption.copy(fontSize = 21.sp, lineHeight = 25.sp, fontWeight = FontWeight.Medium),
            color = Wall.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(WallIcons.Close, null, Modifier.size(16.dp), tint = Wall.Accent)
    }
}

@Composable
internal fun ActionStripPill(
    label: String,
    icon: ImageVector,
    accent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val src = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(src)
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier = modifier
            .height(44.dp)
            .clip(shape)
            .background(if (hovered) Wall.FillHi else Wall.Surface)
            .border(
                1.dp,
                if (accent) Wall.Accent.copy(alpha = 0.40f) else Color.White.copy(alpha = 0.10f),
                shape,
            )
            .ray(src, onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (accent) Wall.Accent else Wall.Text2)
        Text(
            text = label,
            style = WallType.Caption.copy(fontSize = 21.sp, lineHeight = 25.sp),
            color = if (accent || hovered) Wall.Text else Wall.Text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun FilterRailItem(
    label: String,
    badgeCount: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val src = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(src)
    val bg by animateColorAsState(
        when {
            selected -> Wall.Sel
            hovered -> Wall.SurfaceHi
            else -> Color.Transparent
        },
        tween(120),
        label = "rail-bg",
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(60.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .ray(src, onClick)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            style = WallType.Caption.copy(
                fontSize = 23.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (selected || hovered) Wall.Text else Wall.Text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (badgeCount > 0) {
            Box(
                modifier = Modifier
                    .height(28.dp)
                    .widthIn(min = 28.dp)
                    .clip(CircleShape)
                    .background(Wall.Accent.copy(alpha = 0.22f))
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = badgeCount.toString(),
                    style = WallType.Caption.copy(fontSize = 18.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold),
                    color = Wall.Accent,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun FilterChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    count: Int? = null,
) {
    val src = remember { MutableInteractionSource() }
    val hovered by rememberRayHover(src)
    val bg by animateColorAsState(
        when {
            selected && hovered -> Wall.Accent.copy(alpha = 0.30f)
            selected -> Wall.Accent.copy(alpha = 0.20f)
            hovered -> Wall.SurfaceHi
            else -> Wall.Surface
        },
        tween(110),
        label = "chip-opt-bg",
    )
    val border = if (selected) Wall.Accent.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.08f)
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(bg)
            .border(1.5.dp, border, shape)
            .ray(src, onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = WallType.Caption.copy(
                fontSize = 21.sp,
                lineHeight = 25.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (selected || hovered) Wall.Text else Wall.Text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (count != null) {
            Text(
                text = count.toString(),
                style = WallType.Caption.copy(fontSize = 18.sp, lineHeight = 22.sp),
                color = if (selected) Wall.Accent else Wall.Text3,
                maxLines = 1,
            )
        }
        if (selected) {
            Icon(WallIcons.Check, null, Modifier.size(18.dp), tint = Wall.Accent)
        }
    }
}
