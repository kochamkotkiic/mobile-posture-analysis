package com.postureguard.ui.friends

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.postureguard.ui.components.Gap
import com.postureguard.ui.components.Panel
import com.postureguard.ui.components.SectionLabel
import com.postureguard.ui.components.SmallButton
import com.postureguard.ui.theme.StatusColors
import com.postureguard.ui.theme.White
import com.postureguard.ui.formatTimeOfDay

/**
 * In-app banner for a favorite friend's 10-minute posture alert (push `posture_alert`).
 * Drawn over every screen; stays until the user presses OK (the system notification is shown as well).
 */
@Composable
fun FriendAlertBanner(name: String?, receivedAtMillis: Long?, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = name != null,
        modifier = modifier,
        enter = slideInVertically { -it } + fadeIn(),
        exit = slideOutVertically { -it } + fadeOut(),
    ) {
        Panel(Modifier.widthIn(max = 560.dp), color = StatusColors.Bad, contentColor = White) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionLabel(
                        "Posture alert" + (receivedAtMillis?.let { " · ${formatTimeOfDay(it)}" } ?: ""),
                        color = White.copy(alpha = 0.75f),
                    )
                    Gap(4.dp)
                    Text(
                        "${name.orEmpty()} has been slouching for 10 minutes",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Send a challenge to help them sit up straight.",
                        style = MaterialTheme.typography.bodySmall,
                        color = White.copy(alpha = 0.85f),
                    )
                }
                Spacer(Modifier.width(16.dp))
                SmallButton("OK", onClick = onDismiss)
            }
        }
    }
}
