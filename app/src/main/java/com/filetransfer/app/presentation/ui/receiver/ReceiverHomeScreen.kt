package com.filetransfer.app.presentation.ui.receiver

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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filetransfer.app.R
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.security.sanitizer.FileRiskInspector
import com.filetransfer.app.core.storage.saf.StorageDirectoryManager
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.presentation.ui.components.ErrorBanner
import com.filetransfer.app.presentation.ui.components.FileRiskBanner
import com.filetransfer.app.presentation.ui.components.formatFileSize
import com.filetransfer.app.presentation.viewmodel.ReceiverConnectionState
import com.filetransfer.app.presentation.viewmodel.ReceiverViewModel
import com.filetransfer.app.presentation.viewmodel.TransferViewModel
import java.io.File

/**
 * Màn hình xem trước siêu dữ liệu tệp và đối chiếu dung lượng đĩa trống máy nhận (FR-RCV-02, FR-RCV-03).
 * Tuân thủ SDD Mục 4.2.1 (ReceiverHomeScreen).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverHomeScreen(
    viewModel: ReceiverViewModel,
    transferViewModel: TransferViewModel? = null,
    onBackClick: () -> Unit,
    onStartTransfer: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val payload = uiState.qrPayload

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_receiver_home)) },
                navigationIcon = {
                    IconButton(onClick = {
                        viewModel.cancelDownload()
                        onBackClick()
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.cancelDownload()
                            onBackClick()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.btn_reject))
                    }

                    Button(
                        onClick = {
                            val dirManager = StorageDirectoryManager(context)
                            dirManager.ensureDirectoriesExist()
                            val tempDir = dirManager.tempRootDir
                            val targetDir = dirManager.completedRootDir
                            val sId = uiState.pendingSessionId ?: payload?.sessionId ?: "session_recv"
                            val fileName = if (payload != null && payload.fileName.isNotBlank()) {
                                if (payload.itemCount > 1 && payload.transferType == TransferType.BATCH_FILES) {
                                    "${payload.itemCount} tệp (${payload.fileName}...)"
                                } else {
                                    payload.fileName
                                }
                            } else if (payload != null && payload.itemCount > 1) {
                                "batch_${sId.take(8)}.zip"
                            } else {
                                "file_${sId.take(8)}"
                            }

                            // 1. Khởi tạo trạng thái phiên trên TransferViewModel
                            if (transferViewModel != null && payload != null) {
                                transferViewModel.initTransferSession(
                                    sessionId = sId,
                                    fileName = fileName,
                                    totalBytes = payload.totalBytes,
                                    peerDeviceModel = payload.senderDeviceModel,
                                    channel = payload.channel
                                )
                            }

                            // 2. Tạo ProgressCallback liên kết với TransferViewModel
                            val progressCallback = transferViewModel?.createTransferCallback(
                                sessionId = sId,
                                fileName = fileName
                            )

                            // 3. Bắt đầu phiên tải tệp (T1 TLS mTLS + QR Certificate Pinning — không cần hộp thoại SAS chặn)
                            viewModel.requestConnection(
                                targetDir = targetDir,
                                callback = progressCallback,
                                sasVerifier = null,
                                onConnected = { downloadedFile ->
                                    transferViewModel?.onTransferFinished(downloadedFile)
                                },
                                tempDir = tempDir
                            )

                            // 4. Chuyển hướng sang màn hình theo dõi tiến trình
                            onStartTransfer(sId)
                        },
                        enabled = uiState.isStorageSufficient && uiState.connectionState != ReceiverConnectionState.CONNECTING,
                        modifier = Modifier
                            .weight(2f)
                            .height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (uiState.connectionState == ReceiverConnectionState.CONNECTING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                                strokeWidth = 2.5.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.msg_connecting))
                        } else {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = stringResource(R.string.btn_accept_download),
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.btn_accept_download),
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
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val activeError = uiState.errorResId?.let { resId ->
                if (resId == R.string.err_unknown) {
                    stringResource(resId, uiState.errorMessage ?: "")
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

            // Card Thông tin tệp tin nhận
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(56.dp)
                    ) {
                        val isBatch = payload?.transferType == TransferType.BATCH_FILES || (payload != null && payload.itemCount > 1)
                        Icon(
                            imageVector = if (isBatch) Icons.Default.FolderZip else Icons.Default.InsertDriveFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(12.dp)
                                .size(32.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        val displayName = when {
                            payload != null && payload.itemCount > 1 -> {
                                val firstFile = payload.fileName.takeIf { it.isNotBlank() }
                                if (firstFile != null) "${payload.itemCount} tệp ($firstFile…)" else "${payload.itemCount} tệp"
                            }
                            payload != null && payload.fileName.isNotBlank() -> payload.fileName
                            else -> "Tệp được chia sẻ"
                        }
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (payload != null && payload.senderDeviceModel.isNotBlank()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Thiết bị gửi: ${payload.senderDeviceModel}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.label_file_size, formatFileSize(payload?.totalBytes ?: 0L)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // ADR-11 [11D]: Thẻ mã đối chiếu 6 số không chặn giúp đối chiếu nhanh khi nhận mã từ xa qua chat
            val optionalVerifyCode = payload?.computeOptionalVerificationCode()
            if (optionalVerifyCode != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.verify_code_card_title, optionalVerifyCode),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = stringResource(R.string.verify_code_card_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        )
                    }
                }
            }

            // Card Đo đạc bộ nhớ máy nhận (StatFs)
            val isSufficient = uiState.isStorageSufficient
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isSufficient) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    }
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isSufficient) Icons.Default.CheckCircle else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (isSufficient) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(32.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = if (isSufficient) stringResource(R.string.storage_sufficient_title) else stringResource(R.string.storage_insufficient_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isSufficient) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val storageDetailText = if (isSufficient) {
                            stringResource(R.string.storage_free_info, formatFileSize(uiState.availableBytes), formatFileSize(payload?.totalBytes ?: 0L))
                        } else {
                            val shortfallText = if (uiState.shortfallBytes > 0L) formatFileSize(uiState.shortfallBytes) else formatFileSize(payload?.totalBytes ?: 0L)
                            "Còn trống ${formatFileSize(uiState.availableBytes)}. Giải phóng thêm $shortfallText rồi thử lại."
                        }
                        Text(
                            text = storageDetailText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isSufficient) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            // Card Thông tin Mạng & Bên gửi
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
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
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Kết nối dự kiến:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val channelDisplayText = if (payload?.channel == com.filetransfer.app.domain.model.TransferChannel.RELAY_E2EE) {
                            "Qua Internet (Máy chủ trung chuyển)"
                        } else {
                            "Cùng mạng Wi-Fi (Trực tiếp)"
                        }
                        Text(
                            text = channelDisplayText,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Thiết bị gửi:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = payload?.senderDeviceModel?.ifBlank { "Thiết bị gửi" } ?: "Thiết bị gửi",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Số lượng:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = "${payload?.itemCount ?: 1} tệp • ${formatFileSize(payload?.totalBytes ?: 0L)}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}
