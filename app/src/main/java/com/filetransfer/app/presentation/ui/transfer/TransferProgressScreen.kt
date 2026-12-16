package com.filetransfer.app.presentation.ui.transfer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.fragment.app.FragmentActivity
import com.filetransfer.app.R
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.security.sanitizer.FileRiskAssessment
import com.filetransfer.app.core.security.sanitizer.FileRiskInspector
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.VaultFileState
import com.filetransfer.app.domain.model.VaultFileSummary
import com.filetransfer.app.presentation.ui.components.FileRiskWarningDialog
import com.filetransfer.app.presentation.ui.components.formatFileSize
import com.filetransfer.app.presentation.ui.components.getFileIcon
import com.filetransfer.app.presentation.ui.mapper.UiErrorMapper
import com.filetransfer.app.presentation.ui.theme.LanBadgeColor
import com.filetransfer.app.presentation.ui.theme.RelayBadgeColor
import com.filetransfer.app.presentation.ui.theme.SecurityWarningColor
import com.filetransfer.app.presentation.viewmodel.FileStorageState
import com.filetransfer.app.presentation.viewmodel.ReceivedFileInfo
import com.filetransfer.app.presentation.viewmodel.TransferViewModel
import java.io.File

/**
 * Màn hình theo dõi tiến trình truyền tệp tốc độ cao P2P (FR-TRF-01, FR-TRF-02, FR-MOB-02).
 * Tích hợp điều tiết 100ms (NFR-PERF-03) và mở tệp an toàn bằng sinh trắc học vân tay.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferProgressScreen(
    sessionId: String,
    viewModel: TransferViewModel,
    onBackClick: () -> Unit,
    onReturnHome: () -> Unit = onBackClick,
    onOpenVault: ((Boolean) -> Unit)? = null,
    onRetryConnection: (() -> Unit)? = null,
    onStopWaiting: (() -> Unit)? = null,
    onCancelTransfer: (() -> Unit)? = null,
    vaultCount: Int = 0,
    vaultSessionFiles: List<VaultFileSummary> = emptyList()
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var showCancelDialog by remember { mutableStateOf(false) }
    var biometricFeedbackMessage by remember { mutableStateOf<String?>(null) }
    var exportFeedbackMessage by remember { mutableStateOf<String?>(null) }
    val hasActiveTransferFlow = uiState.state == TransferEngineState.WAITING_APPROVAL ||
        uiState.state == TransferEngineState.CONNECTING ||
        uiState.state == TransferEngineState.HANDSHAKING ||
        uiState.state == TransferEngineState.TRANSFERRING ||
        uiState.state == TransferEngineState.PAUSED ||
        uiState.state == TransferEngineState.RECONNECTING ||
        uiState.state == TransferEngineState.VERIFYING

    BackHandler(enabled = hasActiveTransferFlow) {
        showCancelDialog = true
    }

    LaunchedEffect(vaultSessionFiles, uiState.state) {
        viewModel.syncVaultAndDiskState(context, vaultSessionFiles)
    }

    val channelColor = if (uiState.channel == TransferChannel.DIRECT_LAN) LanBadgeColor else RelayBadgeColor

    if (uiState.isWaitingManifestRiskConfirm && uiState.pendingRiskyManifestFiles.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            icon = {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.risk_manifest_dialog_title),
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.risk_manifest_dialog_desc),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    androidx.compose.material3.Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            uiState.pendingRiskyManifestFiles.take(5).forEach { fileName ->
                                Text(
                                    text = "• $fileName",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (uiState.pendingRiskyManifestFiles.size > 5) {
                                Text(
                                    text = "... (+${uiState.pendingRiskyManifestFiles.size - 5})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.risk_manifest_dialog_advice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmManifestRiskProceed(true) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.btn_risk_manifest_proceed))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { viewModel.confirmManifestRiskProceed(false) }) {
                    Text(stringResource(R.string.btn_risk_manifest_cancel))
                }
            },
            shape = RoundedCornerShape(16.dp)
        )
    }

    // Đã gỡ hộp thoại SAS chặn luồng (ADR-11 [11D])

    if (showCancelDialog) {
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            title = { Text(stringResource(R.string.dialog_cancel_title)) },
            text = { Text(stringResource(R.string.dialog_cancel_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        showCancelDialog = false
                        if (onCancelTransfer != null) {
                            onCancelTransfer()
                        } else {
                            viewModel.cancelSession(sessionId)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.btn_confirm_cancel))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showCancelDialog = false }) {
                    Text(stringResource(R.string.btn_keep_transfer))
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_transfer_progress)) },
                navigationIcon = {
                    IconButton(onClick = {
                        if (hasActiveTransferFlow) {
                            showCancelDialog = true
                        } else {
                            onBackClick()
                        }
                    }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Phần 1: Tên tệp & Đối tác phần cứng
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = uiState.fileName.ifBlank { stringResource(com.filetransfer.app.R.string.history_default_file_name) },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(6.dp))

                if (uiState.peerDeviceModel.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhoneAndroid,
                            contentDescription = "Đối tác",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Thiết bị gửi: ${uiState.peerDeviceModel}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                if (uiState.state != TransferEngineState.COMPLETED &&
                    uiState.totalItems > 1 &&
                    !uiState.currentItemName.isNullOrBlank()
                ) {
                    Text(
                        text = "Đang nhận tệp ${uiState.currentItemIndex}/${uiState.totalItems}: ${uiState.currentItemName}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }

            // Phần 2: Đồng hồ tròn biểu thị % tiến trình & tốc độ
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .sizeIn(minWidth = 180.dp, maxWidth = 240.dp, minHeight = 180.dp, maxHeight = 240.dp)
                    .size(220.dp)
            ) {
                CircularProgressIndicator(
                    progress = { uiState.progressPercent },
                    modifier = Modifier.fillMaxSize(),
                    strokeWidth = 14.dp,
                    color = when {
                        uiState.state == TransferEngineState.COMPLETED -> LanBadgeColor
                        uiState.state == TransferEngineState.PAUSED ||
                            uiState.state == TransferEngineState.RECONNECTING ||
                            (uiState.state == TransferEngineState.FAILED && uiState.canRetryConnection) -> SecurityWarningColor
                        uiState.state == TransferEngineState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.primary
                    },
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 16.dp)
                ) {
                    when (uiState.state) {
                        TransferEngineState.WAITING_APPROVAL -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(52.dp),
                                color = MaterialTheme.colorScheme.primary,
                                strokeWidth = 4.dp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.transfer_status_waiting_approval),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.Center
                            )
                        }
                        TransferEngineState.RECONNECTING -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(36.dp),
                                color = SecurityWarningColor,
                                strokeWidth = 3.dp
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "${(uiState.progressPercent * 100).toInt()}%",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.ExtraBold
                            )
                            Text(
                                text = stringResource(
                                    if (uiState.isLocalNetworkOffline) R.string.receiver_offline_title
                                    else R.string.transfer_status_reconnecting
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = SecurityWarningColor,
                                textAlign = TextAlign.Center
                            )
                        }
                        TransferEngineState.VERIFYING -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(44.dp),
                                color = MaterialTheme.colorScheme.primary,
                                strokeWidth = 4.dp
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "100%",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.ExtraBold
                            )
                            Text(
                                text = stringResource(R.string.transfer_status_verifying_detail),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.Center
                            )
                        }
                        TransferEngineState.PAUSED -> {
                            Icon(
                                imageVector = Icons.Default.Pause,
                                contentDescription = null,
                                tint = SecurityWarningColor,
                                modifier = Modifier.size(38.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "${(uiState.progressPercent * 100).toInt()}%",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.ExtraBold
                            )
                            Text(
                                text = stringResource(
                                    if (uiState.isPausedBySender) R.string.receiver_paused_by_sender_short
                                    else R.string.receiver_paused_by_self_short
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = SecurityWarningColor,
                                textAlign = TextAlign.Center
                            )
                        }
                        TransferEngineState.COMPLETED -> {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = LanBadgeColor,
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Đã nhận xong",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = LanBadgeColor
                            )
                            if (uiState.durationText.isNotBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = uiState.durationText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        TransferEngineState.FAILED -> {
                            if (uiState.canRetryConnection) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = SecurityWarningColor,
                                    modifier = Modifier.size(44.dp)
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "${(uiState.progressPercent * 100).toInt()}%",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.ExtraBold
                                )
                                Text(
                                    text = stringResource(
                                        if (uiState.isLocalNetworkOffline) R.string.receiver_offline_title
                                        else R.string.receiver_sender_disconnected_title
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = SecurityWarningColor,
                                    textAlign = TextAlign.Center
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Error,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(56.dp)
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Không nhận được tệp",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                        TransferEngineState.CANCELLED -> {
                            Icon(
                                imageVector = Icons.Default.Cancel,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Đã hủy",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                        else -> {
                            Text(
                                text = "${(uiState.progressPercent * 100).toInt()}%",
                                style = MaterialTheme.typography.headlineLarge,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 42.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = formatSpeed(uiState.speedBytesPerSec),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Phần 3: Thống kê dung lượng & Trạng thái chi tiết
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Đã nhận:",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${formatFileSize(uiState.transferredBytes)} / ${formatFileSize(uiState.totalBytes)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Trạng thái:",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = formatTransferState(
                                uiState.state,
                                uiState.canRetryConnection,
                                uiState.isPausedBySender,
                                uiState.isLocalNetworkOffline
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = when {
                                uiState.state == TransferEngineState.COMPLETED -> LanBadgeColor
                                uiState.state == TransferEngineState.PAUSED ||
                                    uiState.state == TransferEngineState.RECONNECTING ||
                                    (uiState.state == TransferEngineState.FAILED && uiState.canRetryConnection) -> SecurityWarningColor
                                uiState.state == TransferEngineState.FAILED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.primary
                            }
                        )
                    }

                    if (uiState.state == TransferEngineState.TRANSFERRING ||
                        uiState.state == TransferEngineState.PAUSED ||
                        uiState.state == TransferEngineState.RECONNECTING
                    ) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Còn khoảng:",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = when (uiState.state) {
                                    TransferEngineState.PAUSED -> if (uiState.isPausedBySender) {
                                        "Chờ người gửi tiếp tục"
                                    } else {
                                        "Bạn đang tạm dừng"
                                    }
                                    TransferEngineState.RECONNECTING -> if (uiState.isLocalNetworkOffline) {
                                        "Đang chờ có mạng..."
                                    } else {
                                        "Đang chờ kết nối..."
                                    }
                                    else -> formatEta(uiState.etaSeconds)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    if (uiState.state == TransferEngineState.COMPLETED && uiState.durationText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Thời gian nhận:",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = uiState.durationText,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        if (uiState.averageSpeedBytesPerSec > 0) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Tốc độ trung bình:",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = formatSpeed(uiState.averageSpeedBytesPerSec),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Kênh truyền:",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (uiState.channel == TransferChannel.DIRECT_LAN) "Trực tiếp qua mạng Wi-Fi" else "Qua Internet",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = channelColor
                        )
                    }

                    if (uiState.state == TransferEngineState.PAUSED && uiState.isPausedBySender) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = SecurityWarningColor.copy(alpha = 0.14f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.receiver_paused_by_sender_notice),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    val isReconnecting = uiState.state == TransferEngineState.RECONNECTING
                    val isRetryableFail = uiState.state == TransferEngineState.FAILED && uiState.canRetryConnection
                    if (isReconnecting || !uiState.errorMessage.isNullOrBlank() || !uiState.errorCode.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        val rawMsg = uiState.errorMessage?.trim().orEmpty()
                        val isTechnicalRawMsg = rawMsg.isBlank() ||
                            rawMsg.startsWith("0x", ignoreCase = true) ||
                            rawMsg.startsWith("ERR_", ignoreCase = true)
                        val localizedError = when {
                            !isTechnicalRawMsg -> rawMsg
                            uiState.errorCode == null || uiState.errorCode == ErrorCode.ERR_SYSTEM_EXCEPTION ->
                                rawMsg.ifBlank { if (isReconnecting) "Đang tìm lại kết nối tới máy gửi..." else stringResource(R.string.err_unknown) }
                            else ->
                                UiErrorMapper.getLocalizedMessageFromCode(context, uiState.errorCode!!, rawMsg)
                        }
                        if (isReconnecting || isRetryableFail) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = SecurityWarningColor.copy(alpha = 0.14f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = if (uiState.transferredBytes > 0L) {
                                            "Đã giữ an toàn ${formatFileSize(uiState.transferredBytes)}. Không mất dữ liệu đã tải."
                                        } else {
                                            "Kết nối tạm thời gián đoạn."
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = SecurityWarningColor
                                    )
                                    Text(
                                        text = if ((isRetryableFail || isReconnecting) && uiState.isLocalNetworkOffline) {
                                            stringResource(R.string.receiver_offline_auto_retry_hint)
                                        } else {
                                            localizedError
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = localizedError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (!isReconnecting && !isRetryableFail && uiState.errorCode != null && uiState.errorCode != localizedError) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Mã chẩn đoán: ${uiState.errorCode}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Phần 4: Nút Mở tệp an toàn hoặc Duyệt danh sách tệp (Khi đã Hoàn tất)
            if (uiState.state == TransferEngineState.COMPLETED) {
                val activity = context as? FragmentActivity
                val targetFilePath = uiState.completedFilePath
                val targetFile = if (!targetFilePath.isNullOrBlank()) File(targetFilePath) else File(context.filesDir, "${AppConstants.StorageDirectory.TRANSFERS}/${AppConstants.StorageDirectory.COMPLETED}/${uiState.fileName}")
                val targetFileExists = remember(targetFilePath, uiState.singleFileStorageState, vaultCount) { targetFile.exists() }

                if (uiState.isDirectoryOrBatch || targetFile.isDirectory) {
                    // TRƯỜNG HỢP NHIỀU TỆP (BATCH)
                    val savedCount = uiState.receivedFileList.count {
                        it.storageState == FileStorageState.SAVED_TO_PUBLIC || it.storageState == FileStorageState.SANDBOX_CLEANED
                    }
                    val vaultedBatchCount = uiState.receivedFileList.count {
                        it.storageState == FileStorageState.VAULTED
                    }.coerceAtLeast(vaultSessionFiles.count { it.state == VaultFileState.READY })
                    val totalBatchCount = uiState.receivedFileList.size

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // Header Thư mục / Gói tệp
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = uiState.fileName.ifBlank { "Danh sách tệp đã nhận" },
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "$totalBatchCount tệp tin • ${formatFileSize(uiState.totalBytes)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            // Thẻ tóm tắt tiến trình lưu trữ (Storage Summary Card)
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                )
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Đã lưu vào Tải xuống:",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = "$savedCount / $totalBatchCount tệp",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (savedCount == totalBatchCount && totalBatchCount > 0) LanBadgeColor else MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { if (totalBatchCount > 0) savedCount.toFloat() / totalBatchCount.toFloat() else 0f },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (vaultedBatchCount > 0) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "Đã cất trong Kho bảo mật:",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = "$vaultedBatchCount / $totalBatchCount tệp",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }

                            Text(
                                text = "Chạm vào từng tệp dưới đây để mở bảo mật hoặc lưu vào Downloads:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            // Danh sách các tệp con
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                uiState.receivedFileList.forEach { item ->
                                    val childExists = File(item.absolutePath).exists()
                                    val isChildInVault = item.storageState == FileStorageState.VAULTED ||
                                        (!childExists && vaultSessionFiles.any { File(it.relativePath).name == item.name })
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(10.dp),
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                        )
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = getFileIcon(item.name),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(22.dp)
                                            )
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = item.name,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        text = formatFileSize(item.sizeBytes),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                    Text(
                                                        text = when {
                                                            isChildInVault -> "• Trong Kho bảo mật"
                                                            item.storageState == FileStorageState.SAVED_TO_PUBLIC -> "• Đã lưu vào Tải xuống"
                                                            item.storageState == FileStorageState.SANDBOX_CLEANED -> "• Đã xóa bản trong ứng dụng"
                                                            else -> "• Trong ứng dụng"
                                                        },
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = when {
                                                            isChildInVault -> MaterialTheme.colorScheme.primary
                                                            item.storageState == FileStorageState.SAVED_TO_PUBLIC -> LanBadgeColor
                                                            else -> MaterialTheme.colorScheme.secondary
                                                        }
                                                    )
                                                }
                                            }

                                            if (isChildInVault && onOpenVault != null) {
                                                FilledTonalButton(
                                                    onClick = { onOpenVault(false) },
                                                    shape = RoundedCornerShape(8.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.Lock,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(4.dp))
                                                    Text("Mở", style = MaterialTheme.typography.labelSmall)
                                                }
                                            } else {
                                            // Nút mở bảo mật qua vân tay
                                            var pendingChildRisk by remember { mutableStateOf<Pair<File, FileRiskAssessment>?>(null) }
                                            pendingChildRisk?.let { (riskFile, assessment) ->
                                                FileRiskWarningDialog(
                                                    assessment = assessment,
                                                    onConfirmOpen = {
                                                        pendingChildRisk = null
                                                        if (activity != null) {
                                                            viewModel.openFileSecurely(activity, riskFile) { success, err ->
                                                                if (!success) {
                                                                    biometricFeedbackMessage = err ?: "Xác thực không thành công"
                                                                } else if (err != null) {
                                                                    biometricFeedbackMessage = err
                                                                }
                                                            }
                                                        }
                                                    },
                                                    onDismiss = { pendingChildRisk = null }
                                                )
                                            }
                                            FilledTonalButton(
                                                onClick = {
                                                    if (activity != null) {
                                                        val childFile = File(item.absolutePath)
                                                        val risk = FileRiskInspector.inspectFile(childFile)
                                                        if (risk.isRisky) {
                                                            pendingChildRisk = Pair(childFile, risk)
                                                        } else {
                                                            viewModel.openFileSecurely(activity, childFile) { success, err ->
                                                                if (!success) {
                                                                    biometricFeedbackMessage = err ?: "Xác thực không thành công"
                                                                } else if (err != null) {
                                                                    biometricFeedbackMessage = err
                                                                }
                                                            }
                                                        }
                                                    }
                                                },
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Fingerprint,
                                                    contentDescription = "Mở",
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }

                                            Spacer(modifier = Modifier.width(4.dp))

                                            // Nút lưu lẻ từng tệp (không disable khi đã lưu; bấm lại sẽ hỏi xác nhận)
                                            IconButton(
                                                onClick = {
                                                    viewModel.exportChildFileSmart(context, item, forceOverwrite = false)
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = if (item.storageState == FileStorageState.SAVED_TO_PUBLIC || item.storageState == FileStorageState.SANDBOX_CLEANED) Icons.Default.Done else Icons.Default.Download,
                                                    contentDescription = "Lưu tệp",
                                                    tint = if (item.storageState == FileStorageState.SAVED_TO_PUBLIC) LanBadgeColor else MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            }
                                        }
                                    }
                                }
                            }

                            // Nút lưu tất cả các tệp vào Downloads (Smart Idempotent)
                            val remainingToSave = totalBatchCount - savedCount
                            val actionBtnText = if (remainingToSave > 0) {
                                "Lưu tất cả vào Tải xuống ($remainingToSave tệp chưa lưu)"
                            } else {
                                "Lưu lại toàn bộ vào Tải xuống"
                            }

                            Button(
                                onClick = {
                                    viewModel.exportAllBatchSmart(context, targetFile, forceOverwriteAll = false, onlyNewFiles = false)
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(actionBtnText, fontWeight = FontWeight.Bold)
                            }

                            // Nút dọn dẹp các tệp Sandbox đã lưu an toàn
                            if (savedCount > 0) {
                                OutlinedButton(
                                    onClick = {
                                        viewModel.cleanupExportedSandboxFiles(context)
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Xóa bản trong ứng dụng ($savedCount tệp đã có ở Tải xuống)")
                                }
                            }

                            val remainingSandboxFiles = uiState.receivedFileList.count { File(it.absolutePath).exists() }
                            val hasBatchSandboxFiles = remainingSandboxFiles > 0
                            if (onOpenVault != null && (vaultCount > 0 || vaultedBatchCount > 0 || hasBatchSandboxFiles)) {
                                OutlinedButton(
                                    onClick = { onOpenVault(hasBatchSandboxFiles) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = when {
                                            !hasBatchSandboxFiles -> stringResource(R.string.vault_open_in_vault)
                                            vaultedBatchCount > 0 -> "Cất $remainingSandboxFiles tệp còn lại vào Kho"
                                            else -> stringResource(R.string.vault_move)
                                        }
                                    )
                                }
                            }

                            if (biometricFeedbackMessage != null) {
                                Text(
                                    text = biometricFeedbackMessage ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            val feedback = uiState.exportFeedbackMessage ?: exportFeedbackMessage
                            if (feedback != null) {
                                Text(
                                    text = feedback,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = LanBadgeColor,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                } else {
                    // TRƯỜNG HỢP 1 TỆP PHẲNG (SINGLE FILE)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val isMovedToVault = (vaultCount > 0 || vaultSessionFiles.isNotEmpty()) && !targetFileExists
                            if (isMovedToVault) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                            Text(
                                text = when {
                                    isMovedToVault -> "Đã bảo vệ an toàn trong Kho bảo mật"
                                    uiState.singleFileStorageState == FileStorageState.SAVED_TO_PUBLIC -> "Đã lưu vào Tải xuống/filetransfer"
                                    uiState.singleFileStorageState == FileStorageState.SANDBOX_CLEANED -> "Đã xóa bản trong ứng dụng. Bản trong Tải xuống vẫn còn."
                                    else -> "Tệp đang lưu tạm trong ứng dụng"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                textAlign = TextAlign.Center
                            )
                            if (isMovedToVault) {
                                Text(
                                    text = "Bản thường đã xóa khỏi bộ nhớ tạm. Nhập mã PIN 6 số để mở hoặc lưu ra máy.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                    textAlign = TextAlign.Center
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))

                            if (isMovedToVault) {
                                if (onOpenVault != null) {
                                    Button(
                                        onClick = { onOpenVault(false) },
                                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Lock,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(stringResource(R.string.vault_open_in_vault))
                                    }
                                }
                            } else {
                            // Nút 1: Xác thực vân tay mở tệp (Bảo mật cao)
                            var pendingSingleRisk by remember { mutableStateOf<FileRiskAssessment?>(null) }
                            pendingSingleRisk?.let { assessment ->
                                FileRiskWarningDialog(
                                    assessment = assessment,
                                    onConfirmOpen = {
                                        pendingSingleRisk = null
                                        if (activity != null) {
                                            viewModel.openFileSecurely(activity, targetFile) { success, err ->
                                                if (!success) {
                                                    biometricFeedbackMessage = err ?: "Xác thực không thành công"
                                                } else if (err != null) {
                                                    biometricFeedbackMessage = err
                                                }
                                            }
                                        }
                                    },
                                    onDismiss = { pendingSingleRisk = null }
                                )
                            }
                            val prefsManager = remember { com.filetransfer.app.core.platform.preference.AppPreferencesManager.getInstance(context) }
                            val requireBioPref by prefsManager.requireBiometricForOpen.collectAsState()
                            val canAuthBio = remember { com.filetransfer.app.core.security.biometric.BiometricAuthManager(context).canAuthenticate() }
                            val isBioRequired = requireBioPref && canAuthBio

                            Button(
                                onClick = {
                                    if (activity != null) {
                                        val risk = FileRiskInspector.inspectFile(targetFile)
                                        if (risk.isRisky) {
                                            pendingSingleRisk = risk
                                        } else {
                                            viewModel.openFileSecurely(activity, targetFile) { success, err ->
                                                if (!success) {
                                                    biometricFeedbackMessage = err ?: "Chưa mở được tệp"
                                                } else if (err != null) {
                                                    biometricFeedbackMessage = err
                                                }
                                            }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = if (isBioRequired) Icons.Default.Security else Icons.Default.Folder,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(if (isBioRequired) "Mở tệp (Cần xác nhận khóa máy)" else "Mở tệp")
                            }

                            // Tầng 2: Chọn nơi cất giữ tệp (Tải xuống vs Kho bảo mật)
                            if (targetFileExists || onOpenVault != null) {
                                Text(
                                    text = "Chọn nơi giữ tệp",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.exportSingleFileSmart(context, targetFile, forceOverwrite = false)
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = if (uiState.singleFileStorageState == FileStorageState.SAVED_TO_PUBLIC || uiState.singleFileStorageState == FileStorageState.SANDBOX_CLEANED) Icons.Default.Done else Icons.Default.Download,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = if (uiState.singleFileStorageState == FileStorageState.SAVED_TO_PUBLIC || uiState.singleFileStorageState == FileStorageState.SANDBOX_CLEANED) {
                                                "Lưu lại"
                                            } else {
                                                "Tải xuống"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1
                                        )
                                    }

                                    if (targetFileExists && onOpenVault != null) {
                                        OutlinedButton(
                                            onClick = { onOpenVault(true) },
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Lock,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = "Kho bảo mật",
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                            }

                            // Banner Gợi ý Dọn dẹp Sandbox khi tệp đã lưu ra Downloads
                            if (uiState.singleFileStorageState == FileStorageState.SAVED_TO_PUBLIC) {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "Đã lưu vào Tải xuống. Xóa bản trong ứng dụng để giải phóng ${formatFileSize(targetFile.length())}?",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            FilledTonalButton(
                                                onClick = { viewModel.cleanupExportedSandboxFiles(context) },
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Text("Xóa bản trong ứng dụng", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                }
                            }

                            if (biometricFeedbackMessage != null) {
                                Text(
                                    text = biometricFeedbackMessage ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center
                                )
                            }

                            val singleFeedback = uiState.exportFeedbackMessage ?: exportFeedbackMessage
                            if (singleFeedback != null) {
                                Text(
                                    text = singleFeedback,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = LanBadgeColor,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }

                // DIALOG 1: XÁC NHẬN TẢI LẠI TỆP TRÙNG LẶP (SINGLE FILE DUPLICATE DIALOG)
                if (uiState.showSingleDuplicateDialog) {
                    val dupFile = uiState.duplicateFileToConfirm
                    val targetName = dupFile?.name ?: uiState.fileName
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissDuplicateDialog() },
                        icon = { Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                        title = { Text("Thay thế tệp đã có?") },
                        text = {
                            Text("Tệp '$targetName' đã có trong Tải xuống/filetransfer. Bản hiện có sẽ bị thay thế.")
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    if (uiState.isDirectoryOrBatch && dupFile != null) {
                                        viewModel.exportChildFileSmart(context, dupFile, forceOverwrite = true)
                                    } else {
                                        viewModel.exportSingleFileSmart(context, targetFile, forceOverwrite = true)
                                    }
                                }
                            ) {
                                Text("Thay thế tệp")
                            }
                        },
                        dismissButton = {
                            OutlinedButton(onClick = { viewModel.dismissDuplicateDialog() }) {
                                Text("Giữ bản hiện có")
                            }
                        }
                    )
                }

                // DIALOG 2: XÁC NHẬN TẢI LẠI DANH SÁCH NHIỀU TỆP TRÙNG LẶP (BATCH DUPLICATE DIALOG)
                if (uiState.showBatchDuplicateDialog) {
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissDuplicateDialog() },
                        icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = SecurityWarningColor) },
                        title = { Text("Có ${uiState.pendingBatchDuplicates.size} tệp trùng tên") },
                        text = {
                            Text("Có ${uiState.pendingBatchDuplicates.size} tệp đã có trong Tải xuống/filetransfer. Bạn muốn chỉ lưu các tệp chưa có hay thay thế các bản hiện có?")
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    viewModel.exportAllBatchSmart(context, targetFile, forceOverwriteAll = false, onlyNewFiles = true)
                                }
                            ) {
                                Text("Chỉ lưu tệp chưa có")
                            }
                        },
                        dismissButton = {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { viewModel.dismissDuplicateDialog() }) {
                                    Text("Hủy")
                                }
                                Button(
                                    onClick = {
                                        viewModel.exportAllBatchSmart(context, targetFile, forceOverwriteAll = true, onlyNewFiles = false)
                                    }
                                ) {
                                    Text("Thay thế các tệp đã có")
                                }
                            }
                        }
                    )
                }

                // DIALOG 3: GỢI Ý DỌN DẸP BẢN SAO TẠM SANDBOX SAU KHI XUẤT HÀNG LOẠT
                if (uiState.showCleanupSuggestionDialog && uiState.isDirectoryOrBatch) {
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissCleanupDialog() },
                        icon = { Icon(Icons.Default.CheckCircle, contentDescription = null, tint = LanBadgeColor) },
                        title = { Text("Xóa bản sao trong ứng dụng?") },
                        text = {
                            val cleanSize = if (uiState.cleanableBytes > 0) formatFileSize(uiState.cleanableBytes) else formatFileSize(uiState.totalBytes)
                            val savedCount = uiState.receivedFileList.count { it.storageState == FileStorageState.SAVED_TO_PUBLIC }
                            Text("Đã lưu $savedCount tệp vào Tải xuống. Xóa bản sao trong ứng dụng để giải phóng $cleanSize? Bản trong Tải xuống vẫn còn.")
                        },
                        confirmButton = {
                            Button(
                                onClick = { viewModel.cleanupExportedSandboxFiles(context) }
                            ) {
                                Text("Xóa bản sao")
                            }
                        },
                        dismissButton = {
                            OutlinedButton(onClick = { viewModel.dismissCleanupDialog() }) {
                                Text("Giữ lại")
                            }
                        }
                    )
                }
            }

            // Phần 5: Nút điều khiển (Tạm dừng / Tiếp tục / Hủy / Quay lại)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (uiState.state) {
                    TransferEngineState.RECONNECTING -> {
                        if (onStopWaiting != null) {
                            OutlinedButton(
                                onClick = onStopWaiting,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.btn_stop_waiting))
                            }
                            Button(
                                onClick = { showCancelDialog = true },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.Cancel, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.btn_confirm_cancel))
                            }
                        } else {
                            OutlinedButton(
                                onClick = { showCancelDialog = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(imageVector = Icons.Default.Cancel, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.btn_confirm_cancel))
                            }
                        }
                    }
                    TransferEngineState.WAITING_APPROVAL,
                    TransferEngineState.CONNECTING,
                    TransferEngineState.HANDSHAKING -> {
                        OutlinedButton(
                            onClick = { showCancelDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(imageVector = Icons.Default.Cancel, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.btn_confirm_cancel))
                        }
                    }
                    TransferEngineState.TRANSFERRING -> {
                        OutlinedButton(
                            onClick = { viewModel.pauseSession(sessionId) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(imageVector = Icons.Default.Pause, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Tạm dừng")
                        }
                        Button(
                            onClick = { showCancelDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(imageVector = Icons.Default.Cancel, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.btn_confirm_cancel))
                        }
                    }
                    TransferEngineState.VERIFYING -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.5.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "Đang xác thực toàn vẹn tệp, vui lòng chờ...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                    TransferEngineState.PAUSED -> {
                        if (!uiState.isPausedBySender) {
                            Button(
                                onClick = { viewModel.resumeSession(sessionId) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_resume))
                            }
                        }
                        OutlinedButton(
                            onClick = { showCancelDialog = true },
                            modifier = if (uiState.isPausedBySender) Modifier.fillMaxWidth() else Modifier.weight(1f)
                        ) {
                            Icon(imageVector = Icons.Default.Cancel, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.btn_confirm_cancel))
                        }
                    }
                    else -> {
                        if (uiState.state == TransferEngineState.FAILED && uiState.canRetryConnection && onRetryConnection != null) {
                            OutlinedButton(
                                onClick = onReturnHome,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.btn_return_home))
                            }
                            Button(
                                onClick = onRetryConnection,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Tiếp tục nhận")
                            }
                        } else {
                            Button(
                                onClick = onReturnHome,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.btn_return_home))
                            }
                        }
                    }
                }
            }
        }
    }
}

fun formatSpeed(speedBytesPerSec: Long): String {
    if (speedBytesPerSec <= 0) return "0 KB/s"
    val mb = speedBytesPerSec / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format("%.1f MB/s", mb)
    } else {
        val kb = speedBytesPerSec / 1024.0
        String.format("%.0f KB/s", kb)
    }
}

@Composable
fun formatTransferState(
    state: TransferEngineState,
    canRetryConnection: Boolean = false,
    isPausedBySender: Boolean = false,
    isLocalNetworkOffline: Boolean = false
): String {
    return when (state) {
        TransferEngineState.IDLE -> "Sẵn sàng"
        TransferEngineState.CONNECTING -> "Đang thiết lập kết nối…"
        TransferEngineState.RECONNECTING -> if (isLocalNetworkOffline) {
            "Đang mất kết nối mạng"
        } else {
            "Đang tự động kết nối lại…"
        }
        TransferEngineState.WAITING_APPROVAL -> "Đang chờ người gửi xác nhận…"
        TransferEngineState.HANDSHAKING -> "Đang thiết lập kết nối…"
        TransferEngineState.TRANSFERRING -> "Đang nhận tệp…"
        TransferEngineState.PAUSED -> if (isPausedBySender) "Người gửi đang tạm dừng" else "Bạn đã tạm dừng"
        TransferEngineState.VERIFYING -> "Đang kiểm tra toàn vẹn…"
        TransferEngineState.COMPLETED -> "Đã nhận xong"
        TransferEngineState.FAILED -> when {
            canRetryConnection && isLocalNetworkOffline -> "Đang mất kết nối mạng"
            canRetryConnection -> "Mất kết nối với thiết bị gửi"
            else -> "Không nhận được tệp"
        }
        TransferEngineState.CANCELLED -> "Đã hủy"
    }
}

fun formatEta(seconds: Long): String {
    if (seconds <= 0L) return "Đang tính toán..."
    val mins = seconds / 60
    val secs = seconds % 60
    return if (mins > 0) {
        String.format("%d phút %02d giây", mins, secs)
    } else {
        String.format("%d giây", secs)
    }
}
