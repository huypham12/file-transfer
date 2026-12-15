package com.filetransfer.app.presentation.ui.vault

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filetransfer.app.BuildConfig
import com.filetransfer.app.R
import com.filetransfer.app.core.platform.preference.AppPreferencesManager
import com.filetransfer.app.core.platform.window.WindowSecurityManager
import com.filetransfer.app.core.security.crypto.VaultCrypto
import com.filetransfer.app.core.storage.saf.FileProviderGateway
import com.filetransfer.app.domain.model.ExternalVaultInput
import com.filetransfer.app.domain.model.VaultFile
import com.filetransfer.app.domain.model.VaultFileState
import com.filetransfer.app.presentation.ui.components.formatFileSize
import com.filetransfer.app.presentation.ui.components.getFileIcon
import com.filetransfer.app.presentation.ui.theme.LanBadgeColor
import com.filetransfer.app.presentation.viewmodel.VaultViewModel
import java.io.File

private data class TopNoticeSpec(
    val icon: ImageVector,
    val containerColor: Color,
    val contentColor: Color,
    val text: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    viewModel: VaultViewModel,
    focusSessionId: String? = null,
    autoImport: Boolean = false,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val prefsManager = remember(context) { AppPreferencesManager.getInstance(context) }
    val allowScreenshots by prefsManager.allowScreenshots.collectAsState()

    val state by viewModel.ui.collectAsState()
    val status by viewModel.status.collectAsState()

    var password by remember { mutableStateOf("") }
    var setupFirstPin by remember { mutableStateOf("") }
    var setupStepConfirm by remember { mutableStateOf(false) }
    var confirmError by remember { mutableStateOf<String?>(null) }
    var useLegacyPassword by remember { mutableStateOf(false) }

    var selected by remember { mutableStateOf(setOf<String>()) }
    var expandPendingSources by remember(focusSessionId, autoImport) { mutableStateOf(true) }
    var didAutoImportFocus by remember(focusSessionId, autoImport) { mutableStateOf(false) }
    var autoImportTriggered by remember(focusSessionId, autoImport) { mutableStateOf(false) }
    var pendingExternalUriStrings by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }

    var showTopMenu by remember { mutableStateOf(false) }
    var showSecurityInfoDialog by remember { mutableStateOf(false) }
    var showChangePinDialog by remember { mutableStateOf(false) }
    var currentPassword by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var confirmChange by remember { mutableStateOf("") }

    var pendingDelete by remember { mutableStateOf<VaultFile?>(null) }
    var pendingExport by remember { mutableStateOf<VaultFile?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    var resetText by remember { mutableStateOf("") }
    var moveConfirm by remember { mutableStateOf(false) }
    var exportTarget by remember { mutableStateOf<VaultFile?>(null) }
    var exportUri by remember { mutableStateOf<Uri?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        viewModel.onSystemPickerFinished()
        if (uri != null) exportUri = uri else exportTarget = null
    }

    val importDeviceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.onSystemPickerFinished()
        if (uris.isNotEmpty()) {
            pendingExternalUriStrings = uris.map { it.toString() }
        }
    }

    // Export nối tiếp ngay nếu còn mở khóa (Lựa chọn B), hoặc sau khi mở khóa lại nếu máy khóa do tắt màn hình.
    LaunchedEffect(status.unlocked, exportUri, state.busy) {
        val uri = exportUri
        val target = exportTarget
        if (status.unlocked && uri != null && target != null && !state.busy) {
            exportUri = null
            exportTarget = null
            viewModel.export(
                target.id,
                createOutput = { context.contentResolver.openOutputStream(uri, "w") ?: error("Không thể mở đích lưu") },
                rollback = { context.contentResolver.delete(uri, null, null) > 0 },
                onSuccess = { }
            )
        }
    }

    // Mã hóa tệp chọn từ thiết bị ngay sau khi quay lại picker (Lựa chọn B).
    LaunchedEffect(status.unlocked, pendingExternalUriStrings, state.busy) {
        if (status.unlocked && pendingExternalUriStrings.isNotEmpty() && !state.busy) {
            val inputs = pendingExternalUriStrings.mapNotNull { raw ->
                runCatching { buildExternalVaultInput(context, Uri.parse(raw)) }.getOrNull()
            }
            pendingExternalUriStrings = emptyList()
            if (inputs.isNotEmpty()) {
                viewModel.importExternalFiles(inputs)
            } else {
                viewModel.reportFeedback("Không thể đọc tệp đã chọn từ thiết bị.")
            }
        }
    }

    // Tôn trọng chế độ nhà phát triển cho phép chụp màn hình ở Debug build.
    LaunchedEffect(allowScreenshots) {
        val activity = context as? Activity ?: return@LaunchedEffect
        if (BuildConfig.DEBUG && allowScreenshots) {
            WindowSecurityManager.clearFlagSecure(activity)
        } else {
            WindowSecurityManager.applyFlagSecure(activity)
        }
    }

    DisposableEffect(Unit) {
        val activity = context as? Activity
        viewModel.refresh()
        onDispose {
            viewModel.onSystemPickerFinished()
            viewModel.lock()
            if (activity != null) {
                if (BuildConfig.DEBUG && prefsManager.allowScreenshots.value) {
                    WindowSecurityManager.clearFlagSecure(activity)
                } else {
                    WindowSecurityManager.applyFlagSecure(activity)
                }
            }
        }
    }

    LaunchedEffect(status.unlocked) {
        password = ""
        setupFirstPin = ""
        setupStepConfirm = false
        confirmError = null
        selected = emptySet()
        showTopMenu = false
    }

    LaunchedEffect(state.isErrorFeedback) {
        if (state.isErrorFeedback) {
            password = ""
        }
    }

    // Luồng 1 mạch từ màn Tải xong / Lịch sử: mở khóa xong tự mã hóa ngay các tệp thuộc focusSessionId.
    LaunchedEffect(status.unlocked, state.sourcesLoaded, state.sources, focusSessionId, autoImport, state.busy) {
        selected = selected.intersect(state.sources.map { it.path }.toSet())
        if (status.unlocked && state.sourcesLoaded && !focusSessionId.isNullOrBlank()) {
            val matching = state.sources.filter { it.sessionId == focusSessionId }
            if (autoImport && !didAutoImportFocus && !state.busy) {
                didAutoImportFocus = true
                if (matching.isNotEmpty()) {
                    autoImportTriggered = true
                    viewModel.importFiles(matching)
                } else if (!state.isErrorFeedback) {
                    val alreadyInVault = (state.sessionCounts[focusSessionId] ?: 0) > 0
                    viewModel.reportFeedback(
                        message = if (alreadyInVault) {
                            "Tệp của phiên này đã được cất trong Kho bảo mật."
                        } else {
                            "Không tìm thấy tệp nhận hợp lệ trong ứng dụng để cất vào Kho."
                        },
                        isError = !alreadyInVault
                    )
                }
            } else if (!autoImport && matching.isNotEmpty() && selected.isEmpty()) {
                selected = matching.map { it.path }.toSet()
            }
        }
    }

    val autoImportDone = autoImportTriggered && !state.busy &&
        !focusSessionId.isNullOrBlank() &&
        state.sources.none { it.sessionId == focusSessionId } &&
        !state.isErrorFeedback

    BackHandler {
        viewModel.lock()
        onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.vault_title)) },
                navigationIcon = {
                    IconButton(onClick = { viewModel.lock(); onBack() }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showSecurityInfoDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = stringResource(R.string.vault_info_title)
                        )
                    }
                    if (status.unlocked) {
                        TextButton(enabled = !state.busy, onClick = { viewModel.lock() }) {
                            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.vault_lock))
                        }
                        Box {
                            IconButton(enabled = !state.busy, onClick = { showTopMenu = true }) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "Tùy chọn"
                                )
                            }
                            DropdownMenu(
                                expanded = showTopMenu,
                                onDismissRequest = { showTopMenu = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.vault_change_password)) },
                                    leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                                    onClick = {
                                        showTopMenu = false
                                        currentPassword = ""
                                        replacement = ""
                                        confirmChange = ""
                                        showChangePinDialog = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.action_refresh)) },
                                    leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                                    onClick = {
                                        showTopMenu = false
                                        viewModel.refresh()
                                    }
                                )
                                if (status.configured) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = stringResource(R.string.vault_reset),
                                                color = MaterialTheme.colorScheme.error
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Default.Delete,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        },
                                        onClick = {
                                            showTopMenu = false
                                            resetConfirm = true
                                        }
                                    )
                                }
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        // Một vùng thông báo duy nhất phía trên cùng (ưu tiên trạng thái quan trọng nhất).
        val singleNotice: TopNoticeSpec? = if (state.busy) null else when {
            state.feedback != null -> TopNoticeSpec(
                icon = if (state.isErrorFeedback) Icons.Default.Error else Icons.Default.CheckCircle,
                containerColor = if (state.isErrorFeedback) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    LanBadgeColor.copy(alpha = 0.14f)
                },
                contentColor = if (state.isErrorFeedback) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    LanBadgeColor
                },
                text = state.feedback!!
            )
            !status.unlocked && pendingExternalUriStrings.isNotEmpty() -> TopNoticeSpec(
                icon = Icons.Default.Add,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                text = "Đã chọn ${pendingExternalUriStrings.size} tệp từ thiết bị. Nhập mã PIN 6 số để cất vào Kho."
            )
            !status.unlocked && exportTarget != null && exportUri != null -> TopNoticeSpec(
                icon = Icons.Default.Info,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                text = "Nhập mã PIN 6 số để hoàn tất lưu \"${File(exportTarget!!.relativePath).name}\" ra máy."
            )
            !status.unlocked && autoImport && !focusSessionId.isNullOrBlank() -> TopNoticeSpec(
                icon = Icons.Default.Lock,
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                text = if (status.configured) {
                    "Nhập mã PIN 6 số để mở khóa và tự động cất tệp vừa chọn vào Kho."
                } else {
                    "Tạo 1 mã PIN 6 số dùng chung cho cả Kho để cất tệp vừa chọn."
                }
            )
            !status.unlocked && state.autoLockNotice != null -> TopNoticeSpec(
                icon = Icons.Default.Info,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                text = state.autoLockNotice!!
            )
            else -> null
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.busy) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (state.total > 0) {
                                        "Đang mã hóa và kiểm chứng (${state.progress}/${state.total})..."
                                    } else {
                                        "Đang xử lý Kho bảo mật..."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                TextButton(onClick = viewModel::cancel) {
                                    Text(stringResource(R.string.vault_cancel))
                                }
                            }
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            } else if (singleNotice != null) {
                item {
                    VaultNoticeBanner(
                        icon = singleNotice.icon,
                        containerColor = singleNotice.containerColor,
                        contentColor = singleNotice.contentColor,
                        text = singleNotice.text
                    )
                }
            }

            if (autoImportDone && status.unlocked) {
                item {
                    Button(
                        onClick = { viewModel.lock(); onBack() },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Xong, quay lại", fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (!status.unlocked) {
                item {
                    val isConfigured = status.configured
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(52.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isConfigured) Icons.Default.Lock else Icons.Default.Key,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = when {
                                        isConfigured -> stringResource(R.string.vault_unlock)
                                        setupStepConfirm -> stringResource(R.string.vault_confirm_password)
                                        else -> stringResource(R.string.vault_setup)
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = when {
                                        isConfigured && useLegacyPassword -> "Nhập mật khẩu dài đã thiết lập trước đây"
                                        isConfigured -> "Nhập 1 mã PIN 6 số duy nhất để mở toàn Kho"
                                        setupStepConfirm -> "Nhập lại đúng mã PIN 6 số vừa tạo để xác nhận"
                                        else -> "Dùng chung 1 mã PIN 6 số cho tất cả tệp trong Kho"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }

                            if (isConfigured && useLegacyPassword) {
                                OutlinedTextField(
                                    value = password,
                                    onValueChange = { password = it },
                                    enabled = !state.busy,
                                    label = { Text("Mật khẩu cũ") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    enabled = !state.busy && password.isNotEmpty(),
                                    onClick = {
                                        val secret = password.toCharArray()
                                        password = ""
                                        viewModel.unlock(secret)
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                ) {
                                    Text("Mở khóa", fontWeight = FontWeight.Bold)
                                }
                                TextButton(
                                    enabled = !state.busy,
                                    onClick = { useLegacyPassword = false; password = "" }
                                ) {
                                    Text("Quay lại nhập PIN 6 số")
                                }
                            } else {
                                val activePinValue = if (!isConfigured && setupStepConfirm) password else if (!isConfigured) setupFirstPin else password
                                PinBoxesField(
                                    value = activePinValue,
                                    enabled = !state.busy,
                                    pinLength = VaultCrypto.PIN_LENGTH,
                                    onValueChange = { nextDigits ->
                                        confirmError = null
                                        if (isConfigured) {
                                            password = nextDigits
                                            if (nextDigits.length == VaultCrypto.PIN_LENGTH && !state.busy) {
                                                val secret = nextDigits.toCharArray()
                                                password = ""
                                                viewModel.unlock(secret)
                                            }
                                        } else if (!setupStepConfirm) {
                                            setupFirstPin = nextDigits
                                            if (nextDigits.length == VaultCrypto.PIN_LENGTH) {
                                                setupStepConfirm = true
                                                password = ""
                                            }
                                        } else {
                                            password = nextDigits
                                            if (nextDigits.length == VaultCrypto.PIN_LENGTH && !state.busy) {
                                                if (nextDigits == setupFirstPin) {
                                                    val secret = nextDigits.toCharArray()
                                                    setupFirstPin = ""
                                                    password = ""
                                                    setupStepConfirm = false
                                                    viewModel.setup(secret)
                                                } else {
                                                    confirmError = "Mã PIN nhập lại chưa khớp. Hãy nhập lại."
                                                    password = ""
                                                }
                                            }
                                        }
                                    }
                                )

                                if (confirmError != null) {
                                    Text(
                                        text = confirmError!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        textAlign = TextAlign.Center
                                    )
                                }

                                if (!isConfigured && setupStepConfirm) {
                                    TextButton(
                                        enabled = !state.busy,
                                        onClick = {
                                            setupStepConfirm = false
                                            setupFirstPin = ""
                                            password = ""
                                            confirmError = null
                                        }
                                    ) {
                                        Text("Đặt lại từ bước đầu")
                                    }
                                }
                            }
                        }
                    }
                }

                if (status.configured) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            if (!useLegacyPassword) {
                                TextButton(
                                    enabled = !state.busy,
                                    onClick = { useLegacyPassword = true; password = "" }
                                ) {
                                    Text("Mật khẩu cũ", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            TextButton(enabled = !state.busy, onClick = { resetConfirm = true }) {
                                Text(stringResource(R.string.vault_reset), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            } else {
                // Nút trọng tâm: Thêm tệp bất kỳ từ bộ nhớ máy vào Kho bảo mật (Lựa chọn B + 1B)
                item {
                    FilledTonalButton(
                        enabled = !state.busy,
                        onClick = {
                            viewModel.onSystemPickerLaunched()
                            importDeviceLauncher.launch(arrayOf("*/*"))
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.vault_add_from_device),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Tệp nhận qua ứng dụng đang chờ đưa vào Kho (mở sẵn để thấy ngay)
                if (state.sources.isNotEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { expandPendingSources = !expandPendingSources },
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Tệp vừa nhận đang chờ cất (${state.sources.size})",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = "Chọn tệp để mã hóa và dọn bản tạm",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Icon(
                                        imageVector = if (expandPendingSources) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null
                                    )
                                }

                                if (expandPendingSources) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(
                                            enabled = !state.busy,
                                            onClick = { selected = state.sources.map { it.path }.toSet() }
                                        ) { Text(stringResource(R.string.vault_select_all)) }
                                        if (selected.isNotEmpty()) {
                                            TextButton(
                                                enabled = !state.busy,
                                                onClick = { selected = emptySet() }
                                            ) { Text(stringResource(R.string.vault_select_none)) }
                                        }
                                    }

                                    state.sources.forEach { source ->
                                        val isFocused = !focusSessionId.isNullOrBlank() && source.sessionId == focusSessionId
                                        val isChecked = source.path in selected
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = !state.busy) {
                                                    selected = if (isChecked) selected - source.path else selected + source.path
                                                },
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (isChecked) {
                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                            },
                                            border = if (isFocused) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)) else null
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Checkbox(
                                                    checked = isChecked,
                                                    enabled = !state.busy,
                                                    onCheckedChange = { checked ->
                                                        selected = if (checked) selected + source.path else selected - source.path
                                                    }
                                                )
                                                Icon(
                                                    imageVector = getFileIcon(source.relativePath),
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = source.relativePath,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = formatFileSize(source.size) + if (isFocused) " • Tệp vừa chọn" else "",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Button(
                                        enabled = !state.busy && selected.isNotEmpty(),
                                        onClick = { moveConfirm = true },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(44.dp)
                                    ) {
                                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = if (selected.isEmpty()) {
                                                "Chọn tệp để cất vào Kho"
                                            } else {
                                                stringResource(R.string.vault_move_selected, selected.size)
                                            },
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Danh sách chính: Tệp đang bảo vệ trong Kho
                item {
                    val totalBytes = remember(state.files) { state.files.sumOf { it.size } }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.vault_stored_files) + " (${state.files.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (state.files.isNotEmpty()) {
                            Text(
                                text = formatFileSize(totalBytes),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (state.files.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(40.dp)
                                )
                                Text(
                                    text = stringResource(R.string.vault_empty),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "Bấm \"Thêm tệp từ thiết bị\" ở trên hoặc chọn \"Cất vào Kho bảo mật\" sau khi nhận tệp.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }

                items(state.files, key = { "vault:${it.id}" }) { file ->
                    val isReady = file.state == VaultFileState.READY
                    val isFocusedFile = !focusSessionId.isNullOrBlank() && file.sessionId == focusSessionId
                    val displayName = remember(file.relativePath) { File(file.relativePath).name.ifBlank { file.relativePath } }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                        border = if (isFocusedFile) BorderStroke(1.dp, LanBadgeColor.copy(alpha = 0.5f)) else null
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = getFileIcon(displayName),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${formatFileSize(file.size)} • ${if (file.isExternal) "Từ thiết bị" else "Từ phiên nhận"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = (if (isReady) LanBadgeColor else MaterialTheme.colorScheme.error).copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = if (isReady) "Đã khóa" else "Chờ dọn bản gốc",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isReady) LanBadgeColor else MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }

                            if (!isReady) {
                                Text(
                                    text = stringResource(R.string.vault_pending),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilledTonalButton(
                                    enabled = !state.busy && file.state != VaultFileState.IMPORTING,
                                    onClick = {
                                        viewModel.preview(file.id) { path ->
                                            runCatching {
                                                context.startActivity(FileProviderGateway(context).createViewIntent(File(path)))
                                            }.onFailure {
                                                viewModel.reportFeedback("Không tìm thấy ứng dụng phù hợp để mở tệp này.")
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.vault_open), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                }

                                OutlinedButton(
                                    enabled = !state.busy && file.state != VaultFileState.IMPORTING,
                                    onClick = { pendingExport = file },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Download,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.vault_export), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                }

                                IconButton(
                                    enabled = !state.busy && file.state == VaultFileState.READY,
                                    onClick = { pendingDelete = file }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.vault_delete),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }

                            if (!isReady && file.state != VaultFileState.IMPORTING) {
                                OutlinedButton(
                                    enabled = !state.busy,
                                    onClick = { viewModel.retry(file.id) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(stringResource(R.string.vault_retry_cleanup))
                                }
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (showSecurityInfoDialog) {
        AlertDialog(
            onDismissRequest = { showSecurityInfoDialog = false },
            icon = { Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.vault_info_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.vault_limits),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "• Khi chọn tệp từ thiết bị, Kho tạo bản mã hóa riêng và giữ nguyên bản gốc ngoài máy.\n• Khi mở xem tệp ở ứng dụng khác, chuyển app hoặc tắt màn hình, Kho tự khóa để bảo vệ dữ liệu.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSecurityInfoDialog = false }) {
                    Text("Đã hiểu")
                }
            }
        )
    }

    if (showChangePinDialog) {
        val mismatch = confirmChange.length == VaultCrypto.PIN_LENGTH && replacement != confirmChange
        AlertDialog(
            onDismissRequest = { showChangePinDialog = false },
            icon = { Icon(Icons.Default.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.vault_change_password)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = currentPassword,
                        onValueChange = { currentPassword = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.vault_current_password)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = replacement,
                        onValueChange = { replacement = it.filter { c -> c.isDigit() }.take(VaultCrypto.PIN_LENGTH) },
                        label = { Text(stringResource(R.string.vault_new_password)) },
                        supportingText = { Text("${replacement.length}/${VaultCrypto.PIN_LENGTH} chữ số") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = confirmChange,
                        onValueChange = { confirmChange = it.filter { c -> c.isDigit() }.take(VaultCrypto.PIN_LENGTH) },
                        label = { Text(stringResource(R.string.vault_confirm_password)) },
                        isError = mismatch,
                        supportingText = if (mismatch) {
                            { Text("Mã PIN nhập lại chưa khớp") }
                        } else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !state.busy &&
                        currentPassword.isNotEmpty() &&
                        replacement.length == VaultCrypto.PIN_LENGTH &&
                        replacement == confirmChange,
                    onClick = {
                        val old = currentPassword.toCharArray()
                        val next = replacement.toCharArray()
                        currentPassword = ""
                        replacement = ""
                        confirmChange = ""
                        showChangePinDialog = false
                        viewModel.changePassword(old, next)
                    }
                ) { Text("Lưu mã PIN mới") }
            },
            dismissButton = {
                TextButton(onClick = { showChangePinDialog = false }) { Text(stringResource(R.string.vault_cancel)) }
            }
        )
    }

    if (moveConfirm) {
        AlertDialog(
            onDismissRequest = { moveConfirm = false },
            icon = { Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.vault_move)) },
            text = { Text(stringResource(R.string.vault_move_warning)) },
            confirmButton = {
                Button(onClick = {
                    moveConfirm = false
                    viewModel.importFiles(state.sources.filter { it.path in selected })
                    selected = emptySet()
                }) { Text(stringResource(R.string.vault_move)) }
            },
            dismissButton = {
                TextButton(onClick = { moveConfirm = false }) { Text(stringResource(R.string.vault_cancel)) }
            }
        )
    }

    pendingDelete?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            icon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(stringResource(R.string.vault_delete)) },
            text = { Text("Xóa vĩnh viễn \"${File(file.relativePath).name}\" khỏi Kho bảo mật?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = { pendingDelete = null; viewModel.delete(file.id) }
                ) { Text(stringResource(R.string.vault_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.vault_cancel)) }
            }
        )
    }

    pendingExport?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingExport = null },
            icon = { Icon(Icons.Default.Download, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.vault_export)) },
            text = { Text(stringResource(R.string.vault_export_warning)) },
            confirmButton = {
                Button(onClick = {
                    pendingExport = null
                    exportTarget = file
                    viewModel.onSystemPickerLaunched()
                    exportLauncher.launch(File(file.relativePath).name)
                }) { Text(stringResource(R.string.vault_export)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingExport = null }) { Text(stringResource(R.string.vault_cancel)) }
            }
        )
    }

    if (resetConfirm) {
        AlertDialog(
            onDismissRequest = { resetConfirm = false; resetText = "" },
            icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(stringResource(R.string.vault_reset)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.vault_reset_warning))
                    OutlinedTextField(
                        value = resetText,
                        onValueChange = { resetText = it.uppercase() },
                        label = { Text("Nhập DELETE để xác nhận") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = resetText.trim() == "DELETE",
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = { resetConfirm = false; resetText = ""; viewModel.reset() }
                ) { Text(stringResource(R.string.vault_reset)) }
            },
            dismissButton = {
                TextButton(onClick = { resetConfirm = false; resetText = "" }) { Text(stringResource(R.string.vault_cancel)) }
            }
        )
    }
}

@Composable
private fun VaultNoticeBanner(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    text: String
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = containerColor
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = contentColor
            )
        }
    }
}

@Composable
private fun PinBoxesField(
    value: String,
    enabled: Boolean,
    pinLength: Int,
    onValueChange: (String) -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        runCatching {
            focusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    BasicTextField(
        value = value,
        onValueChange = { input ->
            val digits = input.filter { it.isDigit() }.take(pinLength)
            onValueChange(digits)
        },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
        cursorBrush = SolidColor(Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester),
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = enabled
                    ) {
                        runCatching { focusRequester.requestFocus() }
                        keyboardController?.show()
                    },
                contentAlignment = Alignment.Center
            ) {
                // Giữ innerTextField kích hoạt session nhập liệu chuẩn Android nhưng ẩn hiển thị text gốc.
                Box(modifier = Modifier.size(1.dp).alpha(0f)) {
                    innerTextField()
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(pinLength) { idx ->
                        val isFilled = idx < value.length
                        val isFocusedBox = idx == value.length && enabled
                        Surface(
                            modifier = Modifier.size(width = 44.dp, height = 54.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = if (isFilled) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            },
                            border = BorderStroke(
                                width = if (isFocusedBox || isFilled) 1.5.dp else 1.dp,
                                color = when {
                                    isFocusedBox -> MaterialTheme.colorScheme.primary
                                    isFilled -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                                    else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                }
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (isFilled) {
                                    Text(
                                        text = "●",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    )
}

private fun buildExternalVaultInput(context: Context, uri: Uri): ExternalVaultInput {
    var displayName = "tep_tu_thiet_bi"
    var size = -1L
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val raw = cursor.getString(nameIdx)
                        if (!raw.isNullOrBlank()) displayName = raw
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
    }
    return ExternalVaultInput(
        displayName = displayName,
        size = size,
        openInput = { context.contentResolver.openInputStream(uri) }
    )
}
