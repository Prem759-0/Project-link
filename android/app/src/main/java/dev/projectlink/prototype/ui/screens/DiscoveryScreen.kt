package dev.projectlink.prototype.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.projectlink.prototype.state.PrototypeUiState
import dev.projectlink.prototype.transport.DiscoveredPeer

@Composable
fun DiscoveryScreen(
    state: PrototypeUiState,
    onConnectToPeer: (DiscoveredPeer) -> Unit,
    onStopDiscovery: () -> Unit,
    onDisconnectAmbiguousEndpoint: (String) -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Device Discovery",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Nearby devices using the Project LINK prototype service ID. Names shown are unverified temporary labels.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.isDiscovering) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Text(
            text = state.statusMessage,
            style = MaterialTheme.typography.bodyMedium,
        )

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

        if (state.discoveredPeers.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No nearby devices found yet. Make sure the second phone tapped Start Advertising with internet off or on.",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.discoveredPeers, key = { it.id }) { peer ->
                    val isRequesting = state.requestingPeerId == peer.id
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = if (isRequesting) {
                                        "Requesting connection..."
                                    } else {
                                        "Unverified nearby device"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Button(
                                onClick = { onConnectToPeer(peer) },
                                enabled = state.requestingPeerId == null,
                            ) {
                                Text(if (isRequesting) "Pending" else "Connect")
                            }
                        }
                    }
                }
            }
        }

        if (state.discoveredPeers.isEmpty()) {
            Column(modifier = Modifier.weight(1f)) {}
        }

        OutlinedButton(
            onClick = onStopDiscovery,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Stop Discovery")
        }
    }
}
