package com.filetransfer.app.core.constant

/**
 * Trung tâm Khai báo Hằng số Kỹ thuật Toàn diện của Hệ thống (Single Source of Truth).
 * Tập trung toàn bộ các con số, kích thước bộ đệm, ngưỡng fsync, timeouts và đường dẫn sandbox.
 */
object AppConstants {

    object Network {
        const val DEFAULT_LAN_PORT = 8889
        const val DEFAULT_RELAY_PORT = 8080
        const val HTTPS_DEFAULT_PORT = 443
        const val DEFAULT_RELAY_DISCOVERY_PORT = 8081
        const val RELAY_STREAM_ENDPOINT = "v1/stream"
        const val RELAY_HEALTH_ENDPOINT = "health"
        const val RELAY_DISCOVERY_PROBE_PREFIX = "FILETRANSFER_RELAY_DISCOVER_V1:"
        const val RELAY_DISCOVERY_SERVICE_NAME = "filetransfer-zero-knowledge-relay"
        const val DEFAULT_LOOPBACK_HOST = "10.0.2.2"
        const val DEFAULT_FALLBACK_IP = "127.0.0.1"
        const val HOST_LOCALHOST = "localhost"
        const val LOOPBACK_PREFIX = "127."
        const val EMULATOR_SUBNET_PREFIX = "10.0.2."
        const val LINK_LOCAL_PREFIX = "169.254."
        const val HOTSPOT_SUBNET_PREFIX = "192.168.43."
        const val BROADCAST_ALL_IP = "255.255.255.255"
        const val SCHEME_WS = "ws"
        const val SCHEME_WSS = "wss"
        const val SCHEME_HTTP = "http"
        const val SCHEME_HTTPS = "https"

        /** Dải cổng động (Ephemeral/Private Ports) theo chuẩn IANA (49152..65535) */
        const val DYNAMIC_PORT_START = 49152
        const val DYNAMIC_PORT_END = 65535
    }

    object Buffer {
        /** Kích thước khối dữ liệu truyền tải nhị phân chuẩn (256 KB theo đặc tả v2.2) */
        const val CHUNK_SIZE_BYTES = 256 * 1024

        /** Kích thước bộ đệm I/O tiêu chuẩn cho các thao tác tệp, băm SHA-256 và Zip (64 KB) */
        const val IO_BUFFER_BYTES = 64 * 1024

        /** Số lượng khối đệm phân bổ cho mỗi máy nhận đồng thời trong hồ đệm */
        const val BUFFERS_PER_RECEIVER = 4

        /** Số lượng máy nhận tối đa được hệ thống hỗ trợ cấp phát buffer (8 máy) */
        const val MAX_SUPPORTED_SESSION_RECEIVERS = 8

        /** Sức chứa tối đa của BufferPoolManager (tự động co giãn theo số máy nhận: MAX_SUPPORTED_SESSION_RECEIVERS x 4 = 32 khối) */
        val MAX_POOL_CAPACITY: Int
            get() = MAX_SUPPORTED_SESSION_RECEIVERS * BUFFERS_PER_RECEIVER

        /** Kích thước bộ đệm gửi và nhận Socket TCP tầng OS (512 KB) */
        const val SOCKET_BUFFER_BYTES = 512 * 1024

        /** Kích thước ống dẫn PipedInputStream cho nén Zip Stream (256 KB) */
        const val STREAM_PIPE_BYTES = 256 * 1024

        /** Kích thước bộ đệm luồng BufferedInputStream đọc socket (128 KB) */
        const val STREAM_INPUT_BUFFER_BYTES = 128 * 1024
    }

    object FlowControl {
        /** Ngưỡng tích lũy byte để fsync đĩa và gửi CHUNK_ACK qua kênh Relay (2 MB) */
        const val CHECKPOINT_THRESHOLD_RELAY = 2 * 1024 * 1024L

        /** Ngưỡng tích lũy byte để fsync đĩa và gửi CHUNK_ACK qua mạng LAN tốc độ cao (4 MB) */
        const val CHECKPOINT_THRESHOLD_LAN = 4 * 1024 * 1024L

        /** Dung lượng tối đa dữ liệu bay trước chờ ACK (Sliding Window Flow Control: 4 MB) */
        const val MAX_INFLIGHT_BYTES = 4 * 1024 * 1024L

        /** Dung lượng bộ nhớ trống an toàn tối thiểu trên đĩa cần kiểm tra trước khi nhận (+50 MB) */
        const val DISK_SAFETY_MARGIN_BYTES = 50 * 1024 * 1024L

        /** Giới hạn số lượng thiết bị nhận tối đa mặc định trong một phiên chia sẻ (v2.2 Zero Queue) */
        const val MAX_SESSION_RECEIVERS = 5
    }

    object Timeout {
        /** Thời gian tối đa thăm dò kết nối LAN (6 giây) trước khi tự động chuyển tiếp sang Relay */
        const val LAN_FAST_PROBE_MS = 6000L

        /** Thời gian chờ kết nối Socket tiêu chuẩn (15 giây) */
        const val SOCKET_CONNECT_TIMEOUT_MS = 15000

        /** Thời gian chờ đọc dữ liệu Socket tiêu chuẩn (15 giây) */
        const val SOCKET_READ_TIMEOUT_MS = 15000

        /** Chu kỳ gửi Heartbeat Ping qua kết nối WebSocket WSS để duy trì NAT mapping (15 giây) */
        const val OKHTTP_PING_INTERVAL_SEC = 15L

        /** Thời gian timeout đọc/ghi luồng WebSocket WSS (60 giây) */
        const val OKHTTP_TIMEOUT_SEC = 60L

        /** Thời hạn hiệu lực của mã QR phiên chia sẻ (5 phút tính theo milliseconds) */
        const val QR_TTL_MS = 300_000L

        /** Thời hạn hiệu lực của mã QR tính theo giây (300 giây) */
        const val QR_TTL_SECONDS = 300L

        /** Thời gian tối đa lắng nghe kết nối ServerSocket (5 phút) */
        const val SERVER_SOCKET_ACCEPT_TIMEOUT_MS = 300_000

        /** Thời gian không hoạt động tối đa trước khi tự động hủy phiên an toàn (15 phút) */
        const val SESSION_INACTIVITY_TIMEOUT_MS = 15 * 60 * 1000L

        /** Thời gian tối đa chờ người dùng thao tác phê duyệt thủ công kết nối (60 giây) */
        const val APPROVAL_WAIT_TIMEOUT_MS = 60_000

        /** Tần suất điều tiết tối thiểu giữa các lần cập nhật thông báo Notification / UI (500 ms) */
        const val PROGRESS_THROTTLE_INTERVAL_MS = 500L

        /** Thời gian tối đa giữ WakeLock của hệ điều hành (2 giờ) */
        const val MAX_WAKELOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L

        /** Thời gian timeout nhận khung tin WebSocket Relay stream (90 giây) */
        const val WS_STREAM_TIMEOUT_MS = 90_000L

        /** Thời gian tối đa chờ bắt tay TLS/CONNECT_ACCEPTED qua Relay (18 giây) trước khi chuyển sang chu kỳ thử lại */
        const val RELAY_HANDSHAKE_TIMEOUT_MS = 18_000L

        /** Thời gian chờ phản hồi ATTACH_STREAM từ Relay Server (12 giây), tránh treo 90s khi mạng chập chờn */
        const val RELAY_ATTACH_RESPONSE_TIMEOUT_MS = 12_000L

        /** Thời gian chờ bắt tay Relay khi người dùng chủ động bấm "Tiếp tục nhận" (đồng nhất 18 giây) */
        const val RELAY_MANUAL_RETRY_HANDSHAKE_TIMEOUT_MS = 18_000L

        /** Thời gian chờ VERIFY_RESULT cuối tệp sau khi Sender đã đẩy hết chunk qua Relay (30 giây) */
        const val RELAY_VERIFY_RESULT_TIMEOUT_MS = 30_000L

        /** Thời gian thăm dò lại LAN nhanh giữa các lượt thử kết nối lại (2.5 giây) */
        const val LAN_RETRY_REPROBE_TIMEOUT_MS = 2_500

        /** Thời gian nghỉ giữa các lượt thử nối lại LAN ngắn (500 ms) */
        const val LAN_RECONNECT_RETRY_DELAY_MS = 500L

        /** Ngưỡng phát hiện đứng luồng khi đang truyền dữ liệu tích cực (7 giây) để báo gián đoạn kịp thời */
        const val ACTIVE_TRANSFER_STALL_TIMEOUT_MS = 7_000L

        /** Thời gian chờ ổn định IP/DNS/ARP sau khi mạng máy nhận có lại trước khi tự nối lại (1200 ms) */
        const val NETWORK_RECOVERY_DEBOUNCE_MS = 1_200L

        /** Thời gian chờ tối đa để mạng đạt NET_CAPABILITY_VALIDATED trước khi quay số Relay (2.5 giây) */
        const val NETWORK_VALIDATED_GRACE_MS = 2_500L

        /** Chu kỳ thăm dò khi tạm dừng phiên truyền tải (200 ms) */
        const val PAUSE_POLL_INTERVAL_MS = 200L

        /** Chu kỳ chờ giải tỏa Backpressure cửa sổ trượt (10 ms) */
        const val BACKPRESSURE_POLL_INTERVAL_MS = 10L

        /** Thời gian hoãn an toàn trước khi đóng socket để frame VERIFY_RESULT hoàn tất flush ra NIC (100 ms) */
        const val VERIFY_FLUSH_DELAY_MS = 100L

        /** Chu kỳ bước nhảy đếm ngược thời gian sống TTL trên UI (1000 ms) */
        const val COUNTDOWN_TICK_INTERVAL_MS = 1000L

        /** Thời gian timeout thăm dò HTTP nội bộ máy ảo (1.5 giây) */
        const val HTTP_PROBE_TIMEOUT_MS = 1500

        /** Thời gian chờ tối đa kiểm chứng khả năng tạo phiên WebSocket Relay LAN/nội bộ (2.5 giây) */
        const val RELAY_PREFLIGHT_TIMEOUT_MS = 2500L

        /** Thời gian chờ tối đa kiểm chứng khả năng tạo phiên WebSocket Relay từ xa qua Internet (15 giây) */
        const val RELAY_REMOTE_PREFLIGHT_TIMEOUT_MS = 15_000L

        /** Thời gian chờ tối đa cho cú ping đánh thức máy chủ Relay từ xa qua HTTPS /health (35 giây) */
        const val RELAY_WAKE_HTTP_TIMEOUT_MS = 35_000

        /** Thời gian nhớ máy chủ Relay từ xa đã thức (12 phút, khớp ngưỡng spin-down ~15 phút của Render) */
        const val RELAY_WAKE_COOLDOWN_MS = 12 * 60 * 1000L

        /** Thời gian chờ tối đa dò tìm Go Relay Server trong Wi-Fi LAN bằng UDP broadcast (800 ms) */
        const val RELAY_DISCOVERY_TIMEOUT_MS = 800L

        /** Thời gian giữ cache địa chỉ Relay LAN vừa tự động dò được (30 giây) */
        const val RELAY_DISCOVERY_CACHE_TTL_MS = 30_000L

        /** Backoff cơ sở và trần tối đa khi nhập sai mã PIN Kho bảo mật */
        const val UNLOCK_BACKOFF_BASE_MS = 1000L
        const val UNLOCK_BACKOFF_MAX_MS = 30_000L
    }

    object Retry {
        /** Số lần tối đa thử lại kết nối chuyển tiếp qua Relay Server */
        const val MAX_RELAY_RETRIES = 5

        /** Danh sách độ trễ giãn cách Exponential Backoff (~25s backoff + thời gian thử ≈ 45-60s) */
        val BACKOFF_DELAYS_MS = listOf(1000L, 2000L, 4000L, 8000L, 10000L)

        /** Số lần thử lại khi người dùng chủ động bấm "Tiếp tục nhận" (đồng nhất đầy đủ 5 lượt) */
        const val MAX_MANUAL_RELAY_RETRIES = MAX_RELAY_RETRIES

        /** Độ trễ khi người dùng chủ động bấm thử lại */
        val MANUAL_RETRY_BACKOFF_DELAYS_MS = BACKOFF_DELAYS_MS

        /** Số lần thử lại LAN ngắn khi phiên LAN đang truyền bị rớt mạng trước khi fallback sang Relay */
        const val MAX_LAN_RECONNECT_ATTEMPTS = 3
    }

    object StorageDirectory {
        const val TRANSFERS = "transfers"
        const val TEMP = "temp"
        const val COMPLETED = "completed"
        const val VAULT = "vault"
        const val VAULT_PREVIEW = "vault_preview"
        const val LOGS = "logs"
        const val KEYSTORE_META = ".keystore_meta"

        const val PART_FILE_PREFIX = ".part_"
        const val BATCH_DIR_PREFIX = "batch_"
        const val SESSION_DIR_PREFIX = "session_"
        const val FILE_PREFIX = "file_"
        const val FOLDER_PREFIX = "folder_"
        const val ZIP_EXTENSION = ".zip"
        const val PUBLIC_DOWNLOAD_SUBFOLDER = "filetransfer"
    }

    object ServiceAction {
        const val START = "com.filetransfer.app.service.START_TRANSFER"
        const val PAUSE = "com.filetransfer.app.service.PAUSE_TRANSFER"
        const val RESUME = "com.filetransfer.app.service.RESUME_TRANSFER"
        const val CANCEL = "com.filetransfer.app.service.CANCEL_TRANSFER"
        const val STOP = "com.filetransfer.app.service.STOP_SERVICE"
    }

    object NotificationChannel {
        const val TRANSFER_ID = "filetransfer_transfer_status"
        const val EVENTS_ID = "filetransfer_transfer_events"
        const val ID_TRANSFER = 1001
        const val ID_COMPLETED = 1002
    }

    object Crypto {
        const val ALGORITHM_EC = "EC"
        const val ALGORITHM_ECDH = "ECDH"
        const val ALGORITHM_AES = "AES"
        const val CIPHER_AES_GCM = "AES/GCM/NoPadding"
        const val HASH_SHA256 = "SHA-256"
        const val HMAC_SHA256 = "HmacSHA256"
        const val SIGNATURE_ECDSA = "SHA256withECDSA"
        const val KEY_SIZE_BITS = 256
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
        const val GCM_TAG_LENGTH_BYTES = 16
        const val SESSION_TOKEN_BYTES = 32
        const val OOB_SECRET_BYTES = 32
        const val CERT_FINGERPRINT_BYTES = 32
        const val DERIVED_SID_BYTES = 16
        const val DERIVED_RELAY_TICKET_BYTES = 16
        const val DERIVED_SESSION_TOKEN_BYTES = 32

        const val HKDF_SALT_V2 = "filetransfer-v2-hkdf-salt"
        const val HKDF_INFO_SID = "ft/v2/sid"
        const val HKDF_INFO_SESSION_TOKEN = "ft/v2/session-token"
        const val HKDF_INFO_RELAY_SENDER = "ft/v2/relay/sender"
        const val HKDF_INFO_RELAY_RECEIVER = "ft/v2/relay/receiver"
    }

    object Protocol {
        const val VERSION_V2 = 2
        const val QR_URI_V2_PREFIX = "filetransfer://drop?v=2&p="
        const val SHARE_CODE_V2_PREFIX = "v2:"
        const val LEGACY_QR_URI_V1_PREFIX = "filetransfer://drop?payload="
        const val MAX_DEVICE_MODEL_LENGTH = 48
        const val MAX_TRUSTED_DEVICE_ALIAS_LENGTH = 48
    }

    object UI {
        /** Kích thước phân giải chuẩn của ảnh bitmap mã QR chia sẻ (512x512 px) */
        const val QR_CODE_SIZE_PX = 512
    }

    object Mime {
        const val ALL = "*/*"
        const val SCHEME_FILE = "file://"
    }

    object Preferences {
        const val NETWORK_CONFIG = "filetransfer_network_config"
        const val KEY_RELAY_HOST = "relay_host"
        const val KEY_RELAY_WAKE_URL = "relay_wake_url"
        const val KEY_RELAY_WAKE_AT_MS = "relay_wake_at_ms"
        const val PREFS_APP = "filetransfer_app_preferences"
        const val KEY_THEME_MODE = "key_theme_mode"
        const val KEY_REQUIRE_BIOMETRIC = "key_require_biometric"
        const val KEY_MAX_RECEIVERS = "key_max_session_receivers"
        const val KEY_ALLOW_SCREENSHOTS = "key_allow_screenshots"
    }
}

