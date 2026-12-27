package dev.projectlink.prototype.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import dev.projectlink.prototype.state.PermissionStatus
import dev.projectlink.prototype.state.PrototypeUiState
import dev.projectlink.prototype.transport.TransportAvailability

@Composable
fun HomeScreen(
    state: PrototypeUiState,
    onStartAdvertising: () -> Unit,
    onStopAdvertising: () -> Unit,
    onStartDiscovery: () -> Unit,
    onRequestPermissions: () -> Unit,
    onRefreshAvailability: () -> Unit,
) {
    val isAvailable = state.availability is TransportAvailability.Available

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Project LINK",
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "Nearby Connectivity Prototype — Temporary Session Only",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
        Text(
            text = "This proof-of-concept verifies offline Nearby Connections discovery, mutual digit confirmation, and PING/PONG. It does NOT create permanent device trust.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Temporary Device Name",
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    text = state.localDisplayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Transport: ${state.transportLabel}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (isAvailable) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                }
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Google Play Services & Nearby Availability",
                    style = MaterialTheme.typography.labelLarge,
                )
                when (val availability = state.availability) {
                    is TransportAvailability.Available -> {
                        Text(
                            text = "Available on this device.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is TransportAvailability.Unavailable -> {
                        Text(
                            text = availability.reason,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = availability.resolutionHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        OutlinedButton(onClick = onRefreshAvailability) {
                            Text("Re-check availability")
                        }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (state.permissionStatus is PermissionStatus.Denied) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Permission Status",
                    style = MaterialTheme.typography.labelLarge,
                )
                when (val perm = state.permissionStatus) {
                    PermissionStatus.Unknown -> {
                        Text(
                            text = "Permissions will be requested when you tap Advertise or Discover.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    PermissionStatus.Granted -> {
                        Text(
                            text = "Required nearby permissions granted.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is PermissionStatus.Denied -> {
                        Text(
                            text = perm.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        OutlinedButton(onClick = onRequestPermissions) {
                            Text("Grant Nearby Permissions")
                        }
                    }
                }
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

        Text(
            text = "Status: ${state.statusMessage}",
            style = MaterialTheme.typography.bodyMedium,
        )

        Spacer(modifier = Modifier.height(4.dp))

        if (state.isAdvertising) {
            OutlinedButton(
                onClick = onStopAdvertising,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Stop Advertising")
            }
        } else {
            Button(
                onClick = onStartAdvertising,
                enabled = isAvailable,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Start Advertising")
            }
        }

        Button(
            onClick = onStartDiscovery,
            enabled = isAvailable,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Start Discovery")
        }
    }
}
