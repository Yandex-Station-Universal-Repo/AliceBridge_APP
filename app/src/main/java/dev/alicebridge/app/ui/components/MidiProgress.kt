package dev.alicebridge.app.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.alicebridge.app.MidiTransfer
import dev.alicebridge.app.ui.theme.AbColors
import java.util.Locale

@Composable
internal fun MidiProgress(transfer: MidiTransfer) {
    val accent = when {
        transfer.confirmed -> AbColors.Green
        transfer.interrupted -> AbColors.Peach
        else -> AbColors.Purple
    }
    val showBytes = transfer.size > 0 && (!transfer.confirmed || transfer.sent == transfer.size)
    val amount = if (showBytes) " · ${transfer.percentage}" else ""
    Text(transfer.title + amount, color = accent, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
    if (showBytes) {
        LinearProgressIndicator(
            progress = { (transfer.sent.toDouble() / transfer.size).coerceIn(0.0, 1.0).toFloat() },
            modifier = Modifier.fillMaxWidth(),
            color = accent,
        )
        Text(
            String.format(
                Locale.forLanguageTag("ru"),
                "Сервер отправил %.2f из %.2f МиБ",
                transfer.sent / 1048576.0,
                transfer.size / 1048576.0,
            ),
            color = AbColors.Muted,
            fontSize = 13.sp,
        )
    }
    Text(transfer.detail, color = AbColors.Muted, lineHeight = 20.sp, fontSize = 14.sp)
}
