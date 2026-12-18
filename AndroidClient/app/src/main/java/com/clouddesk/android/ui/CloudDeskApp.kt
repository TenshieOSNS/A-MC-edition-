package com.clouddesk.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.clouddesk.android.core.BitrateChoice
import com.clouddesk.android.core.CloudDeskConfig
import com.clouddesk.android.core.DeviceDto
import com.clouddesk.android.core.FpsChoice
import com.clouddesk.android.core.InputMode
import com.clouddesk.android.core.QualityPreset
import com.clouddesk.android.core.ResolutionChoice
import com.clouddesk.android.files.TransferDirection
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.clouddesk.android.files.TransferItem
import com.clouddesk.android.files.TransferService
import com.clouddesk.android.files.TransferStatus

@Composable
fun CloudDeskApp(vm: AppViewModel) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* transfers still work without it; progress just is not shown */ }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = CdColors.Background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f)) {
                when (state.screen) {
                    Screen.LOGIN -> LoginScreen(vm, state)
                    Screen.DEVICES -> DevicesScreen(vm, state)
                    Screen.VIEWER -> ViewerScreen(vm, state)
                    Screen.FILES -> FilesScreen(vm, state)
                    Screen.SETTINGS -> SettingsScreen(vm, state)
                }
                if (state.busy && state.screen != Screen.LOGIN) {
                    Card(
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        colors = CardDefaults.cardColors(containerColor = CdColors.Card),
                        shape = RoundedCornerShape(CdRadius.Card),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            CircularProgressIndicator(color = CdColors.Accent)
                            Spacer(Modifier.height(12.dp))
                            Text(state.busyText.ifBlank { "Working…" })
                            if (state.pendingHostName != null) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Approve the request on the computer. It expires if nobody answers.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CdColors.TextMuted,
                                )
                                TextButton(onClick = { vm.cancelPending() }) { Text("Cancel") }
                            }
                        }
                    }
                }
            }
            val banner = state.error ?: state.info
            if (banner != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (state.error != null) CdColors.Card else CdColors.Surface)
                        .border(
                            1.dp,
                            if (state.error != null) CdColors.Danger else CdColors.Border,
                        )
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        banner,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (state.error != null) CdColors.Danger else CdColors.TextPrimary,
                    )
                    TextButton(onClick = { vm.clearMessages() }) { Text("Dismiss") }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- login

/**
 * Same-account sign-in (StarDesk-style): email + password is the whole primary
 * flow — phone and PC sign in to the built-in default server
 * ([CloudDeskConfig.DEFAULT_SERVER_URL]) and the PC appears automatically.
 * Pairing QR/code and the server address (Advanced) are secondary, collapsed
 * options for the old pairing flow / self-hosting / LAN test servers.
 */
@Composable
private fun LoginScreen(vm: AppViewModel, state: UiState) {
    var server by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var createAccount by remember { mutableStateOf(false) }
    var pairingCode by remember { mutableStateOf("") }
    var showPairing by remember { mutableStateOf(false) }
    // A previously saved custom server stays visible; the default stays hidden.
    var showAdvanced by remember { mutableStateOf(!CloudDeskConfig.isDefaultServer(state.serverUrl)) }
    val qrScanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val scanned = result.contents
        if (!scanned.isNullOrBlank()) {
            pairingCode = scanned
            vm.loginWithPairingCode(scanned)
        }
    }
    state.publicHttpWarning?.let { warning ->
        AlertDialog(
            onDismissRequest = { vm.dismissPublicHttp() },
            title = { Text("Unencrypted connection") },
            text = {
                Text(
                    "This server address uses plain http:// over the internet, so the sign-in " +
                        "and session are NOT encrypted. Only continue if this is your own " +
                        "cloud PC and you opened its port yourself. The PC still has to " +
                        "approve every connection. Safer: https or a tunnel.\n\n" +
                        warning.serverInput,
                )
            },
            confirmButton = {
                Button(onClick = { vm.confirmPublicHttp() }) { Text("I understand, connect") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissPublicHttp() }) { Text("Cancel") }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("CloudDesk", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Sign in with the same account as CloudDesk Host on your PC. " +
                "Your computer appears here automatically — no server address, no pairing code.",
            color = CdColors.TextMuted,
        )
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text("Email") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        if (createAccount) {
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("Display name (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(20.dp))
        Button(
            // Blank/custom server is resolved in the ViewModel (blank = default).
            onClick = { vm.login(server, email, password, createAccount, displayName) },
            enabled = !state.busy && email.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(CdRadius.Control),
        ) {
            Text(if (createAccount) "Create account" else "Sign in")
        }
        if (state.busy) {
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = CdColors.Accent)
            Text(state.busyText, style = MaterialTheme.typography.bodySmall, color = CdColors.TextMuted)
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { createAccount = !createAccount }) {
                Text(if (createAccount) "I already have an account" else "Create an account")
            }
            TextButton(
                onClick = { vm.forgotPassword(server, email) },
                enabled = email.isNotBlank(),
            ) { Text("Forgot password") }
        }
        if (state.queuedShareCount > 0) {
            Spacer(Modifier.height(12.dp))
            Text(
                "${state.queuedShareCount} shared file(s) are queued. Sign in and connect to a computer to send them.",
                color = CdColors.Warning,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ------------------------------------------------ secondary options
        Spacer(Modifier.height(20.dp))
        TextButton(onClick = { showPairing = !showPairing }) {
            Text(if (showPairing) "Hide pairing" else "Pair with your PC instead (QR / code)")
        }
        if (showPairing) {
            Text(
                "Open CloudDesk Host on your PC: it shows a pairing code and QR. " +
                    "Scan it, or paste the code here. The code is secret, do not share it.",
                color = CdColors.TextMuted,
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = pairingCode,
                onValueChange = { pairingCode = it },
                label = { Text("Pairing code (CD1.…)") },
                singleLine = false,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { vm.loginWithPairingCode(pairingCode) },
                    enabled = !state.busy && pairingCode.isNotBlank(),
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("Connect with code") }
                OutlinedButton(
                    onClick = {
                        qrScanner.launch(
                            ScanOptions()
                                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("Scan the CloudDesk QR on your PC")
                                .setBeepEnabled(false)
                                .setOrientationLocked(false),
                        )
                    },
                    enabled = !state.busy,
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("Scan QR") }
            }
        }
        TextButton(onClick = { showAdvanced = !showAdvanced }) {
            Text(if (showAdvanced) "Hide advanced" else "Advanced: server address")
        }
        if (showAdvanced) {
            Text(
                "Leave this on the default CloudDesk server unless you self-host " +
                    "or run a same-Wi-Fi test server. Clearing it also uses the default.",
                color = CdColors.TextMuted,
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("Server address") },
                placeholder = { Text(CloudDeskConfig.DEFAULT_SERVER_URL) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = { server = CloudDeskConfig.DEFAULT_SERVER_URL }) {
                Text("Use default server")
            }
        }
    }
}

// ---------------------------------------------------------------------- devices

@Composable
private fun DevicesScreen(vm: AppViewModel, state: UiState) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Your computers", style = MaterialTheme.typography.titleLarge)
                Text(state.userEmail, style = MaterialTheme.typography.bodySmall, color = CdColors.TextMuted)
            }
            TextButton(onClick = { vm.refreshDevices() }) { Text("Refresh") }
            TextButton(onClick = { vm.go(Screen.SETTINGS) }) { Text("Settings") }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            when (state.signalingState.name) {
                "CONNECTED" -> "Connected to server"
                "CONNECTING" -> "Connecting to server…"
                "REPLACED" -> "Replaced by another connection"
                "AUTH_FAILED" -> "Sign-in problem"
                else -> "Not connected to server"
            },
            style = MaterialTheme.typography.bodySmall,
            color = CdColors.TextMuted,
        )
        if (state.queuedShareCount > 0) {
            Spacer(Modifier.height(8.dp))
            Text(
                "${state.queuedShareCount} shared file(s) queued — connect to a computer to send them.",
                color = CdColors.Warning,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.height(12.dp))
        if (state.hosts.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CdColors.Card),
                shape = RoundedCornerShape(CdRadius.Card),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text("No computers yet", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Install CloudDesk Host on your Windows PC and sign in there with the same " +
                            "account. It will appear here.",
                        color = CdColors.TextMuted,
                    )
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(state.hosts, key = { it.id }) { host ->
                    HostCard(vm, state, host)
                }
            }
        }
    }
}

@Composable
private fun HostCard(vm: AppViewModel, state: UiState, host: DeviceDto) {
    var showWake by remember(host.id) { mutableStateOf(false) }
    var mac by remember(host.id) { mutableStateOf(vm.wolMac(host.id)) }
    Card(
        colors = CardDefaults.cardColors(containerColor = CdColors.Card),
        shape = RoundedCornerShape(CdRadius.Card),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (host.online) CdColors.Online else CdColors.Offline),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(host.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        listOf(host.platform, host.osVersion, if (host.online) "Online" else "Offline")
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = CdColors.TextMuted,
                    )
                }
            }
            host.policy?.let { policy ->
                Spacer(Modifier.height(6.dp))
                Text(
                    "Approval: ${policy.approvalMode.replace('_', ' ')}" +
                        " · Files: ${if (policy.fileTransferEnabled) "on" else "off"}" +
                        " · Clipboard: ${if (policy.clipboardEnabled) "on" else "off"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CdColors.TextMuted,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { vm.connect(host) },
                    enabled = host.online && !state.busy && !state.inSession,
                    shape = RoundedCornerShape(CdRadius.Control),
                    modifier = Modifier.weight(1f),
                ) { Text("Connect", maxLines = 1, softWrap = false) }
                OutlinedButton(
                    onClick = { vm.connect(host, filesOnly = true) },
                    enabled = host.online && !state.busy && !state.inSession,
                    shape = RoundedCornerShape(CdRadius.Control),
                    modifier = Modifier.weight(1f),
                ) { Text("Files only", maxLines = 1, softWrap = false) }
                OutlinedButton(
                    onClick = { showWake = !showWake },
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("Wake", maxLines = 1, softWrap = false) }
            }
            if (showWake) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "Wake-on-LAN: enter the PC network adapter's MAC address. This only works " +
                        "when the phone is on the same Wi-Fi/LAN as the PC and Wake-on-LAN is " +
                        "enabled on the PC — it cannot wake a PC over the internet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = CdColors.TextMuted,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = mac,
                        onValueChange = { mac = it },
                        label = { Text("MAC address") },
                        placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { vm.wake(host, mac) },
                        enabled = mac.isNotBlank(),
                        shape = RoundedCornerShape(CdRadius.Control),
                    ) { Text("Send wake") }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- files

@Composable
private fun FilesScreen(vm: AppViewModel, state: UiState) {
    val transfers by vm.transfers.collectAsState()
    val mediaPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris: List<Uri> -> vm.uploadUris(uris) }
    val docPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> -> vm.uploadUris(uris) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Files", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (state.inSession && !state.filesOnlySession) {
                TextButton(onClick = { vm.go(Screen.VIEWER) }) { Text("Viewer") }
            }
            TextButton(onClick = { vm.go(Screen.DEVICES) }) { Text("Computers") }
        }
        if (!state.inSession) {
            Spacer(Modifier.height(12.dp))
            Text(
                "Connect to a computer first (Connect, or Files only for a session without video). " +
                    "Shared files stay queued until then.",
                color = CdColors.TextMuted,
            )
            if (state.queuedShareCount > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${state.queuedShareCount} file(s) queued to send.",
                    color = CdColors.Warning,
                )
            }
        } else {
            Text(
                "On ${state.connectedHostName}" +
                    if (state.filesOnlySession) " (files-only session, video paused)" else "",
                style = MaterialTheme.typography.bodySmall,
                color = CdColors.TextMuted,
            )
            state.filesAvailable?.let { available ->
                Spacer(Modifier.height(10.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = CdColors.CardHover),
                    shape = RoundedCornerShape(CdRadius.Card),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "Your computer sent ${available.count} file(s)" +
                                if (available.bytes > 0) " (${TransferService.formatBytes(available.bytes)})" else "",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (available.names.isNotEmpty()) {
                            Text(
                                available.names.take(5).joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = CdColors.TextMuted,
                            )
                        }
                        Row {
                            Button(onClick = { vm.downloadAvailable() }) { Text("Download") }
                            TextButton(onClick = { vm.dismissFilesAvailable() }) { Text("Later") }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        mediaPicker.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageAndVideo,
                            ),
                        )
                    },
                    enabled = state.permissions.files,
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("Send photos/videos") }
                OutlinedButton(
                    onClick = { docPicker.launch(arrayOf("*/*")) },
                    enabled = state.permissions.files,
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("Send files") }
                OutlinedButton(
                    onClick = { vm.loadFiles("transfers/To phone") },
                    enabled = state.permissions.files,
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("From PC") }
            }
            if (!state.permissions.files) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "File transfer is not permitted in this session.",
                    color = CdColors.Warning,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.filesPath != null) {
                    TextButton(onClick = { vm.filesUp() }) { Text("Up") }
                }
                Text(
                    state.filesPath ?: "Shared folders",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.loadFiles(state.filesPath) }) { Text("Refresh") }
            }
            if (state.filesTruncated) {
                Text(
                    "Showing the first entries only (folder is very large).",
                    style = MaterialTheme.typography.bodySmall,
                    color = CdColors.Warning,
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.filesPath == null) {
                        items(state.filesRoots, key = { it.id }) { root ->
                            FileRow(
                                title = root.name,
                                subtitle = root.id,
                                actionLabel = "Open",
                                onClick = { vm.loadFiles(root.id) },
                            )
                        }
                    } else {
                        items(state.filesEntries, key = { it.name }) { entry ->
                            FileRow(
                                title = (if (entry.dir) "📁 " else "") + entry.name,
                                subtitle = if (entry.dir) "Folder" else TransferService.formatBytes(entry.size),
                                actionLabel = if (entry.dir) "Open" else "Download",
                                onClick = {
                                    if (entry.dir) vm.openEntry(entry) else vm.downloadEntry(entry)
                                },
                            )
                        }
                    }
                }
            }
        }
        if (transfers.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Transfers", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.clearFinishedTransfers() }) { Text("Clear finished") }
            }
            LazyColumn(
                modifier = Modifier.height(180.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(transfers, key = { it.id }) { item ->
                    TransferRow(item) { vm.cancelTransfer(item.id) }
                }
            }
        }
    }
}

@Composable
private fun FileRow(title: String, subtitle: String, actionLabel: String, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CdColors.Card),
        shape = RoundedCornerShape(CdRadius.Control),
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, maxLines = 1)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = CdColors.TextMuted)
            }
            Text(actionLabel, color = CdColors.Accent, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun TransferRow(item: TransferItem, onCancel: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CdColors.Card),
        shape = RoundedCornerShape(CdRadius.Control),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    (if (item.direction == TransferDirection.UPLOAD) "↑ " else "↓ ") + item.name,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                if (item.status == TransferStatus.RUNNING) {
                    TextButton(onClick = onCancel) { Text("Cancel") }
                }
            }
            if (item.status == TransferStatus.RUNNING) {
                LinearProgressIndicator(
                    progress = { item.fraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = CdColors.Accent,
                )
            }
            Text(
                when (item.status) {
                    TransferStatus.RUNNING ->
                        "${TransferService.formatBytes(item.bytesDone)} of " +
                            TransferService.formatBytes(item.totalBytes)
                    TransferStatus.COMPLETED ->
                        "Done" + (item.savedTo?.let { " · $it" } ?: "")
                    TransferStatus.FAILED -> item.error ?: "Failed"
                    TransferStatus.CANCELLED -> "Cancelled"
                },
                style = MaterialTheme.typography.bodySmall,
                color = when (item.status) {
                    TransferStatus.FAILED -> CdColors.Danger
                    TransferStatus.COMPLETED -> CdColors.Success
                    else -> CdColors.TextMuted
                },
            )
        }
    }
}

// ---------------------------------------------------------------------- settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(vm: AppViewModel, state: UiState) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.go(Screen.DEVICES) }) { Text("Computers") }
        }
        Spacer(Modifier.height(12.dp))
        Text("Account", style = MaterialTheme.typography.titleMedium)
        Text(state.userEmail, color = CdColors.TextMuted)
        Text("Server: ${state.serverUrl}", color = CdColors.TextMuted, style = MaterialTheme.typography.bodySmall)
        Text(
            "Sign out to change the server address.",
            color = CdColors.TextMuted,
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(20.dp))
        Text("Touch input", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            InputMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.inputMode == mode,
                    onClick = { vm.setInputMode(mode) },
                    label = { Text(mode.label) },
                )
            }
        }
        Text(state.inputMode.hint, style = MaterialTheme.typography.bodySmall, color = CdColors.TextMuted)
        Spacer(Modifier.height(20.dp))
        Text("Default stream quality", style = MaterialTheme.typography.titleMedium)
        Text(
            "Resolution, frame rate and bitrate are separate choices. They are requests: " +
                "the computer lowers them if it cannot keep up, and the viewer shows measured values.",
            style = MaterialTheme.typography.bodySmall,
            color = CdColors.TextMuted,
        )
        Spacer(Modifier.height(8.dp))
        QualityPickersUi(
            resolution = state.resolution,
            fps = state.fps,
            bitrate = state.bitrate,
            adaptive = state.adaptive,
            onChange = { res, fps, bitrate, adaptive ->
                vm.applyQualityPickers(res, fps, bitrate, adaptive)
            },
            onPreset = { vm.applyPreset(it) },
        )
        Spacer(Modifier.height(24.dp))
        OutlinedButton(
            onClick = { vm.logout() },
            shape = RoundedCornerShape(CdRadius.Control),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Sign out") }
        Spacer(Modifier.height(16.dp))
        Text(
            "Honest limits: no audio in this version; the Windows lock screen, UAC prompts and " +
                "Ctrl+Alt+Del cannot be controlled; connections across different networks need a " +
                "TURN relay on your server, which uses its bandwidth.",
            style = MaterialTheme.typography.bodySmall,
            color = CdColors.TextMuted,
        )
    }
}

/** Separate resolution / FPS / bitrate pickers plus one-tap presets. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun QualityPickersUi(
    resolution: ResolutionChoice,
    fps: FpsChoice,
    bitrate: BitrateChoice,
    adaptive: Boolean,
    onChange: (ResolutionChoice, FpsChoice, BitrateChoice, Boolean) -> Unit,
    onPreset: (QualityPreset) -> Unit,
) {
    Text("Resolution", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ResolutionChoice.entries.forEach { choice ->
            FilterChip(
                selected = resolution == choice,
                onClick = { onChange(choice, fps, bitrate, adaptive) },
                label = { Text(choice.label) },
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    Text("Frame rate", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FpsChoice.entries.forEach { choice ->
            FilterChip(
                selected = fps == choice,
                onClick = { onChange(resolution, choice, bitrate, adaptive) },
                label = { Text("${choice.fps} fps") },
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    Text("Bitrate", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BitrateChoice.entries.forEach { choice ->
            FilterChip(
                selected = bitrate == choice,
                onClick = { onChange(resolution, fps, choice, adaptive) },
                label = { Text(choice.label) },
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Adaptive quality", style = MaterialTheme.typography.labelLarge)
            Text(
                "Let the computer lower quality when the connection struggles.",
                style = MaterialTheme.typography.bodySmall,
                color = CdColors.TextMuted,
            )
        }
        Switch(
            checked = adaptive,
            onCheckedChange = { onChange(resolution, fps, bitrate, it) },
        )
    }
    Spacer(Modifier.height(14.dp))
    Text("Presets", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        QualityPreset.entries.filter { it != QualityPreset.CUSTOM }.forEach { preset ->
            FilterChip(
                selected = false,
                onClick = { onPreset(preset) },
                label = { Text(preset.label) },
            )
        }
    }
}
