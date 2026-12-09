package com.filetransfer.app.presentation.ui.components

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.filetransfer.app.core.platform.preference.AppPreferencesManager
import com.filetransfer.app.presentation.ui.theme.LanBadgeColor

/**
 * Hộp thoại hiển thị thông tin an ninh & phần cứng bảo mật của thiết bị (UI.md Mục 3.5).
 * Kiểm tra trạng thái Android Keystore, cảm biến sinh trắc học, giao thức E2EE và bộ nhớ mã hóa SQLCipher.
 */
@Composable
fun SecurityInfoDialog(
    deviceFingerprint: String?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val prefsManager = remember { AppPreferencesManager.getInstance(context) }
    val requireBiometric by prefsManager.requireBiometricForOpen.collectAsState()
    val bioManager = remember { com.filetransfer.app.core.security.biometric.BiometricAuthManager(context) }
    val canAuth = remember { bioManager.canAuthenticate() }
    val bioStatusEnum = remember { bioManager.getBiometricStatus() }
    val hwLevel = remember {
        runCatching {
            com.filetransfer.app.core.security.keystore.AndroidKeystoreKeyManager(context).getHardwareSecurityLevel()
        }.getOrDefault(com.filetransfer.app.core.security.keystore.HardwareSecurityLevel.UNKNOWN)
    }
    val (keyStatusLabel, keyDescLabel) = when (hwLevel) {
        com.filetransfer.app.core.security.keystore.HardwareSecurityLevel.STRONGBOX ->
            "StrongBox" to "Khóa nhận diện thiết bị được bảo vệ trong chip phần cứng độc lập StrongBox của Android Keystore."
        com.filetransfer.app.core.security.keystore.HardwareSecurityLevel.TEE ->
            "TEE phần cứng" to "Khóa nhận diện thiết bị được bảo vệ trong vùng thực thi tin cậy (TEE) của Android Keystore."
        com.filetransfer.app.core.security.keystore.HardwareSecurityLevel.SOFTWARE ->
            "Phần mềm" to "Thiết bị không báo cáo phần cứng TEE/StrongBox; khóa nhận diện được quản lý bởi Android Keystore mức phần mềm."
        com.filetransfer.app.core.security.keystore.HardwareSecurityLevel.UNKNOWN ->
            "Đang bật" to "Android Keystore quản lý và bảo vệ khóa dùng để nhận diện thiết bị."
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Thông tin bảo mật",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Các cơ chế bảo vệ quyền riêng tư và dữ liệu của bạn trong ứng dụng:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // 1. Khóa nhận diện thiết bị
                SecurityItemCard(
                    icon = Icons.Default.Key,
                    title = "Khóa nhận diện thiết bị",
                    status = keyStatusLabel,
                    isHighlight = hwLevel != com.filetransfer.app.core.security.keystore.HardwareSecurityLevel.SOFTWARE,
                    description = keyDescLabel
                )

                // 2. Bảo vệ tệp khi truyền
                SecurityItemCard(
                    icon = Icons.Default.Lock,
                    title = "Bảo vệ tệp khi truyền",
                    status = "TLS mTLS",
                    isHighlight = true,
                    description = "Toàn bộ lệnh điều khiển và nội dung tệp được mã hóa đầu cuối bằng TLS mTLS kèm ghim chứng chỉ qua QR trên cả Wi-Fi nội bộ và Relay."
                )

                // 3. Lịch sử chia sẻ được mã hóa
                SecurityItemCard(
                    icon = Icons.Default.Storage,
                    title = "Lịch sử chia sẻ được mã hóa",
                    status = "Đã mã hóa",
                    isHighlight = true,
                    description = "Lịch sử chia sẻ và nhật ký hoạt động được mã hóa. Tính năng này không mã hóa tệp đã nhận hoặc bản lưu trong Tải xuống."
                )

                // 4. Xác nhận khi mở tệp
                val (bioStatus, bioHighlight, bioDesc) = when {
                    canAuth && requireBiometric -> Triple(
                        "Đang bật",
                        true,
                        "Dùng vân tay hoặc mã khóa màn hình để mở tệp trong FileTransfer. Không áp dụng cho bản đã lưu vào Tải xuống."
                    )
                    canAuth && !requireBiometric -> Triple(
                        "Đang tắt",
                        false,
                        "Bật xác nhận khi mở tệp trong Cài đặt."
                    )
                    bioStatusEnum == com.filetransfer.app.core.security.biometric.BiometricStatus.NO_HARDWARE -> Triple(
                        "Không hỗ trợ",
                        false,
                        "Thiết bị này không có phần cứng hỗ trợ xác nhận bằng khóa bảo mật."
                    )
                    bioStatusEnum == com.filetransfer.app.core.security.biometric.BiometricStatus.HW_UNAVAILABLE -> Triple(
                        "Tạm không khả dụng",
                        false,
                        "Tính năng xác nhận bằng vân tay hoặc khóa màn hình hiện tạm thời không khả dụng."
                    )
                    else -> Triple(
                        "Chưa thiết lập khóa máy",
                        false,
                        "Thiết bị chưa cài đặt mã PIN hoặc vân tay bảo vệ màn hình khóa. Cần cài đặt khóa màn hình để kích hoạt."
                    )
                }

                SecurityItemCard(
                    icon = Icons.Default.Fingerprint,
                    title = "Xác nhận khi mở tệp",
                    status = bioStatus,
                    isHighlight = bioHighlight,
                    description = bioDesc
                )

                // 5. Device Fingerprint
                if (!deviceFingerprint.isNullOrBlank()) {
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Vân tay định danh thiết bị:",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = deviceFingerprint,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Đóng")
            }
        },
        shape = RoundedCornerShape(24.dp)
    )
}

@Composable
private fun SecurityItemCard(
    icon: ImageVector,
    title: String,
    status: String,
    description: String,
    isHighlight: Boolean = true
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, shape = CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .background(
                                color = if (isHighlight) LanBadgeColor.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(6.dp)
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = status,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isHighlight) LanBadgeColor else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 1
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
