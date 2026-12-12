# filetransfer Zero-Knowledge Relay Server

Máy chủ chuyển tiếp Internet không lưu trữ (Stateless In-Memory WebSocket Relay) viết bằng **Go** phục vụ ứng dụng **filetransfer**, tích hợp sẵn cơ chế tự động dò tìm trong mạng LAN (`UDP :8081`) và giới hạn tốc độ theo IP.

---

## 1. Nguyên tắc An ninh & Bảo vệ tài nguyên
- **Zero-Knowledge (Không giải mã):** Dữ liệu truyền qua máy chủ là các luồng TLS mTLS + AES-256-GCM được bọc đầu cuối giữa Sender và Receiver. Relay Server không có chứng chỉ hoặc khóa giải mã.
- **No-Disk Storage (Không lưu đĩa):** Khung tin WebSocket được chuyển tiếp trực tiếp trong RAM giữa hai socket qua `ChannelBridge`. Tuyệt đối không tạo, ghi hay lưu tệp người dùng xuống đĩa.
- **Xác thực vé & TTL động:** Kênh hỗ trợ `authTicket` + `peerTicketHash` (`ATTACH_STREAM`), TTL kênh mặc định **300 giây** (`DefaultBridgeTTL`, trần mặc định **3600 giây**), và thời gian chờ ghép đôi Receiver đến trước mặc định **30 giây** (`PRE_SENDER_WAIT_TIMEOUT_SECONDS`). Khi kết thúc hoặc quá hạn, bridge trong RAM được đóng và giải phóng ngay.
- **Chống lạm dụng (Rate Limiting):** Bộ giới hạn Token Bucket theo IP (`IPRateLimiter`) bảo vệ cả `/v1/stream` và `/health`.

---

## 2. Giao thức Kết nối & Discovery
- **WebSocket Stream Endpoint:** `ws://<host>:<port>/v1/stream` (LAN/Emulator) hoặc `wss://<host>/v1/stream` (Cloudflare Tunnel / HTTPS Reverse Proxy)
- **Bản tin bắt tay khởi tạo (`ATTACH_STREAM`):**
  ```json
  {
    "action": "ATTACH_STREAM",
    "streamId": "uuid-cua-phien-truyen",
    "role": "SENDER",
    "authTicket": "ticket-dan-xuat-tu-oob-secret",
    "peerTicketHash": "sha256-hex-cua-receiver-ticket-chi-gui-tu-sender",
    "ttlSeconds": 300
  }
  ```
- **Endpoint kiểm tra sức khỏe:** `GET /health`
  ```json
  {
    "status": "UP",
    "service": "filetransfer-zero-knowledge-relay",
    "activeBridges": 0,
    "hostIp": "192.168.x.x",
    "timestamp": 1765500000
  }
  ```
- **LAN Auto-Discovery (UDP Broadcast `:8081`):** Responder lắng nghe gói tin có tiền tố `FILETRANSFER_RELAY_DISCOVER_V1:<nonce>` và trả về thông tin kết nối (`service`, `scheme`, `port`, `hostIp`, `nonce`) để thiết bị Android cùng Wi-Fi tự tìm thấy Relay Server mà không cần nhập IP thủ công.

---

## 3. Khởi chạy Máy chủ Cục bộ (Local)

### Cách 1: Chạy trực tiếp trên Windows
Nhấp đúp vào tệp `start_relay.bat` (script tự biên dịch `relay.exe` bằng Go nếu có rồi khởi chạy cổng `:8080` + UDP discovery `:8081`) hoặc chạy bằng Go:
```bash
go run ./cmd/relay -addr :8080
```

### Cách 2: Chạy bằng Docker Compose
```bash
docker compose up -d --build
```
Kiểm tra log:
```bash
docker compose logs -f relay_backend
```

### Biến môi trường cấu hình (`internal/relay/config.go`)

| Biến môi trường | Mặc định | Ý nghĩa |
| :--- | :--- | :--- |
| `PORT` | `8080` | Cổng HTTP/WebSocket lắng nghe |
| `MAX_ACTIVE_BRIDGES` | `200` | Số bridge chuyển tiếp đồng thời tối đa |
| `CHANNEL_QUEUE_SIZE` | `80` | Dung lượng hàng đợi khung tin trong RAM mỗi bridge |
| `SOCKET_BUFFER_BYTES` | `65536` | Kích thước bộ đệm đọc/ghi WebSocket (bytes) |
| `REQUIRE_AUTH_TICKET` | `true` | Bắt buộc kiểm tra `authTicket` khi `ATTACH_STREAM` |
| `MIN_AUTH_TICKET_LENGTH` | `16` | Độ dài tối thiểu của `authTicket` |
| `AUTH_TICKET_SECRET` | `""` | Khóa bí mật tùy chọn nếu bật xác thực mở rộng phía server |
| `RATE_LIMIT_RPS` | `10.0` | Tốc độ request/giây theo IP |
| `RATE_LIMIT_BURST` | `20` | Ngưỡng burst cho mỗi IP bucket |
| `RATE_LIMIT_MAX_BUCKETS` | `10000` | Số IP bucket tối đa trong bộ nhớ |
| `TRUST_PROXY_HEADERS` | `false` | Tin cậy header proxy (`CF-Connecting-IP` / `X-Forwarded-For`) |
| `TRUST_LOOPBACK_PROXY` | `true` | Tin cậy proxy chạy từ loopback (như `cloudflared` local) |
| `PRE_SENDER_WAIT_TIMEOUT_SECONDS` | `30` | Thời gian giữ chỗ nếu Receiver gắn kênh trước Sender (5..120s) |
| `MAX_BRIDGE_TTL_SECONDS` | `3600` | Trần thời gian sống tối đa của một bridge (60..86400s) |
| `RELAY_DISCOVERY_ENABLED` | `true` | Bật/tắt responder UDP LAN Discovery |
| `RELAY_DISCOVERY_PORT` | `8081` | Cổng UDP lắng nghe probe LAN Discovery |

---

## 4. Mở rộng ra Internet bằng Cloudflare Tunnel (Hai máy khác Wi-Fi / 4G)

Khi hai thiết bị Android ở hai mạng khác nhau (ví dụ một máy dùng 4G, một máy dùng Wi-Fi), bạn không cần mở cổng router (Port Forwarding / NAT) hay IP tĩnh. Thư mục `server/` có sẵn `cloudflared.exe` và `start_tunnel.bat`.

### 4.1 Khởi động Cloudflare Tunnel
1. Đảm bảo Relay Server đang chạy tại cổng `8080`.
2. Mở cửa sổ dòng lệnh tại thư mục `server/` và chạy:
   ```cmd
   # Nhấp đúp:
   start_tunnel.bat

   # Hoặc chạy lệnh:
   .\cloudflared.exe tunnel --url http://localhost:8080
   ```
3. Cloudflare sẽ tạo đường hầm HTTPS/WSS và in ra đường dẫn dạng:
   ```text
   https://example-random-subdomain.trycloudflare.com
   ```

### 4.2 Cấu hình trên Ứng dụng Android
- **Cách 1 — Cấu hình trực tiếp trên app (Khuyến nghị, không cần build lại APK):**
  1. Mở ứng dụng `filetransfer`, bấm biểu tượng **Cài đặt ⚙️** ở góc trên bên phải.
  2. Dán URL Cloudflare vừa nhận được vào mục **"Custom Relay Host / URL"** (ví dụ `https://example-random-subdomain.trycloudflare.com`).
  3. Nhấn **Lưu cấu hình**. `NetworkConfig` tự chuẩn hóa thành `wss://example-random-subdomain.trycloudflare.com/v1/stream`. Để rỗng để quay lại chế độ tự động dò LAN / máy ảo.
- **Cách 2 — Cấu hình lúc biên dịch APK (Gradle property / biến môi trường / `local.properties`):**
  > Không nên hardcode IP phát triển hay domain mẫu vào `local.properties` dùng chung. Chỉ truyền các thuộc tính sau khi cần đóng gói cố định với domain Relay thật:
  ```properties
  RELAY_HOST=your-relay-domain.example.com
  RELAY_PORT=443
  ```

---

## 5. Kiểm thử Relay Server
Chạy toàn bộ unit tests và kiểm thử cam kết Zero-Knowledge trong package `internal/relay`:
```bash
go test -v ./internal/relay
```
Bao gồm:
- `zero_knowledge_test.go`: kiểm tra toàn bộ lưu lượng chuyển tiếp không ghi tệp tạm xuống đĩa và kiểm tra bộ giới hạn `IPRateLimiter`.
- `state_machine_test.go`: kiểm tra state machine của `ChannelBridge` (gắn kênh, chờ Sender, TTL, đóng kết nối an toàn).
- `discovery_test.go`: kiểm tra responder UDP LAN Discovery (`:8081`).
- `test/verify_zero_knowledge.sh`: kịch bản xác minh shell cho kiểm thử no-disk-writes.
