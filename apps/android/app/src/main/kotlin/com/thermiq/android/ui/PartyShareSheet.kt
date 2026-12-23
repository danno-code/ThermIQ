package com.thermiq.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.thermiq.android.network.EndpointNormalizer
import com.thermiq.android.ui.theme.ThermIqColors
import com.thermiq.android.util.QrCodeEncoder

/**
 * F9: Generates a scannable ISO/IEC 18004 QR code pointing guests to the read-only Party Board.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PartyShareSheet(
    externalUrl: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var copied by remember { mutableStateOf(false) }

    val shareUrl = remember(externalUrl) {
        val candidates = EndpointNormalizer.normalizeExternalCandidates(externalUrl)
        val base = candidates.firstOrNull() ?: externalUrl.trim().trimEnd('/')
        if (base.contains("?")) "$base&view=party" else "$base/?view=party"
    }
    val qrMatrix = remember(shareUrl) {
        try {
            QrCodeEncoder.encode(shareUrl)
        } catch (_: Exception) {
            null
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ThermIqColors.Surface,
        contentColor = ThermIqColors.TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Party Board QR Share",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "Guests can scan this code to open the live read-only cookout board showing temps and ready times.",
                style = MaterialTheme.typography.bodySmall,
                color = ThermIqColors.TextSecondary,
                modifier = Modifier.fillMaxWidth(),
            )

            if (qrMatrix != null) {
                Box(
                    modifier = Modifier
                        .background(Color.White, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.size(204.dp)) {
                        val quiet = 4
                        val total = qrMatrix.size + quiet * 2
                        val cell = size.width / total.toFloat()
                        drawRect(color = Color.White, size = size)
                        for (r in 0 until qrMatrix.size) {
                            for (c in 0 until qrMatrix.size) {
                                if (qrMatrix.modules[r][c]) {
                                    drawRect(
                                        color = Color(0xFF111827),
                                        topLeft = Offset((c + quiet) * cell, (r + quiet) * cell),
                                        size = Size(cell + 0.5f, cell + 0.5f),
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = "URL is too long to encode as a QR code.",
                    color = ThermIqColors.ErrorText,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Surface(
                color = ThermIqColors.Background,
                border = BorderStroke(1.dp, ThermIqColors.BorderSubtle),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = shareUrl,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = ThermIqColors.TealText,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("ThermIQ Party Board", shareUrl))
                        copied = true
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (copied) "Copied!" else "Copy link")
                }
                Button(
                    onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "ThermIQ Live Cookout Board")
                            putExtra(Intent.EXTRA_TEXT, shareUrl)
                        }
                        context.startActivity(Intent.createChooser(intent, "Share Party Board"))
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Share link")
                }
            }
        }
    }
}
