package com.filetransfer.app.core.platform.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.filetransfer.app.BuildConfig
import com.filetransfer.app.core.constant.AppConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID

/**
 * Trung tâm Quản lý Cấu hình Mạng Toàn diện (Network Configuration Center).
 * Nạp trực tiếp từ BuildConfig (tương đương .env) và AppConstants thay vì hardcode.
 */
object NetworkConfig {

    // =========================================================================
    // 1. CỔNG KẾT NỐI GIAO THỨC MẶC ĐỊNH (Từ BuildConfig / AppConstants)
    // =========================================================================
    val DEFAULT_LAN_PORT: Int = BuildConfig.DEFAULT_LAN_PORT
    val DEFAULT_LAN_HOST: String = BuildConfig.DEFAULT_LAN_HOST
    val DEFAULT_RELAY_PORT: Int = BuildConfig.DEFAULT_RELAY_PORT

    // =========================================================================
    // 2. MÁY CHỦ VÀ ĐỊA CHỈ MẠNG MẶC ĐỊNH
    // =========================================================================
    const val EMULATOR_LOOPBACK_HOST = AppConstants.Network.DEFAULT_LOOPBACK_HOST
    const val DEFAULT_FALLBACK_IP = AppConstants.Network.DEFAULT_FALLBACK_IP
    val DEFAULT_PRODUCTION_RELAY_HOST: String = BuildConfig.DEFAULT_RELAY_HOST
    val BACKUP_PRODUCTION_RELAY_HOST: String = BuildConfig.BACKUP_RELAY_HOST

    // =========================================================================
    // 3. ENDPOINTS MÁY CHỦ ZERO-KNOWLEDGE RELAY
    // =========================================================================
    const val RELAY_STREAM_ENDPOINT = AppConstants.Network.RELAY_STREAM_ENDPOINT
    const val RELAY_HEALTH_ENDPOINT = AppConstants.Network.RELAY_HEALTH_ENDPOINT

    // =========================================================================
    // 4. THỜI GIAN CHỜ VÀ HIỆU LỰC (TIMEOUTS)
    // =========================================================================
    /** Thời gian chờ thử nghiệm LAN nhanh (6 giây) trước khi tự động chuyển tiếp sang Relay */
    val LAN_FAST_PROBE_TIMEOUT_MS: Int = AppConstants.Timeout.LAN_FAST_PROBE_MS.toInt()

    /** Thời gian chờ socket kết nối chuẩn (15 giây) */
    val DEFAULT_CONNECT_TIMEOUT_MS: Int = AppConstants.Timeout.SOCKET_CONNECT_TIMEOUT_MS

    /** Thời hạn hiệu lực mã QR mặc định (5 phút) */
    val DEFAULT_QR_TTL_MS: Long = AppConstants.Timeout.QR_TTL_MS

    // =========================================================================
    // 5. LƯU TRỮ VÀ BIẾN ĐỘNG
    // =========================================================================
    private const val PREFS_NAME = AppConstants.Preferences.NETWORK_CONFIG
    private const val KEY_RELAY_HOST = AppConstants.Preferences.KEY_RELAY_HOST
    private const val KEY_RELAY_WAKE_URL = AppConstants.Preferences.KEY_RELAY_WAKE_URL
    private const val KEY_RELAY_WAKE_AT_MS = AppConstants.Preferences.KEY_RELAY_WAKE_AT_MS

    /** Địa chỉ IP/Domain Relay Server do người dùng thiết lập hoặc đã lưu */
    @Volatile
    var configuredRelayHost: String = ""

    /** Địa chỉ IP Wi-Fi thực tế của máy tính chạy server Go (tự động phát hiện khi chạy trên máy ảo) */
    @Volatile
    var detectedHostLanIp: String = ""

    /** URL Relay Server trong mạng Wi-Fi LAN tự động dò được qua UDP broadcast */
    @Volatile
    var discoveredLanRelayUrl: String = ""

    @Volatile
    private var discoveredLanRelayAtMs: Long = 0L

    private var appContextRef: WeakReference<Context>? = null

    /**
     * Khởi tạo và nạp cấu hình đã lưu từ SharedPreferences khi ứng dụng khởi chạy.
     */
    fun init(context: Context) {
        appContextRef = WeakReference(context.applicationContext ?: context)
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getString(KEY_RELAY_HOST, "")?.trim() ?: ""
            if (saved.isNotBlank()) {
                configuredRelayHost = saved
            }
        } catch (_: Exception) {}
    }

    /**
     * Lưu địa chỉ IP/URL Relay Server tùy chỉnh vào SharedPreferences (Developer Options).
     */
    fun saveConfiguredRelayHost(context: Context, host: String) {
        val cleanHost = host.trim()
        configuredRelayHost = cleanHost
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_RELAY_HOST, cleanHost).apply()
        } catch (_: Exception) {}
    }

    /**
     * Xóa địa chỉ Relay tùy chỉnh để khôi phục về chế độ tự động (Zero-Config).
     */
    fun clearConfiguredRelayHost(context: Context) {
        configuredRelayHost = ""
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(KEY_RELAY_HOST).apply()
        } catch (_: Exception) {}
    }

    /**
     * Tự động truy vấn Relay Server tại 10.0.2.2:8080/health để lấy IP Wi-Fi thật của máy tính khi chạy trên máy ảo.
     * Chỉ lưu vào [detectedHostLanIp] để nhúng vào mã QR, không ghi đè cấu hình Developer Override.
     */
    suspend fun autoDetectRelayHostFromEmulator(): String? = withContext(Dispatchers.IO) {
        if (!isEmulator()) return@withContext null
        try {
            val url = URL("${AppConstants.Network.SCHEME_HTTP}://$EMULATOR_LOOPBACK_HOST:$DEFAULT_RELAY_PORT/$RELAY_HEALTH_ENDPOINT")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = AppConstants.Timeout.HTTP_PROBE_TIMEOUT_MS
            conn.readTimeout = AppConstants.Timeout.HTTP_PROBE_TIMEOUT_MS
            if (conn.responseCode == 200) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val detectedIp = json.optString("hostIp", "").trim()
                if (detectedIp.isNotBlank()) {
                    detectedHostLanIp = detectedIp
                    return@withContext detectedIp
                }
            }
        } catch (_: Exception) {}
        return@withContext null
    }

    private fun stripScheme(raw: String): String = raw
        .replace(Regex("^(?i)(wss?|https?)://"), "")
        .trimEnd('/')

    /**
     * Chuẩn hóa chuỗi Host/IP/URL thành WebSocket URL đầy đủ cho Relay Server.
     */
    fun formatRelayUrl(rawHost: String, endpoint: String = RELAY_STREAM_ENDPOINT): String {
        val trimmed = rawHost.trim()
        if (trimmed.isBlank()) return ""

        val cleanEndpoint = endpoint.trimStart('/')
        val isHttpsOrWss = trimmed.startsWith("${AppConstants.Network.SCHEME_WSS}://", ignoreCase = true) ||
            trimmed.startsWith("${AppConstants.Network.SCHEME_HTTPS}://", ignoreCase = true)

        val withoutScheme = stripScheme(trimmed)

        val hostPortPart = if (withoutScheme.contains("/")) {
            withoutScheme.substringBefore("/")
        } else {
            withoutScheme
        }
        if (hostPortPart.isBlank()) return ""

        val scheme = if (isHttpsOrWss || hostPortPart.endsWith(":${AppConstants.Network.HTTPS_DEFAULT_PORT}") ||
            (!hostPortPart.contains(":") && !isIpAddressOrLocalhost(hostPortPart))
        ) {
            AppConstants.Network.SCHEME_WSS
        } else {
            AppConstants.Network.SCHEME_WS
        }

        val hostWithPort = when {
            hostPortPart.contains(":") -> hostPortPart
            scheme == AppConstants.Network.SCHEME_WSS -> hostPortPart
            else -> "$hostPortPart:$DEFAULT_RELAY_PORT"
        }
        return "$scheme://$hostWithPort/$cleanEndpoint"
    }

    private fun isIpAddressOrLocalhost(host: String): Boolean {
        return host.equals(AppConstants.Network.HOST_LOCALHOST, ignoreCase = true) ||
            host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))
    }

    /**
     * Kiểm tra chuỗi nhập vào cho Custom Relay trong Cài đặt có hợp lệ hay không.
     * Trả về `null` nếu hợp lệ (bao gồm chuỗi rỗng để dùng mặc định), hoặc thông báo lỗi tiếng Việt.
     */
    fun validateCustomRelayInput(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        if (trimmed.any { it.isWhitespace() }) {
            return "Địa chỉ không được chứa khoảng trắng."
        }
        val withoutScheme = stripScheme(trimmed)
        val hostPortPart = withoutScheme.substringBefore("/")
        if (hostPortPart.isBlank()) {
            return "Vui lòng nhập tên miền hoặc IP:Cổng hợp lệ."
        }
        val colonCount = hostPortPart.count { it == ':' }
        if (colonCount > 1) {
            return "Định dạng địa chỉ hoặc cổng không hợp lệ."
        }
        val hostOnly = hostPortPart.substringBefore(":")
        if (hostOnly.isBlank() || !hostOnly.matches(Regex("^[A-Za-z0-9.-]+$"))) {
            return "Tên miền hoặc địa chỉ IP không hợp lệ."
        }
        if (hostOnly.all { it.isDigit() || it == '.' }) {
            val parts = hostOnly.split('.')
            val validIpv4 = parts.size == 4 && parts.all { it.toIntOrNull()?.let { p -> p in 0..255 } == true }
            if (!validIpv4) {
                return "Địa chỉ IPv4 không hợp lệ (vd: 192.168.1.10)."
            }
        }
        if (colonCount == 1) {
            val portStr = hostPortPart.substringAfter(":")
            val port = portStr.toIntOrNull()
            if (port == null || port !in 1..65535) {
                return "Cổng kết nối phải nằm trong khoảng 1–65535."
            }
        }
        return null
    }

    /**
     * Xác định URL WebSocket/HTTPS là Relay từ xa qua Internet (không phải LAN/local/emulator).
     */
    fun isRemoteSecureRelayUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return false
        val isSecureScheme = trimmed.startsWith("${AppConstants.Network.SCHEME_WSS}://", ignoreCase = true) ||
            trimmed.startsWith("${AppConstants.Network.SCHEME_HTTPS}://", ignoreCase = true)
        if (!isSecureScheme) return false
        val hostOnly = stripScheme(trimmed).substringBefore("/").substringBefore(":")
        return hostOnly.isNotBlank() && !isIpAddressOrLocalhost(hostOnly)
    }

    /**
     * Trả về URL HTTPS `/health` của Relay từ xa đang được cấu hình để đánh thức ngầm,
     * hoặc `null` nếu đang ghi đè sang Relay cục bộ/LAN.
     */
    fun resolveRemoteRelayHealthUrl(): String? {
        val candidate = configuredRelayHost.trim().ifBlank { DEFAULT_PRODUCTION_RELAY_HOST.trim() }
        if (candidate.isBlank()) return null
        val streamUrl = formatRelayUrl(candidate, RELAY_STREAM_ENDPOINT)
        if (!isRemoteSecureRelayUrl(streamUrl)) return null
        val hostPort = stripScheme(streamUrl).substringBefore("/")
        return "${AppConstants.Network.SCHEME_HTTPS}://$hostPort/${RELAY_HEALTH_ENDPOINT.trimStart('/')}"
    }

    /**
     * Ghi nhận máy chủ Relay từ xa đã thức (lưu bền vững qua lần tắt/mở lại app).
     */
    fun markRelayAwake(
        context: Context? = appContextRef?.get(),
        streamOrHealthUrl: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!isRemoteSecureRelayUrl(streamOrHealthUrl)) return
        val ctx = context ?: return
        val normalizedHost = stripScheme(streamOrHealthUrl).substringBefore("/")
        val healthUrl = "${AppConstants.Network.SCHEME_HTTPS}://$normalizedHost/${RELAY_HEALTH_ENDPOINT.trimStart('/')}"
        try {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_RELAY_WAKE_URL, healthUrl)
                .putLong(KEY_RELAY_WAKE_AT_MS, nowMs)
                .apply()
        } catch (_: Exception) {}
    }

    /**
     * Đánh thức ngầm máy chủ Relay từ xa (1 lần GET /health, không hiển thị UI) khi vào màn Gửi tệp.
     * Bỏ qua hoàn toàn nếu máy chủ này đã được xác nhận thức trong vòng [AppConstants.Timeout.RELAY_WAKE_COOLDOWN_MS]
     * (kể cả sau khi người dùng thoát app và mở lại).
     */
    suspend fun wakeUpRemoteRelayIfNeeded(
        context: Context? = appContextRef?.get(),
        nowMs: Long = System.currentTimeMillis(),
        healthExecutor: ((String) -> Boolean)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val healthUrl = resolveRemoteRelayHealthUrl() ?: return@withContext false
        val ctx = context ?: appContextRef?.get()
        if (ctx != null) {
            try {
                val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastUrl = prefs.getString(KEY_RELAY_WAKE_URL, "") ?: ""
                val lastAt = prefs.getLong(KEY_RELAY_WAKE_AT_MS, 0L)
                val ageMs = nowMs - lastAt
                if (lastUrl == healthUrl && ageMs in 0L until AppConstants.Timeout.RELAY_WAKE_COOLDOWN_MS) {
                    return@withContext false
                }
            } catch (_: Exception) {}
        }

        val ok = try {
            if (healthExecutor != null) {
                healthExecutor(healthUrl)
            } else {
                val conn = URL(healthUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = AppConstants.Timeout.RELAY_WAKE_HTTP_TIMEOUT_MS
                conn.readTimeout = AppConstants.Timeout.RELAY_WAKE_HTTP_TIMEOUT_MS
                conn.useCaches = false
                try {
                    conn.responseCode in 200..299
                } finally {
                    runCatching { conn.disconnect() }
                }
            }
        } catch (_: Exception) {
            false
        }

        if (ok && ctx != null) {
            markRelayAwake(ctx, healthUrl, nowMs)
        }
        return@withContext ok
    }

    /**
     * Trả về danh sách Relay URL ứng viên theo thứ tự ưu tiên (Zero-Config Discovery):
     * 1. Custom Developer Override (nếu có)
     * 2. Emulator Loopback 10.0.2.2 (nếu chạy trên máy ảo)
     * 3. Default Relay
     * 4. Backup Relay
     */
    fun getRelayCandidateUrls(endpoint: String = RELAY_STREAM_ENDPOINT): List<String> {
        if (configuredRelayHost.isNotBlank()) {
            val customUrl = formatRelayUrl(configuredRelayHost, endpoint)
            return if (customUrl.isNotBlank()) listOf(customUrl) else emptyList()
        }

        val candidates = linkedSetOf<String>()
        val emulator = isEmulator()

        if (emulator) {
            candidates.add("${AppConstants.Network.SCHEME_WS}://$EMULATOR_LOOPBACK_HOST:$DEFAULT_RELAY_PORT/$endpoint")
        } else {
            getCachedDiscoveredLanRelayUrl(endpoint)?.let { candidates.add(it) }
        }

        val defaultHost = DEFAULT_PRODUCTION_RELAY_HOST.trim()
        if (defaultHost.isNotBlank() && (emulator || !defaultHost.startsWith(EMULATOR_LOOPBACK_HOST))) {
            formatRelayUrl(defaultHost, endpoint).takeIf { it.isNotBlank() }?.let {
                candidates.add(it)
            }
        }

        val backupHost = BACKUP_PRODUCTION_RELAY_HOST.trim()
        if (backupHost.isNotBlank() && (emulator || !backupHost.startsWith(EMULATOR_LOOPBACK_HOST))) {
            formatRelayUrl(backupHost, endpoint).takeIf { it.isNotBlank() }?.let {
                candidates.add(it)
            }
        }

        return candidates.toList()
    }

    /**
     * Trả về URL Relay LAN vừa tự động dò được nếu vẫn còn trong hạn cache.
     */
    fun getCachedDiscoveredLanRelayUrl(endpoint: String = RELAY_STREAM_ENDPOINT): String? {
        val url = discoveredLanRelayUrl.trim()
        if (url.isBlank()) return null
        val ageMs = System.currentTimeMillis() - discoveredLanRelayAtMs
        if (ageMs < 0L || ageMs > AppConstants.Timeout.RELAY_DISCOVERY_CACHE_TTL_MS) {
            return null
        }
        return if (endpoint == RELAY_STREAM_ENDPOINT) url else formatRelayUrl(url, endpoint)
    }

    /**
     * Chủ động dò tìm Go Relay Server trên cùng mạng Wi-Fi LAN bằng UDP broadcast (:8081),
     * lấy đúng IP nguồn từ gói phản hồi của PC (tránh hardcode IP vào local.properties).
     */
    suspend fun discoverLanRelayUrl(
        timeoutMs: Long = AppConstants.Timeout.RELAY_DISCOVERY_TIMEOUT_MS,
        forceRefresh: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        if (configuredRelayHost.isNotBlank()) {
            return@withContext formatRelayUrl(configuredRelayHost)
        }
        if (!forceRefresh) {
            getCachedDiscoveredLanRelayUrl()?.let { return@withContext it }
        }

        val multicastLock = runCatching {
            val ctx = appContextRef?.get() ?: return@runCatching null
            val wifiManager = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiManager?.createMulticastLock("filetransfer_relay_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        var socket: DatagramSocket? = null
        try {
            val targets = collectLanBroadcastAddresses()
            if (targets.isEmpty()) return@withContext null

            val nonce = UUID.randomUUID().toString().replace("-", "").take(16)
            val probeBytes = "${AppConstants.Network.RELAY_DISCOVERY_PROBE_PREFIX}$nonce".toByteArray(Charsets.UTF_8)
            socket = DatagramSocket().apply {
                broadcast = true
            }

            fun sendProbeBurst() {
                for (addr in targets) {
                    runCatching {
                        val packet = DatagramPacket(
                            probeBytes,
                            probeBytes.size,
                            addr,
                            AppConstants.Network.DEFAULT_RELAY_DISCOVERY_PORT
                        )
                        socket.send(packet)
                    }
                }
            }

            sendProbeBurst()
            val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(200L)
            var secondBurstSent = false
            val recvBuf = ByteArray(1024)

            while (System.currentTimeMillis() < deadlineMs) {
                val remaining = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                val stepTimeout = if (!secondBurstSent && remaining > 250) 250 else remaining
                socket.soTimeout = stepTimeout
                val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    socket.receive(recvPacket)
                    val senderIp = recvPacket.address?.hostAddress?.trim().orEmpty()
                    val jsonText = String(recvPacket.data, recvPacket.offset, recvPacket.length, Charsets.UTF_8)
                    val parsedUrl = parseDiscoveryResponsePacket(jsonText, nonce, senderIp)
                    if (!parsedUrl.isNullOrBlank()) {
                        discoveredLanRelayUrl = parsedUrl
                        discoveredLanRelayAtMs = System.currentTimeMillis()
                        return@withContext parsedUrl
                    }
                } catch (_: SocketTimeoutException) {
                    if (!secondBurstSent && System.currentTimeMillis() < deadlineMs) {
                        secondBurstSent = true
                        sendProbeBurst()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket?.close() }
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            }
        }
        return@withContext null
    }

    /**
     * Lấy danh sách Relay URL ứng viên kết hợp tự động dò LAN khi chưa cấu hình tay.
     */
    suspend fun resolveRelayCandidatesWithDiscovery(
        endpoint: String = RELAY_STREAM_ENDPOINT
    ): List<String> {
        if (configuredRelayHost.isBlank() && !isEmulator()) {
            discoverLanRelayUrl()
        }
        return getRelayCandidateUrls(endpoint)
    }

    internal fun parseDiscoveryResponsePacket(
        jsonText: String,
        expectedNonce: String,
        sourceAddress: String
    ): String? {
        val cleanIp = sourceAddress.trim()
        if (!isUsableLanAdvertisedHost(cleanIp)) return null
        return try {
            val json = JSONObject(jsonText)
            val service = json.optString("service", "")
            val nonce = json.optString("nonce", "")
            val scheme = json.optString("scheme", AppConstants.Network.SCHEME_WS).lowercase()
            val port = json.optInt("port", -1)
            if (service != AppConstants.Network.RELAY_DISCOVERY_SERVICE_NAME) return null
            if (nonce.isBlank() || nonce != expectedNonce) return null
            if (scheme != AppConstants.Network.SCHEME_WS && scheme != AppConstants.Network.SCHEME_WSS) return null
            if (port !in 1..65535) return null
            "$scheme://$cleanIp:$port/${RELAY_STREAM_ENDPOINT.trimStart('/')}"
        } catch (_: Exception) {
            null
        }
    }

    private fun collectLanBroadcastAddresses(): List<InetAddress> {
        val addresses = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                if (!netIf.isUp || netIf.isLoopback) continue
                val ifName = netIf.name.lowercase()
                if (ifName.contains("dummy") || ifName.contains("tun") ||
                    ifName.contains("rmnet") || ifName.contains("ccmni")
                ) {
                    continue
                }
                for (ifAddr in netIf.interfaceAddresses) {
                    val addr = ifAddr.address
                    val bcast = ifAddr.broadcast
                    if (addr is Inet4Address && bcast is Inet4Address && !bcast.isLoopbackAddress) {
                        addresses.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {}
        runCatching { addresses.add(InetAddress.getByName(AppConstants.Network.BROADCAST_ALL_IP)) }
        return addresses.toList()
    }

    /**
     * Ánh xạ URL Relay đã được xác thực phía Sender sang URL nhúng vào mã QR cho Receiver.
     * Nếu Sender là máy ảo sử dụng 10.0.2.2 và đã phát hiện IP LAN thật của máy host,
     * đổi sang IP LAN thật để điện thoại bên ngoài có thể kết nối tới.
     */
    fun resolveQrRelayUrl(verifiedSenderUrl: String, endpoint: String = RELAY_STREAM_ENDPOINT): String {
        val trimmed = verifiedSenderUrl.trim()
        if (trimmed.isBlank()) return ""
        if (isEmulator() && trimmed.contains(EMULATOR_LOOPBACK_HOST) && detectedHostLanIp.isNotBlank()) {
            return formatRelayUrl(detectedHostLanIp, endpoint)
        }
        return trimmed
    }

    /**
     * Trả về URL Relay Server cho máy nhận:
     * - Nếu chạy trên Emulator và URL trỏ về localhost/IP host -> quy đổi sang 10.0.2.2.
     * - Nếu URL rỗng -> lấy ứng viên đầu tiên từ cấu hình/auto-discovery (nếu có).
     */
    fun resolveRelayUrlForReceiver(rawUrl: String, endpoint: String = RELAY_STREAM_ENDPOINT): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            return getRelayCandidateUrls(endpoint).firstOrNull().orEmpty()
        }
        if (isEmulator()) {
            val backupHostOnly = stripScheme(BACKUP_PRODUCTION_RELAY_HOST.trim())
                .substringBefore(":").substringBefore("/")
            // Trên máy ảo, nếu URL trỏ về localhost hoặc IP Wi-Fi của máy host thì đổi sang 10.0.2.2
            if (trimmed.contains(DEFAULT_FALLBACK_IP) || trimmed.contains(AppConstants.Network.HOST_LOCALHOST) ||
                (detectedHostLanIp.isNotBlank() && trimmed.contains(detectedHostLanIp)) ||
                (backupHostOnly.isNotBlank() && isIpAddressOrLocalhost(backupHostOnly) && trimmed.contains(backupHostOnly))
            ) {
                return "${AppConstants.Network.SCHEME_WS}://$EMULATOR_LOOPBACK_HOST:$DEFAULT_RELAY_PORT/$endpoint"
            }
        }
        return trimmed
    }

    /**
     * Tự động lấy địa chỉ IPv4 mạng nội bộ LAN (ưu tiên Hotspot -> Wi-Fi -> Ethernet).
     * Tuyệt đối loại bỏ các giao diện di động (rmnet/ccmni/pdp/clat), VPN (tun/tap/ppp) và ảo (dummy).
     */
    fun getLocalIpv4Address(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            val candidates = mutableListOf<Pair<String, String>>()

            while (interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                if (!netIf.isUp || netIf.isLoopback) continue

                val ifName = netIf.name.lowercase()
                if (ifName.contains("dummy") || ifName.contains("tun") ||
                    ifName.contains("tap") || ifName.contains("ppp") ||
                    ifName.contains("rmnet") || ifName.contains("ccmni") ||
                    ifName.contains("pdp") || ifName.contains("clat")
                ) {
                    continue
                }

                val addresses = netIf.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val hostAddress = addr.hostAddress ?: continue
                        if (hostAddress.startsWith(AppConstants.Network.LINK_LOCAL_PREFIX)) continue
                        candidates.add(netIf.name to hostAddress)
                    }
                }
            }

            // 1. Ưu tiên điểm phát sóng Hotspot Android (thường là 192.168.43.1 hoặc dải ap/softap/tether)
            val hotspotCandidate = candidates.firstOrNull {
                it.second.startsWith(AppConstants.Network.HOTSPOT_SUBNET_PREFIX) ||
                    it.first.contains("ap", ignoreCase = true) ||
                    it.first.contains("softap", ignoreCase = true) ||
                    it.first.contains("tether", ignoreCase = true)
            }
            if (hotspotCandidate != null) return hotspotCandidate.second

            // 2. Ưu tiên Wi-Fi kết nối thông thường (wlan)
            val wifiCandidate = candidates.firstOrNull { it.first.contains("wlan", ignoreCase = true) }
            if (wifiCandidate != null) return wifiCandidate.second

            // 3. Ưu tiên Ethernet (eth)
            val ethCandidate = candidates.firstOrNull { it.first.contains("eth", ignoreCase = true) }
            if (ethCandidate != null) return ethCandidate.second

            return candidates.firstOrNull()?.second
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * Nhận diện xem thiết bị có đang chạy trên Android Studio Emulator hay không.
     */
    fun isEmulator(): Boolean {
        return try {
            val fingerprint = Build.FINGERPRINT ?: ""
            val model = Build.MODEL ?: ""
            val hardware = Build.HARDWARE ?: ""
            val brand = Build.BRAND ?: ""
            val device = Build.DEVICE ?: ""
            val product = Build.PRODUCT ?: ""

            fingerprint.startsWith("generic") ||
                    fingerprint.startsWith("unknown") ||
                    model.contains("google_sdk", ignoreCase = true) ||
                    model.contains("Emulator", ignoreCase = true) ||
                    model.contains("Android SDK built for", ignoreCase = true) ||
                    hardware.contains("goldfish", ignoreCase = true) ||
                    hardware.contains("ranchu", ignoreCase = true) ||
                    brand.startsWith("generic") && device.startsWith("generic") ||
                    product.contains("sdk_gphone", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Kiểm tra địa chỉ có thể quảng bá trong QR cho một thiết bị bên ngoài Emulator.
     * Các địa chỉ loopback và dải loopback đặc biệt của Android Emulator chỉ có ý nghĩa
     * bên trong máy ảo, không thể dùng làm đích TCP cho máy thật.
     */
    fun isUsableLanAdvertisedHost(host: String): Boolean {
        val value = host.trim()
        if (value.isBlank() || value.equals(AppConstants.Network.HOST_LOCALHOST, ignoreCase = true)) return false
        if (value == DEFAULT_FALLBACK_IP || value == EMULATOR_LOOPBACK_HOST) return false
        if (value.startsWith(AppConstants.Network.LOOPBACK_PREFIX) ||
            value.startsWith(AppConstants.Network.EMULATOR_SUBNET_PREFIX) ||
            value.startsWith(AppConstants.Network.LINK_LOCAL_PREFIX)
        ) return false
        val ipv4Parts = value.split('.')
        val validIpv4 = ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull()?.let { part -> part in 0..255 } == true }
        val looksLikeIpv4 = value.all { it.isDigit() || it == '.' }
        return if (looksLikeIpv4) validIpv4 else value.matches(Regex("^[A-Za-z0-9.-]+$"))
    }
}

