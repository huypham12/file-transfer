package com.filetransfer.app.presentation.ui.vault

import android.app.Activity
import android.content.Intent
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.filetransfer.app.R
import com.filetransfer.app.core.storage.saf.FileProviderGateway
import com.filetransfer.app.domain.model.*
import com.filetransfer.app.presentation.viewmodel.VaultViewModel
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(viewModel: VaultViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val state by viewModel.ui.collectAsState()
    val status by viewModel.status.collectAsState()
    var password by remember { mutableStateOf("") }
    var currentPassword by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var change by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var pendingDelete by remember { mutableStateOf<VaultFile?>(null) }
    var pendingExport by remember { mutableStateOf<VaultFile?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    var resetText by remember { mutableStateOf("") }
    var moveConfirm by remember { mutableStateOf(false) }
    var exportTarget by remember { mutableStateOf<VaultFile?>(null) }
    var exportUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) exportUri = uri else exportTarget = null
    }
    // The system picker backgrounds the app and locks keys. Resume after unlocking.
    LaunchedEffect(status.unlocked, exportUri, state.busy) {
        val uri = exportUri
        val target = exportTarget
        if (status.unlocked && uri != null && target != null && !state.busy) {
            exportUri = null; exportTarget = null
            viewModel.export(target.id,
                createOutput = { context.contentResolver.openOutputStream(uri, "w") ?: error("Không thể mở đích lưu") },
                rollback = { context.contentResolver.delete(uri, null, null) > 0 },
                onSuccess = { })
        }
    }
    DisposableEffect(Unit) {
        val activity = context as? Activity
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        viewModel.refresh()
        onDispose {
            viewModel.lock()
            if (activity != null &&
                com.filetransfer.app.BuildConfig.DEBUG &&
                com.filetransfer.app.core.platform.preference.AppPreferencesManager.getInstance(context).allowScreenshots.value
            ) {
                com.filetransfer.app.core.platform.window.WindowSecurityManager.clearFlagSecure(activity)
            }
        }
    }
    LaunchedEffect(status.unlocked) {
        password = ""; currentPassword = ""; confirm = ""; replacement = ""; selected = emptySet(); change = false
    }
    LaunchedEffect(state.sources) { selected = selected.intersect(state.sources.map { it.path }.toSet()) }

    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.vault_title)) }, navigationIcon = {
            TextButton(onClick = { viewModel.lock(); onBack() }) { Text(stringResource(R.string.action_back)) }
        }, actions = {
            if (status.unlocked) TextButton(onClick = { viewModel.lock() }) { Text(stringResource(R.string.vault_lock)) }
        })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(stringResource(R.string.vault_limits), style = MaterialTheme.typography.bodySmall) }
            if (state.busy) item {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.total > 0) Text("${state.progress}/${state.total}")
                TextButton(onClick = viewModel::cancel) { Text(stringResource(R.string.vault_cancel)) }
            }
            state.feedback?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.primary) } }
            if (!status.unlocked) {
                item {
                    Text(stringResource(if (status.configured) R.string.vault_unlock else R.string.vault_setup), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(password, { password = it }, enabled = !state.busy, label = { Text(stringResource(R.string.vault_password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                    if (!status.configured) OutlinedTextField(confirm, { confirm = it }, enabled = !state.busy, label = { Text(stringResource(R.string.vault_confirm_password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                    Button(enabled = !state.busy && password.isNotEmpty() && (status.configured || (password.length >= 12 && password == confirm)), onClick = {
                        val secret = password.toCharArray(); password = ""; confirm = ""
                        if (status.configured) viewModel.unlock(secret) else viewModel.setup(secret)
                    }) { Text(stringResource(if (status.configured) R.string.vault_unlock else R.string.vault_setup)) }
                }
            } else {
                item {
                    Text(stringResource(R.string.vault_received_files), style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(enabled = !state.busy, onClick = { selected = state.sources.map { it.path }.toSet() }) { Text(stringResource(R.string.vault_select_all)) }
                        TextButton(enabled = !state.busy, onClick = { selected = emptySet() }) { Text(stringResource(R.string.vault_select_none)) }
                        TextButton(enabled = !state.busy, onClick = viewModel::refresh) { Text(stringResource(R.string.action_refresh)) }
                    }
                }
                items(state.sources, key = { "source:${it.path}" }) { source ->
                    Row(Modifier.fillMaxWidth()) {
                        Checkbox(source.path in selected, enabled = !state.busy, onCheckedChange = { checked -> selected = if (checked) selected + source.path else selected - source.path })
                        Column(Modifier.weight(1f)) { Text(source.relativePath); Text("${source.size / 1024} KB", style = MaterialTheme.typography.bodySmall) }
                    }
                }
                item { Button(enabled = !state.busy && selected.isNotEmpty(), onClick = { moveConfirm = true }) { Text(stringResource(R.string.vault_move_selected, selected.size)) } }
                item { HorizontalDivider(); Text(stringResource(R.string.vault_stored_files), style = MaterialTheme.typography.titleMedium) }
                if (state.files.isEmpty()) item { Text(stringResource(R.string.vault_empty)) }
                items(state.files, key = { "vault:${it.id}" }) { file ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(file.relativePath)
                            Text(stringResource(if (file.state == VaultFileState.READY) R.string.vault_ready else R.string.vault_pending), color = if (file.state == VaultFileState.READY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                            Row {
                                TextButton(enabled = !state.busy && file.state != VaultFileState.IMPORTING, onClick = {
                                    viewModel.preview(file.id) { path ->
                                        runCatching {
                                            context.startActivity(FileProviderGateway(context).createViewIntent(File(path)))
                                        }.onFailure {
                                            viewModel.reportFeedback("Không tìm thấy ứng dụng phù hợp để mở tệp này.")
                                        }
                                    }
                                }) { Text(stringResource(R.string.vault_open)) }
                                TextButton(enabled = !state.busy && file.state != VaultFileState.IMPORTING, onClick = { pendingExport = file }) { Text(stringResource(R.string.vault_export)) }
                                TextButton(enabled = !state.busy && file.state == VaultFileState.READY, onClick = { pendingDelete = file }) { Text(stringResource(R.string.vault_delete)) }
                            }
                            if (file.state != VaultFileState.READY && file.state != VaultFileState.IMPORTING) TextButton(enabled = !state.busy, onClick = { viewModel.retry(file.id) }) { Text(stringResource(R.string.vault_retry_cleanup)) }
                        }
                    }
                }
                item {
                    TextButton(enabled = !state.busy, onClick = {
                        change = !change
                        if (!change) {
                            currentPassword = ""; replacement = ""; confirm = ""
                        }
                    }) { Text(stringResource(R.string.vault_change_password)) }
                }
                if (change) item {
                    OutlinedTextField(currentPassword, { currentPassword = it }, label = { Text(stringResource(R.string.vault_current_password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !state.busy)
                    OutlinedTextField(replacement, { replacement = it }, label = { Text(stringResource(R.string.vault_new_password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !state.busy)
                    OutlinedTextField(confirm, { confirm = it }, label = { Text(stringResource(R.string.vault_confirm_password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !state.busy)
                    Button(enabled = !state.busy && currentPassword.isNotEmpty() && replacement.length >= 12 && replacement == confirm, onClick = {
                        val old = currentPassword.toCharArray(); val next = replacement.toCharArray()
                        currentPassword = ""; replacement = ""; confirm = ""
                        viewModel.changePassword(old, next) {
                            change = false
                        }
                    }) { Text(stringResource(R.string.vault_change_password)) }
                }
            }
            if (status.configured) item { TextButton(enabled = !state.busy, onClick = { resetConfirm = true }) { Text(stringResource(R.string.vault_reset), color = MaterialTheme.colorScheme.error) } }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
    if (moveConfirm) AlertDialog(onDismissRequest = { moveConfirm = false }, title = { Text(stringResource(R.string.vault_move)) }, text = { Text(stringResource(R.string.vault_move_warning)) }, confirmButton = {
        TextButton(onClick = { moveConfirm = false; viewModel.importFiles(state.sources.filter { it.path in selected }); selected = emptySet() }) { Text(stringResource(R.string.vault_move)) }
    }, dismissButton = { TextButton(onClick = { moveConfirm = false }) { Text(stringResource(R.string.vault_cancel)) } })
    pendingDelete?.let { file -> AlertDialog(onDismissRequest = { pendingDelete = null }, title = { Text(stringResource(R.string.vault_delete)) }, text = { Text(file.relativePath) }, confirmButton = {
        TextButton(onClick = { pendingDelete = null; viewModel.delete(file.id) }) { Text(stringResource(R.string.vault_delete)) }
    }, dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.vault_cancel)) } }) }
    pendingExport?.let { file -> AlertDialog(onDismissRequest = { pendingExport = null }, title = { Text(stringResource(R.string.vault_export)) }, text = { Text(stringResource(R.string.vault_export_warning)) }, confirmButton = {
        TextButton(onClick = { pendingExport = null; exportTarget = file; exportLauncher.launch(File(file.relativePath).name) }) { Text(stringResource(R.string.vault_export)) }
    }, dismissButton = { TextButton(onClick = { pendingExport = null }) { Text(stringResource(R.string.vault_cancel)) } }) }
    if (resetConfirm) AlertDialog(onDismissRequest = { resetConfirm = false; resetText = "" }, title = { Text(stringResource(R.string.vault_reset)) }, text = {
        Column { Text(stringResource(R.string.vault_reset_warning)); OutlinedTextField(resetText, { resetText = it }, singleLine = true) }
    }, confirmButton = { TextButton(enabled = resetText == "XOA", onClick = { resetConfirm = false; resetText = ""; viewModel.reset() }) { Text(stringResource(R.string.vault_reset)) } }, dismissButton = { TextButton(onClick = { resetConfirm = false; resetText = "" }) { Text(stringResource(R.string.vault_cancel)) } })
}
