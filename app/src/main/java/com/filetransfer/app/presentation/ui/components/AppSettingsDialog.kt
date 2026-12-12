package com.filetransfer.app.presentation.ui.components

import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.platform.preference.AppPreferencesManager
import com.filetransfer.app.core.platform.preference.ThemeMode
import com.filetransfer.app.core.platform.window.WindowSecurityManager
import com.filetransfer.app.core.security.biometric.BiometricAuthManager

/**
 * Hộp thoại Cài đặt Ứng dụng (Chế độ hiển thị Sáng/Tối/Hệ thống & Tùy chọn bảo mật).
 */
@Composable
fun AppSettingsDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val prefsManager = AppPreferencesManager.getInstance(context)
    val currentTheme by prefsManager.themeMode.collectAsState()
    val requireBiometric by prefsManager.requireBiometricForOpen.collectAsState()
    val currentMaxReceivers by prefsManager.maxSessionReceivers.collectAsState()
    val allowScreenshots by prefsManager.allowScreenshots.collectAsState()

    val activity = remember(context) {
        var ctx = context
        while (ctx is ContextWrapper) {
            if (ctx is FragmentActivity) return@remember ctx
            ctx = ctx.baseContext
        }
        null
    }
    val biometricAuthManager = remember(context) { BiometricAuthManager(context) }
    val canAuth = remember(biometricAuthManager) { biometricAuthManager.canAuthenticate() }

    var devTapCount by remember { mutableIntStateOf(0) }
    var isDeveloperModeUnlocked by remember { mutableStateOf(false) }
    var relayHostInput by remember { mutableStateOf(NetworkConfig.configuredRelayHost) }
    var devStatusMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp)
            )
        },
        title = {
            Text(
                text = "Cài đặt & Giao diện",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    if (!isDeveloperModeUnlocked) {
                        devTapCount++
                        if (devTapCount >= 5) {
                            devTapCount = 0
                            if (canAuth && activity != null) {
                                biometricAuthManager.authenticate(
                                    activity = activity,
                                    title = "Xác thực chế độ Nhà phát triển",
                                    subtitle = "Sử dụng vân tay hoặc mã khóa để mở khóa Tùy chọn nhà phát triển",
                                    negativeButtonText = "Hủy",
                                    allowDeviceCredential = true,
                                    onSuccess = {
                                        isDeveloperModeUnlocked = true
                                        Toast.makeText(context, "Đã mở khóa Tùy chọn nhà phát triển", Toast.LENGTH_SHORT).show()
                                    },
                                    onError = { _, errString ->
                                        Toast.makeText(context, "Xác thực không thành công: $errString", Toast.LENGTH_SHORT).show()
                                    },
                                    onFailed = {
                                        Toast.makeText(context, "Dấu vân tay hoặc mã khóa không khớp", Toast.LENGTH_SHORT).show()
                                    }
                                )
                            } else {
                                isDeveloperModeUnlocked = true
                                Toast.makeText(context, "Đã mở khóa Tùy chọn nhà phát triển", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            val remaining = 5 - devTapCount
                            if (remaining <= 3) {
                                Toast.makeText(context, "Chạm thêm $remaining lần để mở Tùy chọn nhà phát triển", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 540.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Nhóm 1: Chế độ giao diện (Theme Mode)
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Giao diện hiển thị",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Column(modifier = Modifier.padding(vertical = 2.dp)) {
                            // 1. Tự động (Hệ thống)
                            ThemeOptionRow(
                                title = "Theo hệ điều hành",
                                subtitle = "Tự động đồng bộ với cài đặt Android",
                                icon = Icons.Default.BrightnessAuto,
                                selected = currentTheme == ThemeMode.SYSTEM,
                                onClick = { prefsManager.setThemeMode(ThemeMode.SYSTEM) }
                            )

                            // 2. Chế độ Sáng
                            ThemeOptionRow(
                                title = "Sáng",
                                subtitle = "Nền sáng",
                                icon = Icons.Default.LightMode,
                                selected = currentTheme == ThemeMode.LIGHT,
                                onClick = { prefsManager.setThemeMode(ThemeMode.LIGHT) }
                            )

                            // 3. Chế độ Tối
                            ThemeOptionRow(
                                title = "Tối",
                                subtitle = "Nền tối",
                                icon = Icons.Default.DarkMode,
                                selected = currentTheme == ThemeMode.DARK,
                                onClick = { prefsManager.setThemeMode(ThemeMode.DARK) }
                            )
                        }
                    }
                }

                // Nhóm 2: Tùy chọn bảo mật
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Bảo mật & Quyền riêng tư",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = canAuth) { prefsManager.setRequireBiometricForOpen(!requireBiometric) },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Fingerprint,
                                    contentDescription = null,
                                    tint = if (canAuth) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Xác nhận khi mở tệp và tạo mã",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (canAuth) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = if (canAuth) {
                                            "Dùng vân tay hoặc mã khóa màn hình để mở tệp và tạo mã nhận tệp"
                                        } else {
                                            "Thiết bị chưa cài đặt mã PIN hoặc vân tay"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (canAuth) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                                    )
                                }
                                Switch(
                                    checked = requireBiometric && canAuth,
                                    enabled = canAuth,
                                    onCheckedChange = { prefsManager.setRequireBiometricForOpen(it) }
                                )
                            }
                            if (!canAuth) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(
                                        onClick = {
                                            try {
                                                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
                                            } catch (_: Exception) {
                                                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
                                            }
                                        }
                                    ) {
                                        Text(
                                            text = "Cài đặt khóa màn hình",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Nhóm 3: Cấu hình chia sẻ tệp
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Chia sẻ tệp",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PhoneAndroid,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Số thiết bị nhận tối đa",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Số thiết bị được nhận trong mỗi lần chia sẻ",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val receiverLimitOptions = remember {
                                    listOf(
                                        1,
                                        2,
                                        3,
                                        com.filetransfer.app.core.constant.AppConstants.FlowControl.MAX_SESSION_RECEIVERS,
                                        com.filetransfer.app.core.constant.AppConstants.Buffer.MAX_SUPPORTED_SESSION_RECEIVERS
                                    ).distinct().sorted().filter {
                                        it <= com.filetransfer.app.core.constant.AppConstants.Buffer.MAX_SUPPORTED_SESSION_RECEIVERS
                                    }
                                }
                                receiverLimitOptions.forEach { count ->
                                    val isSelected = currentMaxReceivers == count
                                    Surface(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable { prefsManager.setMaxSessionReceivers(count) },
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                                        border = androidx.compose.foundation.BorderStroke(
                                            1.dp,
                                            if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                                        )
                                    ) {
                                        Text(
                                            text = "$count máy",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(vertical = 8.dp),
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Nhóm 4 (Ẩn mặc định): Tùy chọn Nhà phát triển
                if (isDeveloperModeUnlocked) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Tùy chọn Nhà phát triển (Developer Options)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.tertiary
                        )

                        // 1. Cho phép chụp ảnh màn hình (Debug FLAG_SECURE)
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.BugReport,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Cho phép chụp ảnh màn hình",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Cho phép chụp và quay màn hình ứng dụng. Ảnh hoặc video có thể chứa mã nhận tệp và nội dung trên màn hình.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = allowScreenshots,
                                    onCheckedChange = { checked ->
                                        prefsManager.setAllowScreenshots(checked)
                                        if (checked) {
                                            activity?.let { act -> WindowSecurityManager.clearFlagSecure(act) }
                                            Toast.makeText(context, "Đã cho phép chụp và quay màn hình", Toast.LENGTH_SHORT).show()
                                        } else {
                                            activity?.let { act -> WindowSecurityManager.applyFlagSecure(act) }
                                            Toast.makeText(context, "Đã chặn chụp và quay màn hình", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                )
                            }
                        }

                        // 2. Ghi đè cấu hình Relay Server
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            )
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Ghi đè địa chỉ Relay cho mục đích kiểm thử (bỏ trống để dùng chế độ tự động).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedTextField(
                                    value = relayHostInput,
                                    onValueChange = {
                                        relayHostInput = it
                                        devStatusMsg = null
                                    },
                                    label = { Text("Custom Relay Host / URL") },
                                    placeholder = {
                                        Text("vd: https://*.trycloudflare.com hoặc IP:${com.filetransfer.app.core.constant.AppConstants.Network.DEFAULT_RELAY_PORT}")
                                    },
                                    singleLine = false,
                                    maxLines = 2,
                                    trailingIcon = {
                                        if (relayHostInput.isNotBlank()) {
                                            IconButton(onClick = {
                                                relayHostInput = ""
                                                devStatusMsg = null
                                            }) {
                                                Icon(
                                                    imageVector = Icons.Default.Clear,
                                                    contentDescription = "Xóa nội dung"
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )

                                val previewUrl = remember(relayHostInput) {
                                    if (relayHostInput.isNotBlank()) {
                                        NetworkConfig.formatRelayUrl(relayHostInput)
                                    } else {
                                        ""
                                    }
                                }

                                if (previewUrl.isNotBlank()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Info,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "URL thực tế: $previewUrl",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            NetworkConfig.clearConfiguredRelayHost(context)
                                            relayHostInput = ""
                                            devStatusMsg = "Đã khôi phục chế độ tự động (Zero-Config)"
                                            Toast.makeText(context, "Đã khôi phục chế độ Relay tự động (Zero-Config)", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Mặc định", style = MaterialTheme.typography.labelMedium)
                                    }
                                    Button(
                                        onClick = {
                                            NetworkConfig.saveConfiguredRelayHost(context, relayHostInput)
                                            val formatted = NetworkConfig.formatRelayUrl(relayHostInput)
                                            if (relayHostInput.isBlank()) {
                                                devStatusMsg = "Đã chuyển về chế độ tự động"
                                                Toast.makeText(context, "Đã chuyển về chế độ Relay tự động", Toast.LENGTH_SHORT).show()
                                            } else {
                                                devStatusMsg = "Đã lưu: $formatted"
                                                Toast.makeText(context, "Đã lưu Relay: $formatted", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Lưu", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                                devStatusMsg?.let { msg ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = msg,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Đóng", fontWeight = FontWeight.Bold)
            }
        },
        shape = RoundedCornerShape(20.dp),
        containerColor = MaterialTheme.colorScheme.surface
    )
}

@Composable
private fun ThemeOptionRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(modifier = Modifier.width(10.dp))
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

