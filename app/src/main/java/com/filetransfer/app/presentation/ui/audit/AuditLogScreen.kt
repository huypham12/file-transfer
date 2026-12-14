package com.filetransfer.app.presentation.ui.audit

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.filetransfer.app.R
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.presentation.ui.theme.LanBadgeColor
import com.filetransfer.app.presentation.ui.theme.SecurityWarningColor
import com.filetransfer.app.presentation.viewmodel.AuditViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Màn hình Nhật ký hoạt động (Activity History) - FR-AUD-01 & UC-20.
 * Thiết kế theo chuẩn Modern Activity Feed thân thiện, trực quan với người dùng cuối.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuditLogScreen(
    viewModel: AuditViewModel,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.loadLogs()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_audit_log)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.loadLogs() }) {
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
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Thanh tìm kiếm
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = { viewModel.search(it) },
                placeholder = { Text(stringResource(R.string.placeholder_search_events)) },
                leadingIcon = {
                    Icon(imageVector = Icons.Default.Search, contentDescription = null)
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp)
            )

            // Bộ lọc 4 nhóm (hỗ trợ cả bấm chip lẫn lướt ngang qua lại để chuyển tab)
            val severities = listOf(
                "ALL" to stringResource(R.string.audit_filter_all),
                "INFO" to stringResource(R.string.audit_filter_info),
                "WARNING" to stringResource(R.string.audit_filter_warning),
                "ERROR" to stringResource(R.string.audit_filter_error)
            )
            val selectedPage = severities.indexOfFirst {
                it.first.equals(uiState.filterSeverity, ignoreCase = true)
            }.coerceAtLeast(0)
            val pagerState = rememberPagerState(initialPage = selectedPage) { severities.size }
            val chipRowState = rememberLazyListState()
            val coroutineScope = rememberCoroutineScope()

            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.currentPage }
                    .distinctUntilChanged()
                    .collect { page ->
                        val key = severities[page].first
                        if (!uiState.filterSeverity.equals(key, ignoreCase = true)) {
                            viewModel.filterBySeverity(key)
                        }
                        chipRowState.animateScrollToItem(page)
                    }
            }
            LaunchedEffect(selectedPage) {
                if (pagerState.targetPage != selectedPage) {
                    pagerState.animateScrollToPage(selectedPage)
                }
            }

            LazyRow(
                state = chipRowState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                itemsIndexed(severities) { index, (_, label) ->
                    FilterChip(
                        selected = pagerState.currentPage == index,
                        onClick = {
                            coroutineScope.launch { pagerState.animateScrollToPage(index) }
                        },
                        label = { Text(label) }
                    )
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { page ->
                val pageSeverity = severities[page].first
                val pageLogs = remember(uiState.logs, uiState.searchQuery, pageSeverity) {
                    AuditViewModel.filterLogs(uiState.logs, pageSeverity, uiState.searchQuery)
                }

                if (uiState.isLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (pageLogs.isEmpty()) {
                    val isFiltering = uiState.searchQuery.isNotBlank() || pageSeverity != "ALL"
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Default.Security,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = if (isFiltering) "Không tìm thấy hoạt động phù hợp" else "Chưa có hoạt động nào",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(pageLogs, key = { it.logId }) { log ->
                            AuditLogItemCard(log = log)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Card hiển thị một hoạt động theo phong cách Modern Activity Feed:
 * - Cột trái: Leading Icon Avatar 42dp nhận diện hành động nhanh bằng trực quan.
 * - Cột phải: Cấu trúc 3 tầng thông tin rõ ràng (Header -> Context -> Actionable Description).
 */
@Composable
private fun AuditLogItemCard(log: SecurityAuditLog) {
    val formatted = remember(log.details) { AuditLogFormatter.format(log.details) }

    val (statusColor, containerBgColor) = when (log.severity) {
        AuditSeverity.ERROR -> MaterialTheme.colorScheme.error to MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
        AuditSeverity.SECURITY_ALERT -> MaterialTheme.colorScheme.error to MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
        AuditSeverity.WARNING -> SecurityWarningColor to SecurityWarningColor.copy(alpha = 0.15f)
        AuditSeverity.INFO -> {
            if (log.eventType == AuditEventType.TRANSFER_COMPLETED ||
                log.eventType == AuditEventType.CHECKSUM_VERIFIED ||
                log.eventType == AuditEventType.BIOMETRIC_AUTHENTICATED
            ) {
                LanBadgeColor to LanBadgeColor.copy(alpha = 0.15f)
            } else {
                MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            }
        }
    }

    val actionIcon = when (log.eventType) {
        AuditEventType.SESSION_CREATED -> Icons.Default.Share
        AuditEventType.SESSION_APPROVED -> Icons.Default.CheckCircle
        AuditEventType.APPROVAL_MODE_CHANGED -> Icons.Default.Info
        AuditEventType.TRUSTED_DEVICE_ADDED -> Icons.Default.VerifiedUser
        AuditEventType.TRUSTED_DEVICE_REMOVED -> Icons.Default.Devices
        AuditEventType.SESSION_REJECTED -> Icons.Default.Close
        AuditEventType.DEVICE_CONNECTED -> Icons.Default.Devices
        AuditEventType.TRANSFER_STARTED -> Icons.Default.Upload
        AuditEventType.TRANSFER_COMPLETED -> Icons.Default.CheckCircle
        AuditEventType.TRANSFER_PAUSED -> Icons.Default.Pause
        AuditEventType.TRANSFER_RESUMED -> Icons.Default.PlayArrow
        AuditEventType.TRANSFER_CANCELLED -> Icons.Default.Close
        AuditEventType.CHECKSUM_VERIFIED -> Icons.Default.VerifiedUser
        AuditEventType.CHECKSUM_FAILED -> Icons.Default.Warning
        AuditEventType.STORAGE_INSUFFICIENT -> Icons.Default.SdStorage
        AuditEventType.BIOMETRIC_AUTHENTICATED -> Icons.Default.Fingerprint
        AuditEventType.BIOMETRIC_FAILED -> Icons.Default.Fingerprint
        AuditEventType.FILE_OPENED -> Icons.Default.InsertDriveFile
        AuditEventType.CONNECTION_FAILED -> Icons.Default.Error
        AuditEventType.SECURITY_ALERT -> Icons.Default.Security
        AuditEventType.CRYPTO_TAMPERING_DETECTED -> Icons.Default.Security
    }

    val dateFormatter = remember { SimpleDateFormat("HH:mm • dd/MM", Locale.getDefault()) }
    val dateText = try {
        dateFormatter.format(Date(log.timestamp))
    } catch (_: Throwable) {
        "N/A"
    }

    val actorDisplay = AuditLogFormatter.formatActorDevice(log.actorDevice)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            // Cột trái: Leading Icon Avatar 42dp
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = containerBgColor,
                modifier = Modifier.size(42.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = actionIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Cột phải: Thông tin 3 tầng phân cấp rõ ràng
            Column(
                modifier = Modifier.weight(1f)
            ) {
                // Tầng 1: Tiêu đề hành động + Thời gian
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatAuditEventType(log.eventType),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Tầng 2: Bối cảnh tệp tin hoặc đối tác (nếu có)
                if (!formatted.fileName.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.InsertDriveFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = formatted.fileName + if (actorDisplay != "Thiết bị này") " • $actorDisplay" else "",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else if (actorDisplay != "Thiết bị này") {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Thiết bị: $actorDisplay",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Tầng 3: Thông điệp mô tả thân thiện, tối đa 2 dòng
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = formatted.userMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun formatAuditEventType(eventType: AuditEventType): String {
    return when (eventType) {
        AuditEventType.SESSION_CREATED -> "Đã tạo mã nhận tệp"
        AuditEventType.SESSION_APPROVED -> "Đã cho phép nhận tệp"
        AuditEventType.APPROVAL_MODE_CHANGED -> "Đã đổi chế độ duyệt"
        AuditEventType.TRUSTED_DEVICE_ADDED -> "Đã thêm thiết bị tin cậy"
        AuditEventType.TRUSTED_DEVICE_REMOVED -> "Đã gỡ thiết bị tin cậy"
        AuditEventType.SESSION_REJECTED -> "Đã từ chối yêu cầu nhận tệp"
        AuditEventType.DEVICE_CONNECTED -> "Thiết bị đã kết nối"
        AuditEventType.TRANSFER_STARTED -> "Đã bắt đầu truyền tệp"
        AuditEventType.TRANSFER_COMPLETED -> "Truyền tệp thành công"
        AuditEventType.TRANSFER_PAUSED -> "Đã tạm dừng truyền tệp"
        AuditEventType.TRANSFER_RESUMED -> "Đã tiếp tục truyền tệp"
        AuditEventType.TRANSFER_CANCELLED -> "Đã hủy truyền tệp"
        AuditEventType.CHECKSUM_VERIFIED -> "Đã kiểm tra tệp"
        AuditEventType.CHECKSUM_FAILED -> "Tệp nhận được không khớp"
        AuditEventType.STORAGE_INSUFFICIENT -> "Không đủ dung lượng"
        AuditEventType.BIOMETRIC_AUTHENTICATED -> "Xác thực bảo mật"
        AuditEventType.BIOMETRIC_FAILED -> "Lỗi xác thực bảo mật"
        AuditEventType.FILE_OPENED -> "Mở tệp"
        AuditEventType.CONNECTION_FAILED -> "Lỗi kết nối mạng"
        AuditEventType.SECURITY_ALERT -> "Cảnh báo bảo mật"
        AuditEventType.CRYPTO_TAMPERING_DETECTED -> "Không xác minh được dữ liệu nhận"
    }
}
