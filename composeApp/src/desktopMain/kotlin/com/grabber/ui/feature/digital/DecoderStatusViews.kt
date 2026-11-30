package com.grabber.ui.feature.digital

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grabber.model.digital.DecoderMetrics
import com.grabber.model.digital.DecoderState
import com.grabber.model.digital.FskScope
import com.grabber.ui.designsystem.ControlSize
import com.grabber.ui.designsystem.DisplayColors
import com.grabber.ui.designsystem.GrabberColors
import com.grabber.ui.designsystem.StatusBadge
import com.grabber.ui.designsystem.AppTooltip

/** Stato del decoder in forma di chip colorato. */
@Composable
internal fun DecoderStatusChip(state: DecoderState) {
    val (text, color) = when (state) {
        DecoderState.Idle -> "Fermo" to GrabberColors.TextSecondary
        is DecoderState.Starting -> "Avvio…" to GrabberColors.Warning
        is DecoderState.Running -> "In ascolto" to GrabberColors.Success
        is DecoderState.Error -> "In attesa" to GrabberColors.Warning
        is DecoderState.Unavailable -> "Non disponibile" to GrabberColors.Error
    }
    StatusBadge(text = text, color = color, size = ControlSize.Compact)
}

/** Indicatori del decoder attivo: velocità CW, livello, scope mark/space e errori dei decoder locali, stato testuale. */
@Composable
internal fun DecoderIndicators(metrics: DecoderMetrics, visible: Boolean) {
    if (!visible) return
    val hasAny = metrics.wpm != null || metrics.level != null || metrics.errorPercent != null ||
        metrics.synchronized != null || !metrics.status.isNullOrBlank() || metrics.scope != null
    if (!hasAny) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        metrics.wpm?.let { Indicator("WPM", "$it") }
        metrics.level?.let { level ->
            Text("Livello", fontSize = 10.sp, color = GrabberColors.TextSecondary)
            LevelBar(level)
        }
        metrics.scope?.let { FskScopeView(it) }
        metrics.synchronized?.let { sync ->
            StatusBadge(if (sync) "Sincronizzato" else "Ricerca sincronismo", if (sync) GrabberColors.Success else GrabberColors.Warning, size = ControlSize.Compact)
        }
        metrics.errorPercent?.let { Indicator("Errori", "$it%") }
        metrics.status?.takeIf { it.isNotBlank() }?.let {
            Text(it, fontSize = 10.sp, color = GrabberColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Indicator(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 10.sp, color = GrabberColors.TextSecondary)
        Text(value, fontSize = 11.sp, color = GrabberColors.TextPrimary)
    }
}

@Composable
private fun LevelBar(level: Float) {
    val clamped = level.coerceIn(0f, 1f)
    val color = when {
        clamped < 0.15f -> GrabberColors.TextDisabled
        clamped < 0.4f -> GrabberColors.Warning
        else -> GrabberColors.Success
    }
    Box(
        modifier = Modifier.width(80.dp).height(8.dp).clip(RoundedCornerShape(2.dp)).background(GrabberColors.SurfaceVariant)
    ) {
        Box(modifier = Modifier.fillMaxHeight().fillMaxWidth(clamped).background(color))
    }
}

/**
 * Scope mark/space semplificato (display strumentale, scuro in ogni tema): a sinistra la traccia del
 * discriminatore (in alto mark, in basso space), a destra le barre di livello dei toni M e S.
 */
@Composable
private fun FskScopeView(scope: FskScope) {
    val background = DisplayColors.SpectrumBackground
    val grid = DisplayColors.SpectrumGrid
    val traceColor = DisplayColors.LcdPrimary
    val markColor = DisplayColors.Success
    val spaceColor = DisplayColors.Warning
    val tooltip = "Scope mark/space: con un buon segnale la traccia è un'onda quadra tra mark (in alto) e " +
        "space (in basso) e le barre M e S sono entrambe alte; con il solo rumore la traccia resta confusa vicino al centro."
    AppTooltip(text = tooltip) {
        Canvas(modifier = Modifier.width(132.dp).height(24.dp).clip(RoundedCornerShape(2.dp))) {
            drawRect(background)
            val barWidth = 5.dp.toPx()
            val gap = 2.dp.toPx()
            val traceWidth = size.width - 2 * barWidth - 3 * gap
            val midY = size.height / 2
            drawLine(grid, Offset(0f, midY), Offset(traceWidth, midY), strokeWidth = 1f)
            val points = scope.trace
            if (points.size >= 2) {
                val step = traceWidth / (FskScope.MAX_POINTS - 1)
                // Allineata a destra: i punti più recenti sono sempre sul bordo destro della traccia.
                val startX = traceWidth - (points.size - 1) * step
                val amplitude = size.height / 2 - 2f
                val path = Path()
                points.forEachIndexed { i, v ->
                    val x = startX + i * step
                    val y = midY - v.coerceIn(-1f, 1f) * amplitude
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, traceColor, style = Stroke(width = 1.2f))
            }
            val markX = traceWidth + gap
            val spaceX = markX + barWidth + gap
            drawRect(grid, Offset(markX, 0f), Size(barWidth, size.height))
            drawRect(grid, Offset(spaceX, 0f), Size(barWidth, size.height))
            val markHeight = size.height * scope.markLevel.coerceIn(0f, 1f)
            val spaceHeight = size.height * scope.spaceLevel.coerceIn(0f, 1f)
            drawRect(markColor, Offset(markX, size.height - markHeight), Size(barWidth, markHeight))
            drawRect(spaceColor, Offset(spaceX, size.height - spaceHeight), Size(barWidth, spaceHeight))
        }
    }
}
