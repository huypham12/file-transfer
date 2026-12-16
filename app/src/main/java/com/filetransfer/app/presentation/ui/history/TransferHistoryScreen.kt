package com.filetransfer.app.presentation.ui.history

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import com.filetransfer.app.presentation.ui.components.getFileIcon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import com.filetransfer.app.R
import com.filetransfer.app.core.security.sanitizer.FileRiskAssessment
import com.filetransfer.app.core.security.sanitizer.FileRiskInspector
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionReceiverStatus
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.presentation.ui.components.FileRiskWarningDialog
import com.filetransfer.app.presentation.ui.components.formatFileSize
import com.filetransfer.app.presentation.ui.components.getFileIcon
import com.filetransfer.app.presentation.ui.theme.LanBadgeColor
import com.filetransfer.app.presentation.ui.theme.RelayBadgeColor
import com.filetransfer.app.presentation.ui.theme.SecurityWarningColor
import com.filetransfer.app.presentation.viewmodel.HistoryFileChildItem
import com.filetransfer.app.presentation.viewmodel.HistoryLocationState
import com.filetransfer.app.presentation.viewmodel.HistoryTab
import com.filetransfer.app.presentation.viewmodel.HistoryViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.snapshotFlow

private sealed class DuplicateSaveTarget {
    data class SessionTarget(val session: TransferSession, val file: File) : DuplicateSaveTarget()
    data class ChildFileTarget(val sessionId: String, val file: File) : DuplicateSaveTarget()
}

private data class LocationBadgeSpec(
    val bg: Color,
    val fg: Color,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val text: String
)

/**
 * Màn hình Quản lý lịch sử truyền nhận tệp (FR-HIS-01).
 * Cho phép xem chi tiết tệp đã gửi/đã nhận, mở tệp và lưu vào Downloads.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferHistoryScreen(
    viewModel: HistoryViewModel,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenVault: (() -> Unit)? = null,
    onOpenVaultForSession: ((String?, Boolean) -> Unit)? = null
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    var folderDialogSession by remember { mutableStateOf<Pair<TransferSession, List<HistoryFileChildItem>>?>(null) }
    var duplicateConfirmTarget by remember { mutableStateOf<DuplicateSaveTarget?>(null) }
    var selectedDetailSession by remember { mutableStateOf<TransferSession?>(null) }
    var pendingHistoryRisk by remember { mutableStateOf<Pair<File, FileRiskAssessment>?>(null) }

    LaunchedEffect(Unit) {
        viewModel.refreshVaultState()
        viewModel.refreshDownloadsStatus(context)
    }

    LaunchedEffect(uiState.receivedSessions) {
        viewModel.refreshDownloadsStatus(context)
    }

    pendingHistoryRisk?.let { (riskFile, assessment) ->
        FileRiskWarningDialog(
            assessment = assessment,
            onConfirmOpen = {
                pendingHistoryRisk = null
                if (activity != null) {
                    viewModel.openFileSecurely(activity, riskFile) { _, msg ->
                        if (msg != null) {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(msg)
                            }
                        }
                    }
                }
            },
            onDismiss = { pendingHistoryRisk = null }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_transfer_history)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    if (onOpenVaultForSession != null || onOpenVault != null) {
                        IconButton(onClick = { onOpenVaultForSession?.invoke(null, false) ?: onOpenVault?.invoke() }) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = stringResource(R.string.vault_title)
                            )
                        }
                    }
                    IconButton(onClick = { viewModel.loadHistory() }) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.action_refresh)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        modifier = modifier
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            val historyTabs = HistoryTab.entries
            val selectedPage = historyTabs.indexOf(uiState.selectedTab).coerceAtLeast(0)
            val pagerState = rememberPagerState(initialPage = selectedPage) { historyTabs.size }

            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.currentPage }
                    .distinctUntilChanged()
                    .collect { page ->
                        val pageTab = historyTabs[page]
                        if (uiState.selectedTab != pageTab) {
                            viewModel.selectTab(pageTab)
                        }
                    }
            }
            LaunchedEffect(selectedPage) {
                if (pagerState.targetPage != selectedPage) {
                    pagerState.animateScrollToPage(selectedPage)
                }
            }

            // TabRow: Tệp đã nhận vs Tệp đã gửi (hỗ trợ cả bấm và lướt ngang qua lại)
            TabRow(
                selectedTabIndex = pagerState.currentPage,
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Tab(
                    selected = pagerState.currentPage == 0,
                    onClick = {
                        coroutineScope.launch { pagerState.animateScrollToPage(0) }
                    },
                    text = {
                        Text(
                            text = "${stringResource(R.string.history_tab_received)} (${uiState.receivedSessions.size})",
                            fontWeight = if (pagerState.currentPage == 0) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                )
                Tab(
                    selected = pagerState.currentPage == 1,
                    onClick = {
                        coroutineScope.launch { pagerState.animateScrollToPage(1) }
                    },
                    text = {
                        Text(
                            text = "${stringResource(R.string.history_tab_sent)} (${uiState.sentSessions.size})",
                            fontWeight = if (pagerState.currentPage == 1) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                )
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { page ->
                val pageTab = historyTabs[page]
                val pageList = if (pageTab == HistoryTab.RECEIVED) {
                    uiState.receivedSessions
                } else {
                    uiState.sentSessions
                }

                if (uiState.isLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (uiState.errorMessage != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Default.Error,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Chưa tải được lịch sử.",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Button(onClick = { viewModel.loadHistory() }) {
                                Text("Thử lại")
                            }
                        }
                    }
                } else if (pageList.isEmpty()) {
                    val emptyTitle = if (pageTab == HistoryTab.RECEIVED) {
                        stringResource(R.string.history_empty_received)
                    } else {
                        stringResource(R.string.history_empty_sent)
                    }
                    val emptyDesc = if (pageTab == HistoryTab.RECEIVED) {
                        stringResource(R.string.history_empty_received_desc)
                    } else {
                        stringResource(R.string.history_empty_sent_desc)
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                modifier = Modifier.size(64.dp)
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = emptyTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = emptyDesc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(pageList, key = { it.sessionId }) { session ->
                            val vaultCount = uiState.vaultFilesBySession[session.sessionId]?.size
                                ?: uiState.vaultCounts[session.sessionId]
                                ?: 0
                            val localFiles = remember(session.sessionId, session.tempFilePath, vaultCount, uiState.vaultFilesBySession) {
                                viewModel.collectLocalFiles(context, session)
                            }
                            val locationState = remember(
                                session.sessionId,
                                session.tempFilePath,
                                vaultCount,
                                uiState.vaultFilesBySession,
                                uiState.downloadsSessionIds
                            ) {
                                viewModel.resolveSessionLocationState(context, session)
                            }
                            val openVaultTarget: ((Boolean) -> Unit)? = when {
                                onOpenVaultForSession != null -> ({ autoImport -> onOpenVaultForSession(session.sessionId, autoImport) })
                                onOpenVault != null -> ({ _ -> onOpenVault() })
                                else -> null
                            }
                            HistorySessionCard(
                                session = session,
                                locationState = locationState,
                                vaultCount = vaultCount,
                                localFilesCount = localFiles.size,
                                inDownloads = session.sessionId in uiState.downloadsSessionIds,
                                onVaultAction = openVaultTarget,
                                onOpenDownloads = {
                                    if (!viewModel.openDownloadsFolder(context)) {
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar("Hãy mở trình quản lý tệp ở mục Tải xuống/filetransfer.")
                                        }
                                    }
                                },
                                onClick = { selectedDetailSession = session },
                                onOpenFile = {
                                    val childItems = viewModel.buildBatchChildItems(context, session)
                                    val resolvedFile = viewModel.resolveSessionFile(activity, session)
                                    val isBatchOrFolder = session.transferType == TransferType.BATCH_FILES ||
                                        (resolvedFile != null && resolvedFile.isDirectory) ||
                                        childItems.size > 1
                                    if (locationState == HistoryLocationState.IN_VAULT && openVaultTarget != null) {
                                        openVaultTarget(false)
                                    } else if (isBatchOrFolder && childItems.isNotEmpty()) {
                                        folderDialogSession = Pair(session, childItems)
                                    } else if (resolvedFile == null && vaultCount > 0 && openVaultTarget != null) {
                                        openVaultTarget(false)
                                    } else {
                                        if (activity != null) {
                                            val risk = resolvedFile?.let { FileRiskInspector.inspectFile(it) }
                                            if (resolvedFile != null && risk != null && risk.isRisky) {
                                                pendingHistoryRisk = Pair(resolvedFile, risk)
                                            } else {
                                                viewModel.openFileSecurely(activity, session) { _, msg ->
                                                    if (msg != null) {
                                                        coroutineScope.launch {
                                                            snackbarHostState.showSnackbar(msg)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                                onSaveToDownloads = {
                                    val resolvedFile = viewModel.resolveSessionFile(context, session)
                                    if (resolvedFile == null || !resolvedFile.exists()) {
                                        if (vaultCount > 0 && openVaultTarget != null) {
                                            openVaultTarget(false)
                                        } else {
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar("Không còn tệp trong ứng dụng. Nếu đã lưu, hãy tìm trong Tải xuống/filetransfer hoặc nhận lại từ người gửi.")
                                            }
                                        }
                                    } else {
                                        coroutineScope.launch {
                                            val alreadyExisted = withContext(Dispatchers.IO) {
                                                viewModel.checkFileExistsInDownloads(context, resolvedFile)
                                            }
                                            if (alreadyExisted) {
                                                duplicateConfirmTarget = DuplicateSaveTarget.SessionTarget(session, resolvedFile)
                                            } else {
                                                viewModel.exportFileToDownloads(context, session) { _, msg ->
                                                    if (msg != null) {
                                                        coroutineScope.launch {
                                                            snackbarHostState.showSnackbar(msg)
                                                        }
                                                    }
                                                    viewModel.refreshDownloadsStatus(context)
                                                }
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        if (folderDialogSession != null) {
            val (session, childItems) = folderDialogSession!!
            val titleText = stringResource(R.string.dialog_batch_files_title, childItems.size)
            val remainingLocalCount = childItems.count { it.localFile != null }

            AlertDialog(
                onDismissRequest = { folderDialogSession = null },
                title = {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Tổng cộng: ${childItems.size} tệp tin. Trạng thái và thao tác từng tệp:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(childItems, key = { it.localFile?.absolutePath ?: "vault:${it.vaultFile?.id ?: it.name}" }) { item ->
                                val inVault = item.vaultFile != null && item.localFile == null
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = getFileIcon(item.name),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.name,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = if (inVault) {
                                                    "${formatFileSize(item.sizeBytes)} • Trong Kho bảo mật"
                                                } else {
                                                    "${formatFileSize(item.sizeBytes)} • Trong ứng dụng"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (inVault) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        if (inVault) {
                                            if (onOpenVaultForSession != null || onOpenVault != null) {
                                                FilledTonalButton(
                                                    onClick = {
                                                        folderDialogSession = null
                                                        onOpenVaultForSession?.invoke(session.sessionId, false) ?: onOpenVault?.invoke()
                                                    },
                                                    shape = RoundedCornerShape(6.dp)
                                                ) {
                                                    Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(14.dp))
                                                    Spacer(modifier = Modifier.width(4.dp))
                                                    Text("Mở Kho", style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                        } else if (item.localFile != null) {
                                            val subFile = item.localFile
                                            IconButton(
                                                onClick = {
                                                    coroutineScope.launch {
                                                        val alreadyExisted = withContext(Dispatchers.IO) {
                                                            viewModel.checkFileExistsInDownloads(context, subFile)
                                                        }
                                                        if (alreadyExisted) {
                                                            duplicateConfirmTarget = DuplicateSaveTarget.ChildFileTarget(session.sessionId, subFile)
                                                        } else {
                                                            viewModel.exportSingleChildFile(context, subFile, sessionId = session.sessionId) { _, msg ->
                                                                if (msg != null) {
                                                                    coroutineScope.launch {
                                                                        snackbarHostState.showSnackbar(msg)
                                                                    }
                                                                }
                                                                viewModel.refreshDownloadsStatus(context)
                                                            }
                                                        }
                                                    }
                                                },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Download,
                                                    contentDescription = "Lưu tệp",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                            FilledTonalButton(
                                                onClick = {
                                                    folderDialogSession = null
                                                    if (activity != null) {
                                                        val risk = FileRiskInspector.inspectFile(subFile)
                                                        if (risk.isRisky) {
                                                            pendingHistoryRisk = Pair(subFile, risk)
                                                        } else {
                                                            viewModel.openFileSecurely(activity, subFile) { _, msg ->
                                                                if (msg != null) {
                                                                    coroutineScope.launch {
                                                                        snackbarHostState.showSnackbar(msg)
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                },
                                                shape = RoundedCornerShape(6.dp),
                                                modifier = Modifier.padding(start = 4.dp)
                                            ) {
                                                Text("Mở", style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (remainingLocalCount > 0) {
                            OutlinedButton(
                                onClick = {
                                    folderDialogSession = null
                                    val resolvedFile = viewModel.resolveSessionFile(context, session)
                                    if (resolvedFile != null && resolvedFile.exists()) {
                                        coroutineScope.launch {
                                            val alreadyExisted = withContext(Dispatchers.IO) {
                                                viewModel.checkFileExistsInDownloads(context, resolvedFile)
                                            }
                                            if (alreadyExisted) {
                                                duplicateConfirmTarget = DuplicateSaveTarget.SessionTarget(session, resolvedFile)
                                            } else {
                                                viewModel.exportFileToDownloads(context, session) { _, msg ->
                                                    if (msg != null) {
                                                        coroutineScope.launch {
                                                            snackbarHostState.showSnackbar(msg)
                                                        }
                                                    }
                                                    viewModel.refreshDownloadsStatus(context)
                                                }
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.btn_save_all_to_downloads),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            if (onOpenVaultForSession != null || onOpenVault != null) {
                                OutlinedButton(
                                    onClick = {
                                        folderDialogSession = null
                                        onOpenVaultForSession?.invoke(session.sessionId, true) ?: onOpenVault?.invoke()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Cất $remainingLocalCount tệp còn lại vào Kho",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { folderDialogSession = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        if (duplicateConfirmTarget != null) {
            val target = duplicateConfirmTarget!!
            val fileName = when (target) {
                is DuplicateSaveTarget.SessionTarget -> target.file.name
                is DuplicateSaveTarget.ChildFileTarget -> target.file.name
            }
            AlertDialog(
                onDismissRequest = { duplicateConfirmTarget = null },
                icon = {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                },
                title = {
                    Text(
                        text = "Lưu thêm bản sao?",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Text(
                        text = "Tệp \"$fileName\" đã có trong Tải xuống/filetransfer. Bạn có muốn lưu thêm bản sao không?",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val current = target
                            duplicateConfirmTarget = null
                            when (current) {
                                is DuplicateSaveTarget.SessionTarget -> {
                                    viewModel.exportFileToDownloads(context, current.session) { success, msg ->
                                        if (msg != null) {
                                            coroutineScope.launch { snackbarHostState.showSnackbar(msg) }
                                        }
                                        viewModel.refreshDownloadsStatus(context)
                                    }
                                }
                                is DuplicateSaveTarget.ChildFileTarget -> {
                                    viewModel.exportSingleChildFile(context, current.file, sessionId = current.sessionId) { success, msg ->
                                        if (msg != null) {
                                            coroutineScope.launch { snackbarHostState.showSnackbar(msg) }
                                        }
                                        viewModel.refreshDownloadsStatus(context)
                                    }
                                }
                            }
                        }
                    ) {
                        Text("Lưu bản sao")
                    }
                },
                dismissButton = {
                    OutlinedButton(onClick = { duplicateConfirmTarget = null }) {
                        Text("Hủy")
                    }
                },
                shape = RoundedCornerShape(16.dp)
            )
        }

        selectedDetailSession?.let { detailSession ->
            SessionDetailDialog(
                session = detailSession,
                viewModel = viewModel,
                onDismiss = { selectedDetailSession = null }
            )
        }
    }
}

@Composable
private fun HistorySessionCard(
    session: TransferSession,
    locationState: HistoryLocationState,
    vaultCount: Int = 0,
    localFilesCount: Int = 0,
    inDownloads: Boolean = false,
    onVaultAction: ((Boolean) -> Unit)? = null,
    onOpenDownloads: () -> Unit = {},
    onClick: () -> Unit,
    onOpenFile: () -> Unit,
    onSaveToDownloads: () -> Unit
) {
    val dateFormatter = remember { SimpleDateFormat("HH:mm dd/MM/yyyy", Locale.getDefault()) }
    val dateText = try {
        dateFormatter.format(Date(session.startedAt))
    } catch (_: Throwable) {
        "N/A"
    }

    val (statusText, statusColor) = when (session.status) {
        SessionStatus.COMPLETED -> stringResource(R.string.history_status_completed) to LanBadgeColor
        SessionStatus.PARTIALLY_COMPLETED -> stringResource(R.string.history_status_partially_completed) to Color(0xFF1976D2)
        SessionStatus.EXPIRED -> stringResource(R.string.history_status_expired) to SecurityWarningColor
        SessionStatus.CANCELLED -> stringResource(R.string.history_status_cancelled) to MaterialTheme.colorScheme.outline
        SessionStatus.FAILED -> stringResource(R.string.history_status_failed) to MaterialTheme.colorScheme.error
        else -> stringResource(R.string.history_status_in_progress) to MaterialTheme.colorScheme.primary
    }

    val isBatch = session.transferType == TransferType.BATCH_FILES
    val channelText = if (session.channel.isLan) {
        stringResource(R.string.history_channel_lan)
    } else {
        stringResource(R.string.history_channel_relay)
    }

    val summary = remember(session.manifestJson, session.tempFilePath, session.transferType) {
        HistoryViewModel.resolveDisplaySummary(session)
    }
    val isMultiFile = summary.isMultiFile || isBatch
    val fileName = summary.title.ifBlank {
        if (isMultiFile) stringResource(R.string.history_default_batch_name)
        else stringResource(R.string.history_default_file_name)
    }
    val metaSubtitle = if (!summary.subtitleDetail.isNullOrBlank()) {
        "${summary.subtitleDetail} • ${formatFileSize(session.totalBytes)} • $dateText"
    } else {
        "${formatFileSize(session.totalBytes)} • $dateText"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            // Hàng 1: Icon tệp + Tên tệp + Badge trạng thái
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
                            imageVector = if (isMultiFile) Icons.Default.Folder else getFileIcon(fileName),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = metaSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Status Badge
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = statusColor.copy(alpha = 0.15f),
                    modifier = Modifier.padding(start = 6.dp)
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Hàng 2: Thông tin Thiết bị đối tác + Kênh truyền
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val defaultPeer = if (session.direction.isSender) {
                    if (session.status == SessionStatus.COMPLETED) "Thiết bị nhận" else "Chờ thiết bị nhận..."
                } else {
                    "Thiết bị gửi"
                }
                val peerName = session.peerDeviceModel.ifBlank { defaultPeer }
                Text(
                    text = stringResource(R.string.history_peer_label, peerName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = if (session.channel.isLan) LanBadgeColor.copy(alpha = 0.12f) else RelayBadgeColor.copy(alpha = 0.12f)
                ) {
                    Text(
                        text = channelText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (session.channel.isLan) LanBadgeColor else RelayBadgeColor,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            if (session.direction.isReceiver && (session.status == SessionStatus.COMPLETED || session.status == SessionStatus.PARTIALLY_COMPLETED)) {
                Spacer(modifier = Modifier.height(8.dp))
                val spec = when (locationState) {
                    HistoryLocationState.IN_VAULT -> LocationBadgeSpec(
                        bg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        fg = MaterialTheme.colorScheme.onPrimaryContainer,
                        icon = Icons.Default.Lock,
                        text = if (vaultCount > 1) "$vaultCount tệp trong Kho bảo mật" else "Trong Kho bảo mật"
                    )
                    HistoryLocationState.MIXED_BATCH -> LocationBadgeSpec(
                        bg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        fg = MaterialTheme.colorScheme.onPrimaryContainer,
                        icon = Icons.Default.Lock,
                        text = "$vaultCount tệp trong Kho • $localFilesCount trong ứng dụng"
                    )
                    HistoryLocationState.IN_DOWNLOADS -> LocationBadgeSpec(
                        bg = LanBadgeColor.copy(alpha = 0.14f),
                        fg = LanBadgeColor,
                        icon = Icons.Default.Folder,
                        text = "Đã chuyển ra Tải xuống"
                    )
                    HistoryLocationState.IN_APP -> LocationBadgeSpec(
                        bg = MaterialTheme.colorScheme.surfaceVariant,
                        fg = MaterialTheme.colorScheme.onSurfaceVariant,
                        icon = Icons.Default.InsertDriveFile,
                        text = if (inDownloads) "Trong ứng dụng • Đã lưu bản sao ở Tải xuống" else "Trong ứng dụng"
                    )
                    HistoryLocationState.MISSING -> LocationBadgeSpec(
                        bg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                        fg = MaterialTheme.colorScheme.onErrorContainer,
                        icon = Icons.Default.DeleteOutline,
                        text = "Tệp đã bị xóa khỏi thiết bị"
                    )
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = spec.bg
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = spec.icon,
                            contentDescription = null,
                            tint = spec.fg,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = spec.text,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = spec.fg
                        )
                    }
                }
            }

            // Hàng 3: Các nút hành động khớp 100% với vị trí thực tế (chỉ cho phiên nhận đã hoàn tất)
            if (session.direction.isReceiver && (session.status == SessionStatus.COMPLETED || session.status == SessionStatus.PARTIALLY_COMPLETED)) {
                Spacer(modifier = Modifier.height(12.dp))
                when (locationState) {
                    HistoryLocationState.IN_VAULT -> {
                        if (onVaultAction != null) {
                            FilledTonalButton(
                                onClick = { onVaultAction(false) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.vault_open_in_vault), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                        }
                    }
                    HistoryLocationState.IN_DOWNLOADS -> {
                        OutlinedButton(
                            onClick = onOpenDownloads,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.vault_open_downloads), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                    }
                    HistoryLocationState.MIXED_BATCH -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = onOpenFile,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Xem danh sách", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                            if (onVaultAction != null) {
                                OutlinedButton(
                                    onClick = { onVaultAction(true) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Cất $localFilesCount còn lại", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                }
                            }
                        }
                    }
                    HistoryLocationState.IN_APP -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val openBtnText = if (isBatch || localFilesCount > 1) "Xem danh sách" else stringResource(R.string.history_btn_open)
                            val saveBtnText = if (isBatch || localFilesCount > 1) "Lưu tất cả" else stringResource(R.string.history_btn_save_download)

                            FilledTonalButton(
                                onClick = onOpenFile,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(openBtnText, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }

                            OutlinedButton(
                                onClick = onSaveToDownloads,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(saveBtnText, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                        }
                        if (onVaultAction != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = { onVaultAction(true) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.vault_move), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                        }
                    }
                    HistoryLocationState.MISSING -> Unit
                }
            }
        }
    }
}

@Composable
private fun SessionDetailDialog(
    session: TransferSession,
    viewModel: HistoryViewModel,
    onDismiss: () -> Unit
) {
    val receivers by viewModel.observeSessionReceivers(session.sessionId).collectAsState(initial = emptyList())
    val summary = remember(session.manifestJson, session.tempFilePath, session.transferType) {
        HistoryViewModel.resolveDisplaySummary(session)
    }
    val dateFormatter = remember { SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.history_session_detail_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Mã tham chiếu
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Mã tham chiếu:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = session.sessionId.take(16) + "...",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Trạng thái
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Trạng thái:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = when (session.status) {
                            SessionStatus.COMPLETED -> stringResource(R.string.history_status_completed)
                            SessionStatus.PARTIALLY_COMPLETED -> stringResource(R.string.history_status_partially_completed)
                            SessionStatus.EXPIRED -> stringResource(R.string.history_status_expired)
                            SessionStatus.CANCELLED -> stringResource(R.string.history_status_cancelled)
                            SessionStatus.FAILED -> stringResource(R.string.history_status_failed)
                            else -> stringResource(R.string.history_status_in_progress)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Cách kết nối & Chiều
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Cách kết nối & Chiều:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = "${if (session.channel.isLan) "Wi-Fi nội bộ" else "Qua Internet"} • ${if (session.direction.isSender) "Đã gửi" else "Đã nhận"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // Thiết bị đối tác hoặc giới hạn máy nhận theo chiều chia sẻ
                if (session.direction.isSender) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Giới hạn máy nhận:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = "${session.maxReceivers} máy",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.history_detail_sender_device),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = session.peerDeviceModel.ifBlank { "Thiết bị gửi" },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Dung lượng
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Dung lượng:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = if (summary.items.size > 1 && !summary.subtitleDetail.isNullOrBlank()) {
                            "${summary.items.size} tệp (${summary.subtitleDetail}) • ${formatFileSize(session.totalBytes)}"
                        } else {
                            formatFileSize(session.totalBytes)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // Lý do đóng phiên nếu có
                if (!session.closeReason.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Lý do đóng:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = session.closeReason ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Thời gian bắt đầu
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Bắt đầu:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = runCatching { dateFormatter.format(Date(session.startedAt)) }.getOrDefault("N/A"),
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if ((session.completedAt ?: 0L) > 0L) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Kết thúc:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = runCatching { dateFormatter.format(Date(session.completedAt ?: 0L)) }.getOrDefault("N/A"),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                if (summary.items.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.history_detail_files_list, summary.items.size),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    summary.items.forEach { item ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = getFileIcon(item.name, item.mimeType),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = formatFileSize(item.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                if (session.direction.isSender) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.history_detail_receivers_list),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )

                    if (receivers.isEmpty()) {
                        Text(
                            text = stringResource(R.string.history_detail_no_receivers),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        receivers.forEach { recv ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                )
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = recv.deviceModel.ifBlank { "Thiết bị nhận" },
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                        val (badgeText, badgeColor) = when (recv.status) {
                                            SessionReceiverStatus.COMPLETED -> "Đã nhận xong" to LanBadgeColor
                                            SessionReceiverStatus.TRANSFERRING -> "Đang nhận" to MaterialTheme.colorScheme.primary
                                            SessionReceiverStatus.WAITING_APPROVAL -> "Chờ xác nhận" to SecurityWarningColor
                                            SessionReceiverStatus.DISCONNECTED -> "Đã mất kết nối" to MaterialTheme.colorScheme.outline
                                            SessionReceiverStatus.REJECTED -> "Đã từ chối" to MaterialTheme.colorScheme.error
                                            SessionReceiverStatus.REVOKED -> "Đã dừng gửi" to MaterialTheme.colorScheme.error
                                            SessionReceiverStatus.FAILED -> "Không gửi được" to MaterialTheme.colorScheme.error
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = badgeColor.copy(alpha = 0.15f)
                                        ) {
                                            Text(
                                                text = badgeText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = badgeColor,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "Mã: ${recv.receiverFingerprint.take(12)}... • Kênh: ${if (recv.channel.isLan) "LAN" else "Relay"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "Đã tải: ${formatFileSize(recv.bytesTransferred)} / ${formatFileSize(recv.totalBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Đóng")
            }
        },
        shape = RoundedCornerShape(16.dp)
    )
}

