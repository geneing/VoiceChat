package com.voicechat.assistant.ui.settings

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voicechat.assistant.cloud.CloudSyncState
import com.voicechat.assistant.cloud.SignedInAccount
import com.voicechat.assistant.core.Formatters
import com.voicechat.assistant.ui.AppViewModel

/**
 * "Back up & sync" in Settings.
 *
 * It shows exactly one of the three build states, plus the account, the device
 * name, the last successful sync and how many changes are waiting. Nothing here
 * initialises Firebase: when the build is not configured, or the Firebase project
 * has no OAuth client for this package, the section explains why and offers no
 * button that would fail.
 */
@Composable
fun CloudSyncSection(viewModel: AppViewModel) {
    val status by viewModel.cloudStatus.collectAsStateWithLifecycle()
    val account by viewModel.cloudAccount.collectAsStateWithLifecycle()
    val deviceName by viewModel.cloudDeviceName.collectAsStateWithLifecycle()
    val lastSyncAt by viewModel.cloudLastSyncAt.collectAsStateWithLifecycle()
    val pending by viewModel.cloudPending.collectAsStateWithLifecycle(initialValue = 0)
    val busy by viewModel.cloudBusy.collectAsStateWithLifecycle()
    val message by viewModel.cloudMessage.collectAsStateWithLifecycle()
    val activity = LocalContext.current as? Activity

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Back up & sync", style = MaterialTheme.typography.titleMedium)
        Text(
            "One Google account, one copy of your chats, memory, tutor progress, prompts " +
                "and settings. Photos and API keys stay on this device.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (status.state) {
                    CloudSyncState.NOT_CONFIGURED,
                    CloudSyncState.SIGN_IN_NOT_REGISTERED,
                    -> {
                        Text(
                            status.message ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "Everything keeps working on this device without an account.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    CloudSyncState.AWAITING_CONFIRMATION -> {
                        Text(
                            status.message ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "You are signed in as a different Google account than this " +
                                "device last used. Nothing is uploaded until you choose.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = viewModel::confirmCloudSeed, enabled = !busy) {
                                Text("Upload and continue")
                            }
                            OutlinedButton(onClick = viewModel::signOutCloud, enabled = !busy) {
                                Text("Sign out")
                            }
                        }
                    }

                    CloudSyncState.SIGNED_OUT -> {
                        Text(
                            "Not signed in. Signing in backs up this device and keeps " +
                                "it in step with your other devices.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = { activity?.let(viewModel::signIn) },
                            enabled = activity != null && !busy,
                        ) { Text("Sign in with Google") }
                    }

                    else -> {
                        SignedInRow(
                            account = account,
                            deviceName = deviceName,
                            lastSyncAt = lastSyncAt,
                            pending = pending,
                            busy = busy,
                            state = status.state,
                            onRenameDevice = viewModel::renameCloudDevice,
                            onSyncNow = viewModel::syncNow,
                            onSignOut = viewModel::signOutCloud,
                        )
                    }
                }

                if (busy) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.padding(2.dp))
                        Text("Syncing…", style = MaterialTheme.typography.labelSmall)
                    }
                }

                message?.let { text ->
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (status.state != CloudSyncState.NOT_CONFIGURED &&
                    status.state != CloudSyncState.SIGN_IN_NOT_REGISTERED
                ) {
                    Text(
                        "Never synced: attachments (photos and documents), the API keys, " +
                            "the transport choice, debug toggles and usage totals. Local " +
                            "data stays on this device when you sign out.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SignedInRow(
    account: SignedInAccount?,
    deviceName: String,
    lastSyncAt: Long,
    pending: Int,
    busy: Boolean,
    state: CloudSyncState,
    onRenameDevice: (String) -> Unit,
    onSyncNow: () -> Unit,
    onSignOut: () -> Unit,
) {
    var editedName by remember(deviceName) { mutableStateOf(deviceName) }

    Text(
        account?.email ?: account?.displayName ?: "Signed in",
        style = MaterialTheme.typography.bodyMedium,
    )
    Text(
        when (state) {
            CloudSyncState.ERROR -> "Last attempt failed."
            CloudSyncState.SYNCING -> "Syncing now…"
            else -> "Signed in and in sync."
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = editedName,
        onValueChange = { editedName = it.take(40) },
        label = { Text("This device's name") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(
            onClick = { if (editedName.trim() != deviceName) onRenameDevice(editedName) },
            enabled = editedName.trim().isNotEmpty() && editedName.trim() != deviceName,
        ) { Text("Save name") }
        OutlinedButton(onClick = onSyncNow, enabled = !busy) { Text("Sync now") }
    }
    Text(
        if (lastSyncAt > 0L) {
            "Last sync ${Formatters.relativeTime(lastSyncAt)}"
        } else {
            "No successful sync yet"
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        if (pending == 0) {
            "No changes waiting to upload"
        } else {
            "$pending change${if (pending == 1) "" else "s"} waiting to upload"
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // A cycle that is running must finish before the queue is discarded.\n    TextButton(onClick = onSignOut, enabled = !busy) { Text("Sign out") }
}
