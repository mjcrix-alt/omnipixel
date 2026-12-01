package com.omnipixel.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// ---------------------------------------------------------------- colours and shapes

/** Iconify-style list rows: the surface lightly tinted with the wallpaper's primary colour. */
@Composable
internal fun rowColor(): Color {
    val cs = MaterialTheme.colorScheme
    return cs.primary.copy(alpha = 0.09f).compositeOver(cs.surfaceContainerLow)
}

/** Scalloped "cookie" blob behind tile icons. */
internal val CookieShape: Shape = GenericShape { size, _ ->
    val cx = size.width / 2f; val cy = size.height / 2f; val r = minOf(cx, cy)
    val n = 120
    for (i in 0..n) {
        val a = 2 * PI * i / n
        val rr = r * (0.9f + 0.1f * cos(8 * a).toFloat())
        val x = cx + rr * cos(a).toFloat(); val y = cy + rr * sin(a).toFloat()
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

/** Corners of a row inside a group: big outside, small between rows. */
internal fun groupShape(index: Int, count: Int, big: Dp = 24.dp, small: Dp = 6.dp): Shape = when {
    count == 1 -> RoundedCornerShape(big)
    index == 0 -> RoundedCornerShape(topStart = big, topEnd = big, bottomStart = small, bottomEnd = small)
    index == count - 1 -> RoundedCornerShape(topStart = small, topEnd = small, bottomStart = big, bottomEnd = big)
    else -> RoundedCornerShape(small)
}

// ---------------------------------------------------------------- rows

@Composable
internal fun SectionHeader(title: String, icon: ImageVector?) {
    Row(Modifier.padding(start = 12.dp, top = 22.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        icon?.let { Icon(it, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(10.dp)) }
        Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.primary)
    }
}

/** One block of a grouped list (shape from [groupShape]). */
@Composable
internal fun RowBlock(shape: Shape, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxWidth().clip(shape).background(rowColor())
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    ) { content() }
}

@Composable
internal fun Group(count: Int, block: @Composable (index: Int, shape: Shape) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 0 until count) block(i, groupShape(i, count))
    }
}

/** Icon + title + grey subtitle, optional trailing content (Iconify's list row). */
@Composable
internal fun ListRow(
    title: String,
    subtitle: String?,
    icon: ImageVector? = null,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        icon?.let {
            Icon(it, null, tint = iconTint, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(18.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Normal), color = MaterialTheme.colorScheme.onSurface)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        trailing?.let { Spacer(Modifier.width(12.dp)); it() }
    }
}

@Composable
internal fun OmniSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    Switch(
        checked = checked, onCheckedChange = onChange,
        thumbContent = if (checked) { { Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) } } else null,
    )
}

/** Small outlined "Default" chip: resets a slider (filled while at the default). */
@Composable
internal fun DefaultChip(atDefault: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier.clip(CircleShape)
            .background(if (atDefault) cs.secondaryContainer else Color.Transparent)
            .then(if (atDefault) Modifier else Modifier.clickable(onClick = onClick))
            .border(1.dp, cs.outlineVariant, CircleShape)
            .padding(horizontal = 10.dp, vertical = 3.dp)
    ) { Text("Default", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant) }
}


@Composable
internal fun SliderBlock(item: SliderItem, env: Env) {
    var v by remember(item.get(env.cfg)) { mutableFloatStateOf(item.get(env.cfg)) }
    fun snap(x: Float) = ((x / item.step).roundToInt() * item.step).coerceIn(item.range.start, item.range.endInclusive)
    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Normal))
                Text("${(v * 10).roundToInt() / 10f} ${item.unit}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DefaultChip(atDefault = v == item.default) {
                v = item.default
                if (item.live) env.setDraft(null)
                env.update(item.set(env.cfg, v))
            }
        }
        val steps = ((item.range.endInclusive - item.range.start) / item.step).roundToInt() - 1
        Slider(
            value = v,
            onValueChange = { v = snap(it); if (item.live) env.setDraft(item.set(env.cfg, v)) },
            onValueChangeFinished = { if (item.live) env.setDraft(null); env.update(item.set(env.cfg, v)) },
            valueRange = item.range,
            steps = if (steps in 1..12) steps else 0,
            colors = SliderDefaults.colors(inactiveTickColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
        )
    }
}

/** PLE's segmented pills (Off / Frosted glass / Liquid glass); wraps onto more lines when long. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChoiceBlock(item: ChoiceItem, env: Env) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
        Text(item.title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Normal))
        item.subtitle(env.cfg)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) }
        FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val sel = item.get(env.cfg)
            item.options.forEach { (label, value) ->
                val on = value == sel
                Box(
                    Modifier.clip(CircleShape).background(if (on) cs.primary else cs.primary.copy(alpha = 0.12f))
                        .clickable { env.update(item.set(env.cfg, value)) }
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                ) { Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) cs.onPrimary else cs.onSurface) }
            }
        }
    }
}

@Composable
internal fun PreviewButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(Icons.Rounded.Visibility, "Preview", tint = MaterialTheme.colorScheme.primary) }
}

@Composable
internal fun HelpBlock(text: String) {
    RowBlock(RoundedCornerShape(24.dp)) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(18.dp))
    }
}

@Composable
internal fun ActivitiesBlock(env: Env) {
    val cfg = env.cfg
    Text("Stay in the island while happening. Arrows set priority.", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp, bottom = 10.dp))
    Group(cfg.priority.size) { i, shape ->
        val kind = cfg.priority[i]
        RowBlock(shape) {
            ListRow(kind.label, kind.description, trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = i > 0, onClick = { env.update(cfg.copy(priority = cfg.priority.swapAt(i, i - 1))) }) {
                        Icon(Icons.Rounded.KeyboardArrowUp, "Higher priority")
                    }
                    IconButton(enabled = i < cfg.priority.lastIndex, onClick = { env.update(cfg.copy(priority = cfg.priority.swapAt(i, i + 1))) }) {
                        Icon(Icons.Rounded.KeyboardArrowDown, "Lower priority")
                    }
                    OmniSwitch(kind in cfg.activities) { on -> env.update(cfg.copy(activities = if (on) cfg.activities + kind else cfg.activities - kind)) }
                }
            })
        }
    }
}

private fun <T> List<T>.swapAt(a: Int, b: Int) = toMutableList().also { val t = it[a]; it[a] = it[b]; it[b] = t }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FitPreviewButtons(env: Env) {
    val cs = MaterialTheme.colorScheme
    RowBlock(RoundedCornerShape(24.dp)) {
        FlowRow(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOfNotNull("Charging" to "charging", if (env.cfg.oppo) "Fast" to "charging-fast" else null, "Live activity" to "activity", "Clear" to "clear")
                .forEach { (label, key) ->
                    Box(Modifier.clip(CircleShape).background(if (key == "clear") cs.primary.copy(alpha = 0.12f) else cs.primary)
                        .clickable { env.onPreview(key) }.padding(horizontal = 18.dp, vertical = 10.dp)) {
                        Text(label, style = MaterialTheme.typography.labelLarge, color = if (key == "clear") cs.onSurface else cs.onPrimary)
                    }
                }
        }
    }
}

@Composable
internal fun FontBlock(env: Env) {
    val font = env.font
    val on = font?.wanted == true
    Group(1) { _, shape ->
        RowBlock(shape) {
            Column {
                ListRow(
                    "System font: Google Sans Flex",
                    when {
                        font == null -> "Needs root and the OmniPixel root module"
                        on && !font.mounted -> "Applies after a reboot"
                        !on && font.mounted -> "Stock font after a reboot"
                        else -> "Replaces Roboto everywhere. Applies after a reboot"
                    },
                    trailing = { OmniSwitch(on) { if (font != null) env.onFont(it) } },
                )
                font?.autoOff?.let { line ->
                    val parts = line.split(' ', limit = 3)
                    val text = if (parts.size == 3) "Turned off automatically on ${parts[0]} ${parts[1]}: ${parts[2]}. The phone restarted with the stock font."
                    else "Turned off automatically: $line"
                    Row(Modifier.padding(start = 18.dp, end = 18.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    Text("Through the OmniPixel root module; no separate font module needed. If the font ever blocks a boot, it turns itself off and the phone restarts with the stock font.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp))
}

// ---------------------------------------------------------------- tiles (home)

@Composable
internal fun CookieIcon(icon: ImageVector, bg: Color, fg: Color, size: Dp = 48.dp) {
    Box(Modifier.size(size).clip(CookieShape).background(bg), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(size * 0.48f))
    }
}

@Composable
internal fun HeroTile(page: Page, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val bg = cs.primary.copy(alpha = 0.30f).compositeOver(cs.primaryContainer)
    Box(Modifier.fillMaxWidth().height(196.dp).clip(RoundedCornerShape(32.dp)).background(bg).clickable(onClick = onClick)) {
        // A soft wave on the right (PLE's hero decoration).
        Canvas(Modifier.matchParentSize()) {
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(size.width * 0.80f, 0f)
                cubicTo(size.width * 0.66f, size.height * 0.30f, size.width * 0.86f, size.height * 0.55f, size.width * 0.74f, size.height)
                lineTo(size.width, size.height); lineTo(size.width, 0f); close()
            }
            drawPath(path, cs.primary.copy(alpha = 0.22f))
        }
        Column(Modifier.padding(22.dp)) {
            CookieIcon(page.icon, cs.onPrimaryContainer, cs.primaryContainer, 56.dp)
            Spacer(Modifier.weight(1f))
            Text(page.title, style = MaterialTheme.typography.headlineSmall, color = cs.onPrimaryContainer)
            Text(page.subtitle, style = MaterialTheme.typography.bodyMedium, color = cs.onPrimaryContainer.copy(alpha = 0.8f))
        }
    }
}

@Composable
internal fun TallTile(page: Page, modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(modifier.clip(RoundedCornerShape(28.dp)).background(cs.tertiaryContainer).clickable(onClick = onClick)) {
        Column(Modifier.padding(20.dp)) {
            CookieIcon(page.icon, cs.tertiary, cs.onTertiary, 52.dp)
            Spacer(Modifier.weight(1f))
            Text(page.title, style = MaterialTheme.typography.titleLarge, color = cs.onTertiaryContainer)
            Text(page.subtitle, style = MaterialTheme.typography.bodyMedium, color = cs.onTertiaryContainer.copy(alpha = 0.8f))
        }
    }
}

@Composable
internal fun SmallTile(page: Page, modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier.clip(RoundedCornerShape(26.dp)).background(rowColor()).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CookieIcon(page.icon, cs.primary, cs.onPrimary, 38.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(page.title, style = MaterialTheme.typography.titleMedium, color = cs.onSurface, maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, lineHeight = 18.sp)
            Text(page.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun ActionTile(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(24.dp)).background(rowColor()).clickable(onClick = onClick).padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

// ---------------------------------------------------------------- illustrations (detail page tops)

/** A small phone on a soft glow with a picture of the feature: original drawings, no app assets. */
@Composable
internal fun PageIllustration(page: Page, env: Env) {
    if (page.illustration == Illustration.CAMERA_FIT) {
        RowBlock(RoundedCornerShape(28.dp)) {
            IslandPreview(env.draft ?: env.cfg, env.cutout, env.statusBarPx, Modifier.padding(16.dp))
        }
        return
    }
    val cs = MaterialTheme.colorScheme
    val tm = rememberTextMeasurer()
    Canvas(Modifier.fillMaxWidth().height(250.dp)) {
        val pw = size.height * 0.62f * 0.62f * 1.6f
        val ph = size.height * 0.9f
        val left = (size.width - pw) / 2f; val top = size.height * 0.05f
        // glow
        drawCircle(Brush.radialGradient(listOf(cs.primary.copy(alpha = 0.18f), Color.Transparent), Offset(size.width / 2, size.height / 2), size.height * 0.6f),
            size.height * 0.6f, Offset(size.width / 2, size.height / 2))
        // phone body with a wallpaper gradient that fades out at the bottom
        val r = CornerRadius(pw * 0.14f)
        drawRoundRect(Brush.verticalGradient(listOf(cs.tertiary.copy(alpha = 0.85f), cs.primary.copy(alpha = 0.65f), cs.surface.copy(alpha = 0f)), top, top + ph),
            Offset(left, top), Size(pw, ph), r)
        drawRoundRect(cs.onSurface.copy(alpha = 0.85f), Offset(left, top), Size(pw, ph), r, style = Stroke(width = pw * 0.035f))
        val cx = left + pw / 2f
        fun pill(w: Float, h: Float, y: Float, c: Color = Color.Black) = drawRoundRect(c, Offset(cx - w / 2, y), Size(w, h), CornerRadius(h / 2))
        when (page.illustration) {
            Illustration.ISLAND -> {
                pill(pw * 0.46f, pw * 0.11f, top + pw * 0.07f)
                drawCircle(Color.White.copy(alpha = 0.85f), pw * 0.03f, Offset(cx - pw * 0.16f, top + pw * 0.125f))
                pill(pw * 0.08f, pw * 0.03f, top + pw * 0.11f, Color.White.copy(alpha = 0.7f))
                drawRoundRect(Color.White.copy(alpha = 0.35f), Offset(left + pw * 0.1f, top + pw * 0.32f), Size(pw * 0.8f, pw * 0.36f), CornerRadius(pw * 0.08f))
            }
            Illustration.LOCK -> {
                drawCircle(Color.Black, pw * 0.025f, Offset(cx, top + pw * 0.08f))
                val t = tm.measure("12:30", TextStyle(fontSize = (pw * 0.075f).sp, fontWeight = FontWeight.Bold, color = Color.White))
                drawText(t, topLeft = Offset(cx - t.size.width / 2f, top + pw * 0.22f))
                pill(pw * 0.5f, pw * 0.12f, top + ph * 0.78f, Color.White.copy(alpha = 0.45f))
                drawCircle(Color.White.copy(alpha = 0.45f), pw * 0.06f, Offset(left + pw * 0.14f, top + ph * 0.78f + pw * 0.06f))
                drawCircle(Color.White.copy(alpha = 0.45f), pw * 0.06f, Offset(left + pw * 0.86f, top + ph * 0.78f + pw * 0.06f))
            }
            Illustration.ACTIVITIES -> {
                pill(pw * 0.5f, pw * 0.11f, top + pw * 0.07f)
                drawCircle(cs.tertiary, pw * 0.032f, Offset(cx - pw * 0.17f, top + pw * 0.125f))
                listOf(0, 1, 2).forEach { i -> drawRoundRect(Color.White.copy(alpha = 0.5f - i * 0.12f), Offset(left + pw * 0.1f, top + pw * (0.3f + i * 0.2f)), Size(pw * 0.8f, pw * 0.15f), CornerRadius(pw * 0.06f)) }
            }
            Illustration.POPUPS -> {
                pill(pw * 0.62f, pw * 0.14f, top + pw * 0.06f)
                drawCircle(Color(0xFF4CAF50), pw * 0.04f, Offset(cx - pw * 0.22f, top + pw * 0.13f))
                pill(pw * 0.26f, pw * 0.035f, top + pw * 0.115f, Color.White.copy(alpha = 0.8f))
            }
            Illustration.SIGNATURES -> {
                val y0 = top + ph * 0.18f; val h = ph * 0.5f
                drawRoundRect(Brush.linearGradient(listOf(Color(0xFFFFB74D), Color(0xFF1E88E5)), Offset(left, y0), Offset(left + pw, y0 + h)), Offset(left + pw * 0.08f, y0), Size(pw * 0.84f, h), CornerRadius(pw * 0.05f))
                for (k in 1..2) {
                    drawLine(Color.White.copy(alpha = 0.5f), Offset(left + pw * 0.08f + pw * 0.84f * k / 3, y0), Offset(left + pw * 0.08f + pw * 0.84f * k / 3, y0 + h), 2f)
                    drawLine(Color.White.copy(alpha = 0.5f), Offset(left + pw * 0.08f, y0 + h * k / 3), Offset(left + pw * 0.92f, y0 + h * k / 3), 2f)
                }
                drawCircle(Color.White, pw * 0.09f, Offset(cx, top + ph * 0.84f))
            }
            Illustration.APP_MOTION -> {
                drawRoundRect(Color.White.copy(alpha = 0.3f), Offset(cx - pw * 0.2f, top + ph * 0.3f), Size(pw * 0.4f, ph * 0.3f), CornerRadius(pw * 0.06f))
                drawRoundRect(Color.White.copy(alpha = 0.55f), Offset(cx - pw * 0.12f, top + ph * 0.36f), Size(pw * 0.24f, ph * 0.18f), CornerRadius(pw * 0.05f))
                drawCircle(Color.White.copy(alpha = 0.85f), pw * 0.06f, Offset(cx, top + ph * 0.8f))
            }
            Illustration.FONT -> {
                val t = tm.measure("Aa", TextStyle(fontSize = (pw * 0.16f).sp, fontWeight = FontWeight.Medium, color = Color.White))
                drawText(t, topLeft = Offset(cx - t.size.width / 2f, top + ph * 0.24f))
            }
            Illustration.CAMERA_FIT -> Unit
        }
    }
}
