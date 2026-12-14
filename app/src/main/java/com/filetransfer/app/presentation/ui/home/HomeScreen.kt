package com.filetransfer.app.presentation.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filetransfer.app.R
import com.filetransfer.app.core.platform.network.AndroidNetworkMonitor
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.platform.network.NetworkType
import com.filetransfer.app.core.platform.share.ShareCodeHelper
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.presentation.ui.components.AppSettingsDialog
import com.filetransfer.app.presentation.ui.components.EnterCodeBottomSheet
import com.filetransfer.app.presentation.ui.components.SecurityInfoDialog
import com.filetransfer.app.presentation.viewmodel.ReceiverViewModel
import com.filetransfer.app.presentation.viewmodel.TransferViewModel

/**
 * Màn hình chính ứng dụng filetransfer (Chia sẻ tệp an toàn).
 * Tuân thủ SRS Mục 4.1 và SDD Mục 4.2.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    transferViewModel: TransferViewModel,
    receiverViewModel: ReceiverViewModel? = null,
    onNavigateToSend: () -> Unit,
    onNavigateToScan: () -> Unit,
    onNavigateToAudit: () -> Unit,
    onNavigateToHistory: () -> Unit = {},
    onNavigateToProgress: (String) -> Unit,
    onNavigateToReceiverHome: (() -> Unit)? = null,
    onNavigateToVault: (() -> Unit)? = null,
    trustedDevicesCount: Int = 0,
    onNavigateToTrustedDevices: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val transferUiState by transferViewModel.uiState.collectAsState()
    val clipboardManager = LocalClipboardManager.current
    var showEnterCodeSheet by remember { mutableStateOf(false) }
    var autoDetectedCode by remember { mutableStateOf<String?>(null) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showSecurityDialog by remember { mutableStateOf(false) }

    // Kiểm tra Clipboard thông minh khi mở màn hình chính (Smart Clipboard Auto-Detect)
    LaunchedEffect(Unit) {
        if (receiverViewModel != null) {
            try {
                val clipText = clipboardManager.getText()?.text ?: ""
                val cleaned = ShareCodeHelper.extractPayload(clipText)
                if (cleaned.isNotBlank()) {
                    val testResult = receiverViewModel.validateShareCode(cleaned)
                    if (testResult.isSuccess) {
                        autoDetectedCode = cleaned
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_app_logo),
                            contentDescription = "Logo",
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "FileTransfer",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showSecurityDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Security,
                            contentDescription = "Bảo mật",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Cài đặt",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Thẻ Trạng thái Kết nối Wi-Fi
            NetworkStatusCard()

            // Banner gợi ý thông minh từ Clipboard khi phát hiện mã chia sẻ
            autoDetectedCode?.let {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showEnterCodeSheet = true },
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentPaste,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier
                                    .padding(8.dp)
                                    .size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Đã tìm thấy mã nhận tệp",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "Nhấn để kiểm tra và nhận tệp",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            }

            // Nếu đang có tiến trình truyền tệp (hoạt động, tạm dừng, lỗi hoặc đã hủy), hiển thị Banner đúng trạng thái
            if (transferUiState.sessionId.isNotBlank() &&
                transferUiState.state != TransferEngineState.IDLE &&
                transferUiState.state != TransferEngineState.COMPLETED
            ) {
                ActiveTransferBanner(
                    state = transferUiState,
                    onClick = { onNavigateToProgress(transferUiState.sessionId) }
                )
            }

            Text(
                text = "Chia sẻ tệp",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 1. Hero Card: Gửi tệp (Sender)
            HeroActionCard(
                title = "Gửi tệp",
                subtitle = "Chọn tệp và tạo mã QR để thiết bị khác nhận tệp",
                icon = Icons.AutoMirrored.Filled.Send,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                onClick = onNavigateToSend
            )

            // 2. Action Card: Nhận tệp (Tích hợp Quét mã QR & Nhập mã)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier
                                    .padding(10.dp)
                                    .size(28.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Nhận tệp",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Kết nối với thiết bị gửi bằng mã QR hoặc mã nhận tệp",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onNavigateToScan,
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Quét mã QR",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip
                            )
                        }

                        OutlinedButton(
                            onClick = { showEnterCodeSheet = true },
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Key,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Nhập mã",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip
                            )
                        }
                    }
                }
            }

            Text(
                text = "Hoạt động",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 4. Action Card: Kho bảo mật (Secure Vault)
            if (onNavigateToVault != null) {
                HeroActionCard(
                    title = stringResource(R.string.vault_title),
                    subtitle = "Quản lý và mở các tệp đã mã hóa trên thiết bị",
                    icon = Icons.Default.Lock,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    iconContainerColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
                    iconTint = MaterialTheme.colorScheme.tertiary,
                    onClick = onNavigateToVault
                )
            }

            // 5. Action Card: Lịch sử chia sẻ (FR-HIS-01)
            HeroActionCard(
                title = "Lịch sử chia sẻ",
                subtitle = "Xem lại các tệp đã gửi và nhận",
                icon = Icons.Default.History,
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                iconContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                iconTint = MaterialTheme.colorScheme.primary,
                onClick = onNavigateToHistory
            )

            // 6. Action Card: Nhật ký hoạt động
            HeroActionCard(
                title = "Nhật ký hoạt động",
                subtitle = "Theo dõi các hoạt động gửi, nhận và bảo vệ tệp của bạn",
                icon = Icons.AutoMirrored.Filled.FactCheck,
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                iconContainerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f),
                iconTint = MaterialTheme.colorScheme.secondary,
                onClick = onNavigateToAudit
            )

            // 7. Action Card: Thiết bị tin cậy
            if (onNavigateToTrustedDevices != null) {
                HeroActionCard(
                    title = stringResource(R.string.home_trusted_devices_title),
                    subtitle = if (trustedDevicesCount > 0) {
                        "Đang lưu $trustedDevicesCount thiết bị được phép kết nối nhanh"
                    } else {
                        stringResource(R.string.home_trusted_devices_empty_desc)
                    },
                    icon = Icons.Default.VerifiedUser,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    iconContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                    iconTint = MaterialTheme.colorScheme.primary,
                    onClick = onNavigateToTrustedDevices
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    // Hộp thoại BottomSheet Nhập mã nhận tệp (Trực tiếp từ màn hình chính)
    if (showEnterCodeSheet && receiverViewModel != null) {
        EnterCodeBottomSheet(
            viewModel = receiverViewModel,
            onDismiss = { showEnterCodeSheet = false },
            onCodeAccepted = {
                showEnterCodeSheet = false
                onNavigateToReceiverHome?.invoke()
            },
            initialCode = autoDetectedCode ?: ""
        )
    }

    // Hộp thoại Cài đặt Ứng dụng & Giao diện
    if (showSettingsDialog) {
        AppSettingsDialog(onDismiss = { showSettingsDialog = false })
    }

    // Hộp thoại Thông tin An ninh & Thiết bị
    if (showSecurityDialog) {
        SecurityInfoDialog(
            onDismiss = { showSecurityDialog = false }
        )
    }
}

private data class NetworkStatusDisplay(
    val icon: ImageVector,
    val tint: androidx.compose.ui.graphics.Color,
    val title: String,
    val subtitle: String
)

@Composable
private fun NetworkStatusCard() {
    val context = LocalContext.current
    val networkMonitor = remember(context) { AndroidNetworkMonitor(context.applicationContext ?: context) }
    DisposableEffect(networkMonitor) {
        networkMonitor.startMonitoring()
        onDispose { networkMonitor.stopMonitoring() }
    }
    val networkState by networkMonitor.networkState.collectAsState()
    val localIp = remember(networkState) { NetworkConfig.getLocalIpv4Address() }
    val isEmulator = remember { NetworkConfig.isEmulator() }
    val hasExplicitLanHost = remember { NetworkConfig.isUsableLanAdvertisedHost(NetworkConfig.DEFAULT_LAN_HOST) }
    val hasUsableLan = !localIp.isNullOrBlank() &&
        NetworkConfig.isUsableLanAdvertisedHost(localIp) &&
        (!isEmulator || hasExplicitLanHost)
    val isCellularOnly = !hasUsableLan && networkState.type == NetworkType.CELLULAR && networkState.isConnected
    val isEmulatorNat = !hasUsableLan && isEmulator && networkState.isConnected

    val display = when {
        hasUsableLan -> NetworkStatusDisplay(
            icon = Icons.Default.Lan,
            tint = MaterialTheme.colorScheme.primary,
            title = "Sẵn sàng gửi trực tiếp qua Wi-Fi",
            subtitle = "Hai thiết bị cùng Wi-Fi hoặc Điểm phát sóng có thể gửi nhận trực tiếp, không cần Relay."
        )
        isEmulatorNat -> NetworkStatusDisplay(
            icon = Icons.Default.Wifi,
            tint = MaterialTheme.colorScheme.tertiary,
            title = "Máy ảo Android (NAT nội bộ)",
            subtitle = "Có thể nhận trực tiếp từ máy cùng Wi-Fi, hoặc bật Relay Server khi cần phát tệp từ máy ảo."
        )
        isCellularOnly -> NetworkStatusDisplay(
            icon = Icons.Default.Wifi,
            tint = MaterialTheme.colorScheme.tertiary,
            title = "Đang dùng mạng di động (Internet)",
            subtitle = "Bật Wi-Fi để gửi trực tiếp nội bộ, hoặc chia sẻ qua máy chủ Relay khi khả dụng."
        )
        networkState.isConnected -> NetworkStatusDisplay(
            icon = Icons.Default.Wifi,
            tint = MaterialTheme.colorScheme.primary,
            title = "Đã kết nối mạng",
            subtitle = "Bật Wi-Fi hoặc Điểm phát sóng để gửi trực tiếp giữa hai thiết bị."
        )
        else -> NetworkStatusDisplay(
            icon = Icons.Default.WifiOff,
            tint = MaterialTheme.colorScheme.error,
            title = "Chưa có kết nối mạng",
            subtitle = "Kết nối Wi-Fi hoặc Điểm phát sóng để gửi trực tiếp, hoặc bật mạng để dùng Relay."
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = display.tint.copy(alpha = 0.15f),
                modifier = Modifier.size(42.dp)
            ) {
                Icon(
                    imageVector = display.icon,
                    contentDescription = display.title,
                    tint = display.tint,
                    modifier = Modifier
                        .padding(10.dp)
                        .size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column {
                Text(
                    text = display.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = display.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun HeroActionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    iconContainerColor: androidx.compose.ui.graphics.Color = contentColor.copy(alpha = 0.15f),
    iconTint: androidx.compose.ui.graphics.Color = contentColor,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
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
                color = iconContainerColor,
                modifier = Modifier.size(52.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = iconTint,
                    modifier = Modifier
                        .padding(12.dp)
                        .size(28.dp)
                )
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.85f)
                )
            }
        }
    }
}

@Composable
private fun ActiveTransferBanner(
    state: com.filetransfer.app.presentation.viewmodel.TransferUiState,
    onClick: () -> Unit
) {
    val displayFileName = state.fileName.ifBlank { "Tệp được chia sẻ" }
    val (titleText, subtitleText, containerColor, contentColor) = when (state.state) {
        TransferEngineState.FAILED -> listOf(
            "Không nhận được tệp: $displayFileName",
            "Nhấn để xem chi tiết lỗi",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        TransferEngineState.CANCELLED -> listOf(
            "Đã hủy: $displayFileName",
            "Nhấn để xem chi tiết",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        TransferEngineState.PAUSED -> listOf(
            "Đã tạm dừng: $displayFileName",
            "Đã nhận ${(state.progressPercent * 100).toInt()}% · Nhấn để tiếp tục",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        else -> listOf(
            "Đang nhận: $displayFileName",
            "Đã hoàn thành ${(state.progressPercent * 100).toInt()}% · Nhấn để xem chi tiết",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor as androidx.compose.ui.graphics.Color,
            contentColor = contentColor as androidx.compose.ui.graphics.Color
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Lan,
                contentDescription = null,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = titleText as String,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = subtitleText as String,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

