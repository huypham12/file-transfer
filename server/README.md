# filetransfer Zero-Knowledge Relay Server

Máy chủ chuyển tiếp Internet không lưu trữ (Stateless In-Memory WebSocket Relay) phục vụ ứng dụng **filetransfer**.

---

## 1. Nguyên tắc An ninh & Cam kết Cốt tử
- **Zero-Knowledge (Không giải mã):** Dữ liệu truyền qua máy chủ là các gói nhị phân đã được mã hóa đầu cuối E2EE (AES-256-GCM với Ephemeral ECDH Key). Relay Server không sở hữu khóa giải mã.
- **No-Disk Storage (Không lưu đĩa):** Dữ liệu dòng byte chuyển tiếp trực tiếp giữa hai socket thông qua goroutine pipe trong RAM. Tuyệt đối không tạo, ghi hoặc lưu trữ tệp trên đĩa cứng máy chủ.
- **Tự động giải phóng:** Khi một trong hai bên ngắt kết nối hoặc hết hạn chờ (60s), cầu nối (`ChannelBridge`) trong RAM lập tức bị hủy bỏ.

---

## 2. Giao thức Kết nối
- Endpoint: `wss://<host>:<port>/v1/stream` (hoặc qua Cloudflare Tunnel: `wss://*.trycloudflare.com/v1/stream`)
- Bản tin bắt tay khởi tạo (`ATTACH_STREAM`):
  ```json
  {
    "action": "ATTACH_STREAM",
    "streamId": "uuid-cua-phien-truyen",
    "role": "SENDER" // hoặc "RECEIVER"
  }
  ```
- Endpoint kiểm tra sức khỏe: `GET /health` (trả về `{"status":"OK"}`)

---

## 3. Khởi Chạy Máy Chủ Cục Bộ (Local)

### Cách 1: Chạy trực tiếp trên Windows
Nhấp đúp vào tệp `start_relay.bat` hoặc chạy qua Go:
```bash
go run cmd/relay/main.go -addr :8080
```

### Cách 2: Chạy bằng Docker Compose
```bash
docker compose up -d --build
```
Kiểm tra log:
```bash
docker compose logs -f relay_backend
```

---

## 4. Mở Rộng Ra Toàn Cầu Bằng Cloudflare Tunnel (Cho Thiết Bị Khác Mạng Wi-Fi / 4G)

Khi hai thiết bị Android ở hai mạng hoàn toàn khác nhau (ví dụ: 1 máy dùng 4G Viettel, 1 máy dùng Wi-Fi gia đình FPT), bạn không cần phải mở cổng router (Port Forwarding / NAT) hay thuê IP tĩnh. Dự án đã tích hợp sẵn công cụ `cloudflared.exe`.

### 4.1 Khởi động Cloudflare Tunnel
1. Đảm bảo Relay Server đang chạy tại cổng `8080`.
2. Mở cửa sổ dòng lệnh tại thư mục `server/` và chạy:
   ```cmd
   # Nhấp đúp:
   start_tunnel.bat
   
   # Hoặc chạy lệnh:
   .\cloudflared.exe tunnel --url http://localhost:8080
   ```
3. Cloudflare sẽ tạo một đường hầm bảo mật HTTPS/WSS hoàn toàn miễn phí và in ra đường dẫn dạng:
   ```text
   +--------------------------------------------------------------------------------------------+
   |  Your quick Tunnel has been created! Visit it at (it may take some time to be reachable):  |
   |  https://example-random-subdomain.trycloudflare.com                                       |
   +--------------------------------------------------------------------------------------------+
   ```

### 4.2 Cấu hình trên Ứng dụng Android
- **Cách cấu hình nhanh trên ứng dụng (Không cần build lại APK):**
  1. Mở ứng dụng `filetransfer` trên điện thoại.
  2. Bấm vào biểu tượng **Cài đặt ⚙️** ở góc trên bên phải màn hình chính.
  3. Tìm đến ô **"Custom Relay Host / URL"**.
  4. Dán đường dẫn Cloudflare vừa nhận được (ví dụ: `https://example-random-subdomain.trycloudflare.com` hoặc `example-random-subdomain.trycloudflare.com`).
  5. Nhấn **Lưu cấu hình**. Ứng dụng sẽ tự động chuyển đổi thành kết nối bảo mật `wss://example-random-subdomain.trycloudflare.com/v1/stream`.
- **Cách cấu hình cố định trước khi build APK (trong `local.properties`):**
  ```properties
  RELAY_HOST=example-random-subdomain.trycloudflare.com
  RELAY_PORT=443
  ```

---

## 5. Kiểm Thử Cam Kết Zero-Knowledge
```bash
go test -v ./internal/relay
```
Bài kiểm thử `TestZeroKnowledge_FullTraffic_NoDiskWrites` xác minh 1 MB dữ liệu truyền qua bộ nhớ RAM pipe mà không có bất kỳ tệp tin nào được ghi xuống đĩa cứng.
