package com.thermiq.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.prediction.RadialCrossSection
import com.thermiq.android.ui.theme.ThermIqColors
import kotlin.math.roundToInt

/**
 * F6: Compact 1D radial meat cross-section cutaway visualizing Core + S1..S4 + Ambient nodes.
 */
@Composable
fun ProbeCrossSectionBar(
    section: RadialCrossSection,
    unit: TemperatureUnit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
            .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Thermal cross-section",
                style = MaterialTheme.typography.labelSmall,
                color = ThermIqColors.TextMuted,
            )
            Text(
                text = "~${section.meatDepthMm.roundToInt()} mm depth",
                style = MaterialTheme.typography.labelSmall,
                color = ThermIqColors.TextMuted,
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp),
        ) {
            val padX = 12.dp.toPx()
            val innerW = (size.width - padX * 2f).coerceAtLeast(10f)
            val topY = 4.dp.toPx()
            val boxH = size.height - 8.dp.toPx()
            val centerY = topY + boxH / 2f
            val meatW = (section.boundaryX.toFloat() * innerW).coerceIn(18.dp.toPx(), innerW - 18.dp.toPx())

            // Meat slab cutaway
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color(0xFF6F3632), Color(0xFF8C4839), Color(0xFF4F2A20)),
                    startX = padX,
                    endX = padX + meatW,
                ),
                topLeft = Offset(padX, topY),
                size = Size(meatW, boxH),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            )
            drawRoundRect(
                color = Color(0xFFB67959),
                topLeft = Offset(padX, topY),
                size = Size(meatW, boxH),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                style = Stroke(width = 1.dp.toPx()),
            )

            // Cooker air zone
            drawRoundRect(
                color = Color(0x28FF9B54),
                topLeft = Offset(padX + meatW, topY),
                size = Size(innerW - meatW, boxH),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            )
            drawRoundRect(
                color = Color(0xFF5C4636),
                topLeft = Offset(padX + meatW, topY),
                size = Size(innerW - meatW, boxH),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                style = Stroke(
                    width = 0.8.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
                ),
            )

            // Probe shaft
            drawLine(
                color = Color(0xFFB9C7D6),
                start = Offset(padX + 4.dp.toPx(), centerY),
                end = Offset(padX + innerW - 8.dp.toPx(), centerY),
                strokeWidth = 3.dp.toPx(),
                cap = StrokeCap.Round,
            )
            // Handle cap
            drawRoundRect(
                color = Color(0xFF2E3D4C),
                topLeft = Offset(padX + innerW - 12.dp.toPx(), centerY - 5.dp.toPx()),
                size = Size(12.dp.toPx(), 10.dp.toPx()),
                cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            )

            // Sensor dots
            section.nodes.forEach { node ->
                val cx = padX + node.normalizedX.toFloat() * innerW
                val dotColor = when {
                    node.tempC == null -> Color(0xFF6E8091)
                    !node.inMeat -> Color(0xFFFF9B54)
                    node.tempC >= 80.0 -> Color(0xFFFFBE76)
                    node.tempC >= 60.0 -> Color(0xFF8DE8D6)
                    else -> Color(0xFF67DDC7)
                }
                val radius = if (node.id == "core") 5.dp.toPx() else 3.8.dp.toPx()
                drawCircle(color = ThermIqColors.Background, radius = radius + 1.2.dp.toPx(), center = Offset(cx, centerY))
                drawCircle(color = dotColor, radius = radius, center = Offset(cx, centerY))
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            section.nodes.forEach { node ->
                val tempText = node.tempC?.let {
                    "${celsiusToDisplayValue(it, unit).roundToInt()}°"
                } ?: "—"
                Text(
                    text = "${node.label} $tempText",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (node.inMeat) ThermIqColors.TextSecondary else ThermIqColors.CoreWarm,
                )
            }
        }
    }
}
