package com.filetransfer.app.presentation.ui.sender

import androidx.activity.compose.BackHandler
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.outlined.VerifiedUser
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.filetransfer.app.R
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.share.ShareCodeHelper
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.presentation.ui.components.ErrorBanner
import com.filetransfer.app.presentation.ui.components.ManualApprovalDialog
import com.filetransfer.app.presentation.ui.components.formatFileSize
import com.filetransfer.app.presentation.ui.theme.SecurityWarningColor
import com.filetransfer.app.presentation.viewmodel.ReceiverTransferStatus
import com.filetransfer.app.presentation.viewmodel.SenderViewModel
import kotlinx.coroutines.launch

/**
 * Màn hình kết xuất mã QR động độ phân giải cao và điều khiển phiên 1-N (FR-SND-03, FR-SND-04).
 * Tuân thủ SDD Mục 4.2.1 (QrDisplayScreen).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrDisplayScreen(
    sessionId: String,
    viewModel: SenderViewModel,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    var showStopConfirmDialog by remember { mutableStateOf(false) }
    val hasActiveOrPausedReceivers = uiState.connectedDevices.any { dev ->
        val st = uiState.receiverProgressMap[dev.fingerprint]?.status
        st == ReceiverTransferStatus.TRANSFERRING ||
            st == ReceiverTransferStatus.CONNECTING ||
            st == ReceiverTransferStatus.PAUSED ||
            st == ReceiverTransferStatus.VERIFYING
    }

    BackHandler(enabled = hasActiveOrPausedReceivers) {
        showStopConfirmDialog = true
    }

    // Bật hộp thoại phê duyệt thủ công khi có máy nhận xin kết nối
    uiState.pendingApprovalDevice?.let { device ->
        ManualApprovalDialog(
            device = device,
            onApprove = { trustForFuture, alias ->
                viewModel.approvePendingDevice(
                    device = device,
                    accept = true,
                    trustForFuture = trustForFuture,
                    alias = alias
                )
            },
            onReject = { viewModel.approvePendingDevice(device, false) }
        )
    }

    // Đã bỏ hộp thoại chặn SAS (ADR-11 [11D]); kênh Relay sử dụng TLS mTLS + QR Certificate Pinning

    if (showStopConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showStopConfirmDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.dialog_stop_sharing_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.dialog_stop_sharing_message, uiState.connectedDevices.size),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showStopConfirmDialog = false
                        viewModel.stopSharingSession { onBackClick() }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.action_stop_confirm))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showStopConfirmDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
            shape = RoundedCornerShape(16.dp)
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_qr_display)) },
                navigationIcon = {
                    IconButton(onClick = {
                        if (hasActiveOrPausedReceivers) {
                            showStopConfirmDialog = true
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
        },
        bottomBar = {
            Surface(
                shadowElevation = 8.dp,
                color = MaterialTheme.colorScheme.surface
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    val hasActiveReceivers = uiState.connectedDevices.any { dev ->
                        val info = uiState.receiverProgressMap[dev.fingerprint]
                        val st = info?.status
                        st == ReceiverTransferStatus.TRANSFERRING ||
                            st == ReceiverTransferStatus.CONNECTING ||
                            st == ReceiverTransferStatus.PAUSED ||
                            st == ReceiverTransferStatus.VERIFYING ||
                            (st == ReceiverTransferStatus.FAILED && info.isRetryableDisconnect)
                    }
                    val canPauseOrResume = uiState.isPausedBySender || uiState.connectedDevices.any { dev ->
                        val st = uiState.receiverProgressMap[dev.fingerprint]?.status
                        st == ReceiverTransferStatus.TRANSFERRING || st == ReceiverTransferStatus.PAUSED
                    }
                    val isSenderPaused = uiState.isPausedBySender
                    val completedCount = uiState.connectedDevices.count { dev ->
                        uiState.receiverProgressMap[dev.fingerprint]?.status == ReceiverTransferStatus.COMPLETED
                    }
                    val allCompleted = uiState.maxReceivers > 0 && completedCount >= uiState.maxReceivers && !hasActiveReceivers

                    if (uiState.isQrExpired && !hasActiveReceivers) {
                        Button(
                            onClick = {
                                viewModel.stopSharingSession { onBackClick() }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Quay lại để tạo mã mới",
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Quay lại để tạo mã mới",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else if (allCompleted) {
                        Button(
                            onClick = {
                                viewModel.stopSharingSession { onBackClick() }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2E7D32)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "Kết thúc chia sẻ",
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Kết thúc chia sẻ",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else if (canPauseOrResume) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.togglePauseResume() },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = if (isSenderPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(
                                        if (isSenderPaused) R.string.sender_resume_all else R.string.sender_pause_all
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Button(
                                onClick = { showStopConfirmDialog = true },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.StopCircle,
                                    contentDescription = stringResource(R.string.sender_stop_sharing),
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.sender_stop_sharing),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    } else {
                        Button(
                            onClick = {
                                if (hasActiveReceivers) {
                                    showStopConfirmDialog = true
                                } else {
                                    viewModel.stopSharingSession { onBackClick() }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.StopCircle,
                                contentDescription = stringResource(R.string.sender_stop_sharing),
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.sender_stop_sharing),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        },
        modifier = modifier
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val activeError = uiState.errorResId?.let { resId ->
                if (resId == R.string.err_unknown && !uiState.errorMessage.isNullOrBlank()) {
                    uiState.errorMessage
                } else {
                    stringResource(resId)
                }
            } ?: uiState.errorMessage
            if (activeError != null) {
                ErrorBanner(
                    message = activeError,
                    onDismiss = { viewModel.clearError() }
                )
            }

            // Card Mã QR trung tâm
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                modifier = Modifier.size(280.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val qrBitmap = uiState.qrBitmap
                    if (qrBitmap != null) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = stringResource(R.string.title_qr_display),
                            modifier = Modifier
                                .fillMaxSize()
                                .then(if (uiState.isQrExpired) Modifier.alpha(0.18f) else Modifier)
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.sender_qr_rendering),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (uiState.isQrExpired) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                            shadowElevation = 4.dp,
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.AccessTime,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(8.dp)
                                    )
                                }
                                Text(
                                    text = "Mã đã hết hạn",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center
                                )
                                val hasActive = uiState.connectedDevices.any { dev ->
                                    val info = uiState.receiverProgressMap[dev.fingerprint]
                                    val st = info?.status
                                    st == ReceiverTransferStatus.TRANSFERRING ||
                                        st == ReceiverTransferStatus.CONNECTING ||
                                        st == ReceiverTransferStatus.PAUSED ||
                                        st == ReceiverTransferStatus.VERIFYING ||
                                        (st == ReceiverTransferStatus.FAILED && info.isRetryableDisconnect)
                                }
                                Text(
                                    text = if (hasActive) {
                                        "Không nhận thêm thiết bị mới. Các thiết bị đang nhận vẫn tiếp tục được phục vụ."
                                    } else {
                                        "Không nhận thêm thiết bị mới."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }

            // Đồng hồ đếm ngược TTL
            val ttl = uiState.remainingTtlSeconds
            val minutes = ttl / 60
            val seconds = ttl % 60
            val ttlProgress = (ttl / uiState.selectedTtlSeconds.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.AccessTime,
                            contentDescription = null,
                            tint = if (ttl < 60) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (uiState.isQrExpired) "Đã hết hạn hiệu lực mã QR" else stringResource(R.string.sender_ttl_countdown, minutes, seconds),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (ttl < 60) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { if (uiState.isQrExpired) 0f else ttlProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = if (ttl < 60) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            }

            // Thẻ Chia sẻ mã văn bản (Dành cho người ở xa / qua Zalo, Telegram)
            val sharePayload = uiState.qrPayload
            if (sharePayload != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Key,
                                    contentDescription = "Mã chia sẻ",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(6.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.label_share_code),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Hiển thị mã dạng xem trước có rút gọn
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val fullCode = sharePayload.toQrString()
                            val displayCode = if (fullCode.length > 40) "${fullCode.take(36)}..." else fullCode
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Text(
                                    text = displayCode,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // Hai nút hành động: Sao chép mã & Chia sẻ qua tin nhắn
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            val copySnackMsg = stringResource(R.string.sender_share_code_copied)
                            FilledTonalButton(
                                onClick = {
                                    val fullCode = sharePayload.toQrString()
                                    val sysClipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    if (sysClipboard != null) {
                                        val clip = android.content.ClipData.newPlainText("FileTransfer Share Code", fullCode)
                                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                            clip.description.extras = android.os.PersistableBundle().apply {
                                                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                            }
                                        }
                                        sysClipboard.setPrimaryClip(clip)
                                    } else {
                                        clipboardManager.setText(AnnotatedString(fullCode))
                                    }
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(copySnackMsg)
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.btn_copy_code),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            val shareSheetTitle = stringResource(R.string.sender_share_sheet_title)
                            FilledTonalButton(
                                onClick = {
                                    val message = ShareCodeHelper.formatShareMessage(sharePayload)
                                    val sendIntent = Intent().apply {
                                        action = Intent.ACTION_SEND
                                        putExtra(Intent.EXTRA_TEXT, message)
                                        type = "text/plain"
                                    }
                                    val chooser = Intent.createChooser(sendIntent, shareSheetTitle)
                                    context.startActivity(chooser)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Share,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.btn_share_message),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Thẻ chi tiết phiên chia sẻ
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.title_channel_details),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.label_file_size, ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        val displayFileCount = uiState.qrPayload?.itemCount
                            ?: uiState.selectedSources.size.takeIf { it > 0 }
                            ?: uiState.selectedFiles.size
                        Text(
                            text = "$displayFileCount tệp (${formatFileSize(uiState.totalBytes)})",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1.2f)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.sender_approval_mode_title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (uiState.approvalMode == ApprovalMode.MANUAL_APPROVAL)
                                stringResource(R.string.sender_approval_manual_title)
                            else stringResource(R.string.sender_approval_auto_title),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1.4f)
                        )
                    }

                    val payload = uiState.qrPayload
                    if (payload != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.label_host),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${payload.senderIp}:${payload.senderPort}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.End,
                                modifier = Modifier.weight(1.2f)
                            )
                        }
                    }

                    val hasRelayBackup = uiState.isRelayAvailable && payload?.relayUrl?.isNotBlank() == true
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Kênh dự phòng Internet:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (hasRelayBackup) "Sẵn sàng" else "Chưa kết nối",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = if (hasRelayBackup) Color(0xFF2E7D32) else SecurityWarningColor,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1.2f)
                        )
                    }
                }
            }

            // Thẻ Danh sách Thiết bị Đang Tải / Đã Kết Nối
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.sender_connected_devices_title, uiState.connectedDevices.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${uiState.connectedDevices.size} / ${uiState.maxReceivers}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (uiState.isPausedBySender) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = SecurityWarningColor.copy(alpha = 0.14f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.sender_paused_session_banner),
                                style = MaterialTheme.typography.bodySmall,
                                color = SecurityWarningColor,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    }

                    if (uiState.connectedDevices.isEmpty()) {
                        Text(
                            text = stringResource(R.string.sender_no_connected_devices),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        uiState.connectedDevices.forEach { dev ->
                            val progressInfo = uiState.receiverProgressMap[dev.fingerprint]
                            val status = progressInfo?.status ?: ReceiverTransferStatus.CONNECTING

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .background(
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .padding(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val isRetryableFail = status == ReceiverTransferStatus.FAILED && progressInfo?.isRetryableDisconnect == true
                                    Surface(
                                        shape = CircleShape,
                                        color = when {
                                            status == ReceiverTransferStatus.COMPLETED -> Color(0xFFE8F5E9)
                                            status == ReceiverTransferStatus.PAUSED || isRetryableFail -> SecurityWarningColor.copy(alpha = 0.16f)
                                            status == ReceiverTransferStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
                                            else -> MaterialTheme.colorScheme.primaryContainer
                                        },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.PhoneAndroid,
                                            contentDescription = null,
                                            tint = when {
                                                status == ReceiverTransferStatus.COMPLETED -> Color(0xFF2E7D32)
                                                status == ReceiverTransferStatus.PAUSED || isRetryableFail -> SecurityWarningColor
                                                status == ReceiverTransferStatus.FAILED -> MaterialTheme.colorScheme.onErrorContainer
                                                else -> MaterialTheme.colorScheme.onPrimaryContainer
                                            },
                                            modifier = Modifier
                                                .padding(7.dp)
                                                .size(20.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    val normalizedFp = com.filetransfer.app.domain.model.TrustedDevice.normalizeFingerprint(dev.fingerprint)
                                    val trustedEntry = uiState.trustedDevicesByFingerprint[normalizedFp]
                                    val isTrustedDevice = trustedEntry != null
                                    val devName = trustedEntry?.displayName
                                        ?: com.filetransfer.app.domain.model.TrustedDevice.formatHardwareName(dev.manufacturer, dev.model)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = devName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (isTrustedDevice) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.trusted_devices_badge),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = MaterialTheme.colorScheme.secondary,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        if (trustedEntry != null && trustedEntry.alias.isNotBlank() &&
                                            !trustedEntry.alias.equals(trustedEntry.hardwareName, ignoreCase = true)
                                        ) {
                                            Text(
                                                text = trustedEntry.hardwareName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }

                                    when (status) {
                                        ReceiverTransferStatus.COMPLETED -> {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    imageVector = Icons.Default.CheckCircle,
                                                    contentDescription = "Hoàn tất",
                                                    tint = Color(0xFF2E7D32),
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Text(
                                                    text = stringResource(R.string.receiver_status_completed),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color(0xFF2E7D32),
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                        ReceiverTransferStatus.PAUSED -> {
                                            val percent = ((progressInfo?.progressPercent ?: 0f) * 100).toInt()
                                            val pauseLabel = when {
                                                progressInfo?.isPausedBySender == true && progressInfo.isPausedByReceiver ->
                                                    "Cả 2 tạm dừng • $percent%"
                                                progressInfo?.isPausedBySender == true ->
                                                    "Tạm dừng bởi bạn • $percent%"
                                                progressInfo?.isPausedByReceiver == true ->
                                                    "Máy nhận tạm dừng • $percent%"
                                                else ->
                                                    "${stringResource(R.string.receiver_status_paused)} • $percent%"
                                            }
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    imageVector = Icons.Default.Pause,
                                                    contentDescription = null,
                                                    tint = SecurityWarningColor,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Text(
                                                    text = pauseLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = SecurityWarningColor,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                        ReceiverTransferStatus.VERIFYING -> {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    imageVector = Icons.Default.VerifiedUser,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Text(
                                                    text = stringResource(R.string.receiver_status_verifying),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                        ReceiverTransferStatus.FAILED -> {
                                            val retryableFail = progressInfo?.isRetryableDisconnect == true
                                            val tint = if (retryableFail) SecurityWarningColor else MaterialTheme.colorScheme.error
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    imageVector = Icons.Default.ErrorOutline,
                                                    contentDescription = "Lỗi",
                                                    tint = tint,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Text(
                                                    text = stringResource(
                                                        if (retryableFail) R.string.receiver_status_interrupted else R.string.receiver_status_failed
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = tint,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                        ReceiverTransferStatus.TRANSFERRING -> {
                                            val percent = ((progressInfo?.progressPercent ?: 0f) * 100).toInt()
                                            val speedText = if ((progressInfo?.speedBytesPerSec ?: 0L) > 0L) {
                                                " • ${formatFileSize(progressInfo!!.speedBytesPerSec)}/s"
                                            } else ""
                                            Text(
                                                text = "$percent%$speedText",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        ReceiverTransferStatus.CONNECTING -> {
                                            Text(
                                                text = stringResource(R.string.receiver_status_connecting),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.width(6.dp))
                                    IconButton(
                                        onClick = {
                                            if (isTrustedDevice) {
                                                viewModel.untrustDevice(dev)
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar("Đã gỡ khỏi danh sách thiết bị tin cậy")
                                                }
                                            } else {
                                                viewModel.trustConnectedDevice(dev)
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar("Đã lưu vào danh sách thiết bị tin cậy")
                                                }
                                            }
                                        },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (isTrustedDevice) Icons.Default.VerifiedUser else Icons.Outlined.VerifiedUser,
                                            contentDescription = if (isTrustedDevice) "Gỡ khỏi thiết bị tin cậy" else "Lưu vào thiết bị tin cậy",
                                            tint = if (isTrustedDevice) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                            modifier = Modifier.size(17.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { viewModel.revokeReceiver(dev.fingerprint) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Dừng gửi cho thiết bị này",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }

                                if (progressInfo != null && (
                                        status == ReceiverTransferStatus.TRANSFERRING ||
                                            status == ReceiverTransferStatus.PAUSED ||
                                            status == ReceiverTransferStatus.VERIFYING ||
                                            status == ReceiverTransferStatus.COMPLETED ||
                                            status == ReceiverTransferStatus.FAILED
                                        )
                                ) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    val isRetryableFail = status == ReceiverTransferStatus.FAILED && progressInfo.isRetryableDisconnect
                                    LinearProgressIndicator(
                                        progress = {
                                            if (status == ReceiverTransferStatus.COMPLETED || status == ReceiverTransferStatus.VERIFYING) 1f
                                            else progressInfo.progressPercent
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(2.dp)),
                                        color = when {
                                            status == ReceiverTransferStatus.COMPLETED -> Color(0xFF2E7D32)
                                            status == ReceiverTransferStatus.PAUSED || isRetryableFail -> SecurityWarningColor
                                            status == ReceiverTransferStatus.FAILED -> MaterialTheme.colorScheme.error
                                            else -> MaterialTheme.colorScheme.primary
                                        }
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "${formatFileSize(progressInfo.bytesTransferred)} / ${formatFileSize(progressInfo.totalBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (status == ReceiverTransferStatus.FAILED && !progressInfo.errorMessage.isNullOrBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = progressInfo.errorMessage,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isRetryableFail) SecurityWarningColor else MaterialTheme.colorScheme.error,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
