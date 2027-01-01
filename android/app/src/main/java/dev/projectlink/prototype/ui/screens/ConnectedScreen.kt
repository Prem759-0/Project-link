package dev.projectlink.prototype.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.projectlink.prototype.state.PrototypeUiState

@Composable
fun ConnectedScreen(
    state: PrototypeUiState,
    onSendPing: () -> Unit,
    onDisconnect: () -> Unit,
    onDisconnectAmbiguousEndpoint: (String) -> Unit = {},
) {
    val peer = state.connectedPeer

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Connected Session",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "ACTIVE TEMPORARY SESSION",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Text(
                    text = peer?.unverifiedDisplayName ?: "No active peer",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Session only — not saved as a trusted device.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Text(
            text = "Status: ${state.statusMessage}",
            style = MaterialTheme.typography.bodyMedium,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Last Received PONG",
                    style = MaterialTheme.typography.labelLarge,
                )
                val pongText = state.lastPongSequence?.let { seq ->
                    val rttText = state.lastPongRoundTripMs?.let { " (RTT: $it ms)" } ?: ""
                    "PONG #$seq$rttText"
                } ?: "No PONG received yet."
                Text(
                    text = pongText,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        state.errorMessage?.let { error ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ),
            ) {
                Text(
                    text = error,
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }

        if (state.ambiguousPeerIds.isNotEmpty()) {
            AmbiguousEndpointsCard(
                ambiguousPeerIds = state.ambiguousPeerIds,
                onDisconnectAmbiguousEndpoint = onDisconnectAmbiguousEndpoint,
            )
        }

        Button(
            onClick = onSendPing,
            enabled = peer != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Send PING")
        }

        Text(
            text = "Session Log",
            style = MaterialTheme.typography.labelLarge,
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(state.sessionLog.reversed()) { entry ->
                Text(
                    text = entry.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }

        OutlinedButton(
            onClick = onDisconnect,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Disconnect")
        }
    }
}
