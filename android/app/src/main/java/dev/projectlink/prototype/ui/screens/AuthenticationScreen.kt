package dev.projectlink.prototype.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.projectlink.prototype.state.PrototypeUiState

@Composable
fun AuthenticationScreen(
    state: PrototypeUiState,
    onAccept: (peerId: String, attemptToken: Long?) -> Unit,
    onReject: (peerId: String, attemptToken: Long?) -> Unit,
    onBack: () -> Unit = {},
) {
    val auth = state.pendingAuthentication

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Confirm Connection",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )

        if (auth == null) {
            Text("No pending connection request.")
            OutlinedButton(onClick = onBack) { Text("Back") }
            return
        }

        // Capture the exact identity of the prompt shown to the user so a delayed tap cannot
        // authorize or reject a different authentication attempt.
        val displayedPeerId = auth.peerId
        val displayedAttemptToken = auth.attemptToken

        Text(
            text = if (auth.isIncoming) {
                "Incoming temporary connection request."
            } else {
                "Outgoing temporary connection request."
            },
            style = MaterialTheme.typography.bodyMedium,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Authentication Digits",
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    text = auth.authToken,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 6.sp,
                )
                Text(
                    text = "Compare these digits on BOTH phones before accepting.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Remote Device Name (UNVERIFIED)",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = auth.unverifiedDisplayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Display names can be spoofed. Only trust matching digits shown on your own two devices.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Text(
            text = "Both devices must tap Accept explicitly. This prototype session is temporary and does NOT store permanent device trust.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.localAcceptedAuth) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                text = "You accepted. Waiting for the other phone to accept...",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = { onReject(displayedPeerId, displayedAttemptToken) },
                modifier = Modifier.weight(1f),
            ) {
                Text("Reject")
            }
            Button(
                onClick = { onAccept(displayedPeerId, displayedAttemptToken) },
                enabled = !state.localAcceptedAuth && displayedAttemptToken != null,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (state.localAcceptedAuth) "Accepted" else "Accept")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
    }
}
