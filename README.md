# 🛡️ filetransfer (SecureDrop Mobile)

> **Hệ thống chia sẻ tệp tin an toàn trực tiếp trên thiết bị Android theo mô hình Ngang hàng (1-N Secure Local Drop & Zero-Knowledge Relay)**  
> Đề tài học phần: **An toàn bảo mật di động** – Khoa Công nghệ thông tin, Học viện Kỹ thuật Mật mã (KMA).

---

<p align="center">
  <img src="docs/logo.png" alt="filetransfer Logo" width="120" />
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android_14+_(API_24--35)-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android Platform" />
  <img src="https://img.shields.io/badge/Language-Kotlin_2.2-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/UI-Jetpack_Compose-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/Backend-Go_1.22_Relay-00ADD8?style=for-the-badge&logo=go&logoColor=white" alt="Go Relay" />
  <img src="https://img.shields.io/badge/Tunnel-Cloudflare_Tunnel-F38020?style=for-the-badge&logo=cloudflare&logoColor=white" alt="Cloudflare Tunnel" />
  <img src="https://img.shields.io/badge/Security-OWASP_MASVS_Aligned-FF6F00?style=for-the-badge&logo=owasp&logoColor=white" alt="OWASP MASVS" />
  <img src="https://img.shields.io/badge/Architecture-Clean_Architecture-brightgreen?style=for-the-badge" alt="Clean Architecture" />
</p>

---

## 📌 BẢNG THÔNG TIN ĐỀ TÀI

* **Tên đề tài:** Phân tích, thiết kế và xây dựng ứng dụng Android chia sẻ tệp tin an toàn trực tiếp giữa các thiết bị.
* **Tên mã dự án:** `filetransfer` *(SecureDrop Mobile / TeamShare)*.
* **Giảng viên hướng dẫn:** ThS. **Thái Thị Thanh Vân**.
* **Đơn vị đào tạo:** Khoa Công nghệ thông tin – **Học viện Kỹ thuật Mật mã**.
* **Nhóm sinh viên thực hiện:**
  1. **Phạm Văn Huy** – Lớp CT070326
  2. **Lê Vĩnh Hà** – Lớp CT070315
  3. **Hoàng Văn Sang** – Lớp CT070150
* **Tư tưởng cốt lõi (Core Principle):** **Security by Design** – Tích hợp các giải pháp an toàn và bảo mật vào mọi khâu trong thiết kế luồng nghiệp vụ. Ứng dụng bảo vệ dữ liệu xuyên suốt 3 trạng thái:
  * **Data-in-Transit (Dữ liệu truyền trên mạng):** Kênh P2P Socket bảo mật, mã hóa đầu cuối E2EE (AES-256-GCM + SAS Code) qua Direct LAN hoặc Cloudflare Relay.
  * **Data-at-Rest (Dữ liệu lưu trữ trên máy):** Scoped Storage, cơ sở dữ liệu Room mã hóa toàn diện qua SQLCipher, chống trích xuất dữ liệu rác (Anti-Forensics Safe Wipe 0x00).
  * **Data-in-Process (Dữ liệu trong RAM/Hệ điều hành):** Buffer tuần hoàn `BufferPoolManager` giải phóng byte `0x00`, Android Keystore (TEE/StrongBox) không thể trích xuất khóa, chống tràn RAM DoS, `FLAG_SECURE` chống chụp màn hình.

---

## 📖 MỤC LỤC
1. [Giới thiệu bài toán & Mục tiêu](#1-giới-thiệu-bài-toán--mục-tiêu)
2. [Kiến trúc hệ thống & Hai kênh truyền tải](#2-kiến-trúc-hệ-thống--hai-kênh-truyền-tải)
3. [8 Trụ cột An toàn & Bảo mật nổi bật](#3-8-trụ-cột-an-toàn--bảo-mật-nổi-bật)
4. [Cấu trúc mã nguồn](#4-cấu-trúc-mã-nguồn)
5. [Yêu cầu môi trường & Cài đặt](#5-yêu-cầu-môi-trường--cài-đặt)
6. [Hướng dẫn khởi chạy từng bước (Quickstart)](#6-hướng-dẫn-khởi-chạy-từng-bước-quickstart)
   - [Bước 1: Tải mã nguồn & Cấu hình Git Hook](#bước-1-tải-mã-nguồn--cấu-hình-git-hook)
   - [Bước 2: Cấu hình môi trường mạng (`local.properties`)](#bước-2-cấu-hình-môi-trường-mạng-localproperties)
   - [Bước 3: Khởi chạy Relay Server & Mở Internet bằng Cloudflare Tunnel](#bước-3-khởi-chạy-relay-server--mở-internet-bằng-cloudflare-tunnel)
   - [Bước 4: Biên dịch và cài đặt ứng dụng Android](#bước-4-biên-dịch-và-cài-đặt-ứng-dụng-android)
7. [Kịch bản trải nghiệm thực tế (Walkthrough Demo)](#7-kịch-bản-trải-nghiệm-thực-tế-walkthrough-demo)
   - [Kịch bản 1: Cùng mạng Wi-Fi (Direct P2P LAN 1-N)](#kịch-bản-1-chia-sẻ-tệp-qua-mạng-nội-bộ-wi-fi-direct-p2p-lan)
   - [Kịch bản 2: Không có Camera / Máy ảo (Manual Code & Smart Clipboard)](#kịch-bản-2-chia-sẻ-khi-không-có-camera-hoặc-trên-máy-ảo-manual-code--clipboard)
   - [Kịch bản 3: Khác mạng Wi-Fi / 4G (Qua Cloudflare Tunnel Relay)](#kịch-bản-3-chia-sẻ-qua-internet-khi-hai-máy-khác-mạng-wi-fi--4g-qua-cloudflare-tunnel)
8. [Kiểm thử & Đảm bảo chất lượng (QA & Tests)](#8-kiểm-thử--đảm-bảo-chất-lượng-qa--tests)
9. [Xử lý sự cố thường gặp (Troubleshooting / FAQ)](#9-xử-lý-sự-cố-thường-gặp-troubleshooting--faq)
10. [Quy chuẩn đóng góp & Tài liệu tham khảo](#10-quy-chuẩn-đóng-góp--tài-liệu-tham-khảo)

---

## 1. GIỚI THIỆU BÀI TOÁN & MỤC TIÊU

### 1.1 Vấn đề thực tiễn
Hiện nay, việc chia sẻ tệp tin giữa các thiết bị di động thường gặp các vấn đề lớn về bảo mật và tiện ích:
* **Phụ thuộc vào máy chủ đám mây của bên thứ ba** (Google Drive, Zalo, Telegram, Messenger...): Tệp tin bị tải lên server trung gian, có nguy cơ lộ lọt dữ liệu riêng tư, bị quét nội dung và phụ thuộc vào tốc độ mạng Internet.
* **Chia sẻ qua Bluetooth:** Tốc độ rất chậm (chỉ từ 1–2 Mbps), không phù hợp cho tệp lớn.
* **AirDrop / Quick Share:** Thường bị giới hạn trong hệ sinh thái thiết bị cùng hãng, nguy cơ lộ định danh thiết bị ở chế độ công khai (Device Tracking).

### 1.2 Giải pháp của `filetransfer`
`filetransfer` là giải pháp chia sẻ tệp tin di động **Local-First**, ưu tiên truyền trực tiếp qua mạng nội bộ mà không cần Internet, đồng thời sẵn sàng chuyển tiếp an toàn khi ở ngoài Internet:
* **Hỗ trợ chia sẻ linh hoạt:** Gửi 1 tệp lẻ (`SINGLE_FILE`) hoặc một gói nhiều tệp tin (`BATCH_FILES`) được nén/bung luồng an toàn.
* **Tốc độ cao trên LAN:** Truyền trực tiếp qua TCP TLS mTLS (Port `8889`, chunk `256 KB`) trong mạng Wi-Fi / Hotspot cục bộ mà **không cần Internet hay Relay Server**.
* **Mô hình 1-1 và 1-N:** Một thiết bị phát phục vụ mặc định tối đa **5 thiết bị nhận** (tùy chọn trong Cài đặt `1, 2, 3, 5, 8` theo ngưỡng cấp phát của `BufferPoolManager`).
* **Chuyển tiếp liên mạng khi cần:** Khi hai máy khác mạng Wi-Fi / dùng 4G hoặc không kết nối trực tiếp được, ứng dụng sử dụng **Go Zero-Knowledge Relay (`:8080`)** kết hợp **Cloudflare Tunnel (`wss://*.trycloudflare.com`)** hoặc tự dò Relay trong LAN qua **UDP Discovery (`:8081`)**.
* **Kho bảo mật (Secure Vault) & Lịch sử 4 trạng thái:** Sau khi nhận tệp, người dùng có thể xem trực tiếp, lưu bản sao / chuyển ra `Downloads/filetransfer`, hoặc bấm **Cất vào Kho bảo mật** 1 chạm để mã hóa cục bộ bằng **Tink Streaming AEAD** kết hợp **mã PIN 6 số** (PBKDF2 150.000 vòng + AndroidKeyStore) và thêm trực tiếp tệp từ bộ nhớ thiết bị (`+ Thêm tệp từ thiết bị`).

---

## 2. KIẾN TRÚC HỆ THỐNG & HAI KÊNH TRUYỀN TẢI

Dự án được xây dựng theo kiến trúc **Clean Architecture** kết hợp mô hình **MVI / MVVM** trên nền Jetpack Compose, phân tách rõ ràng trách nhiệm giữa các tầng:

```mermaid
flowchart TD
    subgraph UI ["Tầng Trình diễn (Presentation Layer)"]
        UI_Home["HomeScreen / SenderScreen / ReceiverScreen"]
        UI_VM["SenderViewModel / ReceiverViewModel / TransferViewModel"]
    end

    subgraph Domain ["Tầng Nghiệp vụ (Domain Layer)"]
        UC_Create["CreateSenderSessionUseCase"]
        UC_Scan["ScanQrTokenUseCase"]
        UC_Storage["CheckReceiverStorageUseCase (StatFs)"]
        UC_Checksum["VerifyChecksumUseCase (SHA-256)"]
        UC_Biometric["AuthenticateBiometricUseCase"]
    end

    subgraph Core ["Tầng Động cơ Cốt lõi (Core Engine)"]
        Coord["TransferCoordinator (Nhạc trưởng định tuyến)"]
        LanEng["LanTransferEngine (Port 8889 / 1-N TLS mTLS)"]
        RelayEng["RelayClientEngine (WebSocket TLS mTLS)"]
        BufMgr["BufferPoolManager (Pool 32 x 256KB, tối đa 8 máy nhận)"]
        SafeExt["SafeStreamExtractor (Chống Zip Slip)"]
        Crypto["Crypto & VaultCrypto (HKDF, TLS mTLS, Tink AEAD)"]
    end

    subgraph Data ["Tầng Dữ liệu & Bền vững (Data Layer)"]
        RoomDB[("Room Database (Mã hóa SQLCipher)")]
        AuditLog["AuditLogDao (Lịch sử & Chữ ký biên nhận)"]
    end

    subgraph Platform ["Tầng Nền tảng Android (Platform OS)"]
        Keystore["Android Keystore (TEE / StrongBox)"]
        Biometrics["Android BiometricPrompt"]
        SAF["Scoped Storage / FileProvider"]
        FGService["TransferForegroundService (dataSync)"]
    end

    UI --> Domain
    Domain --> Core
    Domain --> Data
    Core --> Platform
    Data --> Platform
```

### Hai kênh truyền tải (Dual Transfer Modes)

```mermaid
flowchart LR
    Sender["📱 Máy Gửi (Sender)"]
    Receiver["📱 Máy Nhận (Receiver)"]

    subgraph K1 ["⚡ KÊNH 1: DIRECT LAN P2P (Cùng Wi-Fi)"]
        direction TB
        L1["Kết nối trực tiếp Socket TCP :8889"]
        L2["Tốc độ 25 - 45 MB/s (1-N Drop)"]
        L3["100% Serverless - Không qua Internet"]
    end

    subgraph K2 ["🌐 KÊNH 2: CLOUDFLARE RELAY (Khác mạng Wi-Fi / 4G)"]
        direction TB
        R1["Cloudflare Quick Tunnel (trycloudflare.com)"]
        R2["Máy chủ Go Zero-Knowledge Relay (:8080)"]
        R3["Mã hóa E2EE AES-256-GCM + SAS Code 6 số"]
    end

    Sender == LAN == K1 == LAN ==> Receiver
    Sender == Internet == K2 == Internet ==> Receiver
```

| Tiêu chí | Kênh 1: Direct P2P LAN (1-N Drop) | Kênh 2: Zero-Knowledge Relay qua Cloudflare (1-1 Drop) |
| :--- | :--- | :--- |
| **Môi trường** | Chung mạng Wi-Fi nội bộ / Hotspot di động | **Khác hoàn toàn mạng Wi-Fi, dùng 4G/5G**, hoặc Wi-Fi bật **AP Isolation** |
| **Cơ chế** | Kết nối trực tiếp qua TCP Socket (Port 8889) | WebSocket nhị phân (`/v1/stream`) qua **Cloudflare Tunnel (`wss://*.trycloudflare.com`)** |
| **Mở mạng Internet** | Không cần | **Tự động 100% qua `cloudflared.exe`** (Không cần mở cổng Modem, không cần IP tĩnh) |
| **Quy mô phiên** | **1 Người gửi $\rightarrow$ Tối đa 5–8 Người nhận** đồng thời (cấu hình trong Cài đặt) | **1-1 hoặc tuần tự 1-N theo phiên** qua Go Relay Bridge (`ChannelBridge`) |
| **Tốc độ** | Rất cao (trực tiếp Wi-Fi / Hotspot LAN) | Phụ thuộc tốc độ Internet / 4G và tunnel |
| **Bảo mật** | TLS 1.3/1.2 mTLS + ghim chứng chỉ `fp` trong QR v2, SHA-256 stream check | **TLS mTLS đầu cuối bên trong WebSocket** + ghim chứng chỉ `fp` (Zero-Knowledge với Relay/Cloudflare) |
| **Lưu trữ Server** | **Không có server** (Hoàn toàn Serverless) | **In-memory RAM pipe, KHÔNG lưu đĩa** (Zero-Knowledge) |

---

## 3. 8 TRỤ CỘT AN TOÀN & BẢO MẬT NỔI BẬT

Dự án hiện thực hóa trọn vẹn tiêu chuẩn an ninh di động **OWASP MASVS** và yêu cầu khắt khe của môn học:

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                       filetransfer SECURITY ARCHITECTURE                    │
├───────────────────────────────────┬─────────────────────────────────────────┤
│ 1. Ghép đôi ngoài băng (OOB QR)   │ 2. Minh bạch danh tính & Phê duyệt      │
│    Chống 100% tấn công MitM       │    Hiển thị model máy, Auto/Manual mode │
├───────────────────────────────────┼─────────────────────────────────────────┤
│ 3. Mã hóa đầu cuối (E2EE)         │ 4. Bảo vệ phần cứng Keystore & Vân tay  │
│    Ephemeral ECDH + AES-256-GCM   │    Khóa nằm trong TEE, BiometricPrompt  │
├───────────────────────────────────┼─────────────────────────────────────────┤
│ 5. Chống cạn kiệt bộ nhớ (DoS)    │ 6. Khử độc tên file & Chống Zip Slip    │
│    StatFs kiểm tra + 50MB an toàn │    Canonical path check, Strip path     │
├───────────────────────────────────┼─────────────────────────────────────────┤
│ 7. Toàn vẹn & Tiêu hủy an toàn    │ 8. Phòng thủ cấp Android OS             │
│    SHA-256 stream + Wipe byte 0x00│    SAF, FileProvider, FLAG_SECURE       │
└───────────────────────────────────┴─────────────────────────────────────────┘
```

1. **Ghép đôi ngoài băng (Out-of-Band Pairing via QR v2):**
   * Người phát sinh mã QR v2 chứa bí mật OOB 32-byte (`k`), thời hạn hiệu lực mặc định **5 phút (300s)** và dấu vân tay SHA-256 chứng chỉ TLS (`fp`) từ Android Keystore để ghim chứng chỉ chống MitM.
   * Người nhận quét mã bằng CameraX/ML Kit, hoặc dùng **Nhập mã chia sẻ thủ công / Smart Clipboard** trên máy ảo không có camera.
2. **Minh bạch danh tính phần cứng & Phê duyệt thiết bị:**
   * Hiển thị rõ ràng tên hãng và model phần cứng máy nhận (ví dụ: `Xiaomi Redmi Turbo 4 Pro`, `Samsung Galaxy S23`).
   * Hỗ trợ 2 chế độ chia sẻ: **Tự động (Auto-Accept)** hoặc **Phê duyệt thủ công (Manual Approval)**.
3. **Mã hóa đầu cuối Zero-Knowledge (E2EE):**
   * Trao đổi khóa tạm thời qua đường cong elip ECDH P-256, dẫn xuất khóa phiên qua HKDF-SHA256, mã hóa dòng dữ liệu bằng AES-256-GCM.
   * Sinh mã đối soát **SAS (Short Authentication String) 6 chữ số** trên cả hai máy để đối chiếu chống tấn công mạo danh Relay/Cloudflare.
4. **Android Keystore (TEE/StrongBox) & Sinh trắc học BiometricPrompt:**
   * Cặp khóa bí mật được lưu trữ trong phân vùng phần cứng bảo mật riêng biệt (TEE), không thể bị root hoặc trích xuất ra ngoài.
   * Xác thực vân tay / khuôn mặt (có fallback mã PIN màn hình khóa) khi phát tệp hoặc mở tệp đã nhận.
5. **Phòng thủ cạn kiệt bộ nhớ (Storage DoS Defense):**
   * Sử dụng `StatFsStorageAuditor` đo đạc dung lượng bộ nhớ khả dụng thực tế trước khi tải. Bắt buộc bộ nhớ trống phải lớn hơn: $\text{Kích thước tệp} + 50\text{ MB}$ (ngưỡng an toàn hệ thống).
6. **Khử độc tên tệp & Triệt tiêu lỗ hổng Zip Slip:**
   * `FilenameSanitizer` loại bỏ các ký tự nguy hiểm (`../`, `\`, ký tự điều khiển).
   * `SafeStreamExtractor` kiểm tra `canonicalPath` ngăn chặn ghi đè tệp hệ thống khi bung nén gói nhiều tệp tin (`BATCH_FILES`).
7. **Bộ đệm tuần hoàn, Dọn dẹp an toàn & Kho bảo mật (Secure Vault):**
   * `BufferPoolManager` tái sử dụng khối đệm `256 KB` (`IO_BUFFER_BYTES = 64 KB`), kiểm soát trượt dữ liệu `4 MB` để tránh tràn RAM.
   * Nếu phiên truyền bị hủy hoặc sai mã băm SHA-256, `SafeFileDeleter` thực hiện **ghi đè byte `0x00`** (best effort) trước khi xóa tệp tạm trên đĩa.
   * **Kho bảo mật (`VaultRepositoryImpl` + `VaultCrypto`):** Bảo vệ tệp đã nhận hoặc tệp thêm trực tiếp từ bộ nhớ máy bằng **Tink Streaming AEAD (`AES256_GCM_HKDF_1MB`)** và **1 mã PIN 6 số duy nhất** cho cả kho (**PBKDF2 150.000 vòng** + **AndroidKeyStore AES-GCM key-wrapping**, khóa theo thời gian tăng dần khi nhập sai, tự động khóa khi rời màn Kho/tắt màn hình và miễn khóa 1 lần khi dùng system SAF picker).
8. **Bảo mật cấp Hệ điều hành Android:**
   * Tệp nhận mới được lưu gọn trong vùng riêng tư ứng dụng (`files/transfers/completed/`), chỉ xuất ra thư mục công cộng `Downloads/filetransfer` hoặc mở qua `FileProvider` + `BiometricPrompt` khi người dùng chủ động thao tác; Lịch sử theo dõi rõ 4 trạng thái vị trí (`Trong ứng dụng`, `Trong Kho bảo mật`, `Trong Kho + còn bản tạm`, `Đã chuyển ra Tải xuống`).
   * Kích hoạt `FLAG_SECURE` trên màn hình Kho bảo mật và các màn nhạy cảm (ở Debug build có tùy chọn nhà phát triển cho phép chụp màn hình).
   * Duy trì truyền ngầm qua `Foreground Service (dataSync)` kèm `WakeLock` & `WifiLock`, và mã hóa toàn bộ Room Database (`transfer_sessions`, `audit_logs`, `vault_*`) bằng **SQLCipher**.

---

## 4. CẤU TRÚC MÃ NGUỒN

```text
file-transfer/
├── app/                                 # Ứng dụng Android Client (Kotlin + Jetpack Compose)
│   └── src/
│       ├── main/
│       │   ├── java/com/filetransfer/app/
│       │   │   ├── core/                # Động cơ cốt lõi (Core Engine)
│       │   │   │   ├── constant/        # AppConstants (Single Source of Truth cho port, buffer, timeout, storage)
│       │   │   │   ├── network/         # TLS mTLS Pinning, WebSocket & TCP ByteTransport
│       │   │   │   ├── platform/        # NetworkConfig (Zero-Config LAN Discovery :8081), AppPreferences, SAF
│       │   │   │   ├── protocol/        # Giao thức nhị phân Binary Frame & ConnectAcceptedPayload
│       │   │   │   ├── security/        # Android Keystore, VaultCrypto (Tink AEAD + PBKDF2 6-PIN), Sanitizer
│       │   │   │   ├── storage/         # SAF Export, FileProviderGateway, SafeFileDeleter, VaultFileAccess
│       │   │   │   └── transfer/        # TransferCoordinator, LanTransferEngine, RelayClientEngine, BufferPool
│       │   │   ├── data/                # Room Database mã hóa SQLCipher (v7), DAO, Transfer/Vault/Audit Repositories
│       │   │   ├── domain/              # Bounded Context Models, Repository Contracts, UseCases (Transfer & Vault)
│       │   │   └── presentation/        # Jetpack Compose Screens (Home, Send, QR, Scan, Progress, History, Vault, Audit)
│       │   └── res/                     # strings.xml, strings_vault.xml, XML backup/extraction & FileProvider paths
│       └── test/                        # 61 bộ kiểm thử Unit Test, Integration Test và E2E (JVM)
├── server/                              # Zero-Knowledge Relay Server (Go 1.22) & Cloudflare Tunnel
│   ├── cmd/relay/main.go                # Điểm khởi chạy máy chủ Relay
│   ├── internal/relay/                  # Hub điều phối, WebSocket stream bridge, Zero-Knowledge test
│   ├── cloudflared.exe                  # Công cụ Cloudflare Tunnel chính thức (mở Internet ra toàn cầu)
│   ├── start_tunnel.bat                 # Script nhấp đúp mở Cloudflare Tunnel tới cổng 8080
│   ├── start_relay.bat                  # Script nhấp đúp khởi động nhanh Relay trên Windows
│   ├── Dockerfile                       # Đóng gói container Docker máy chủ Relay
│   ├── docker-compose.yml               # Cấu hình triển khai nhanh Relay + Nginx SSL
│   ├── nginx.conf                       # Cấu hình Nginx SSL Reverse Proxy
│   └── README.md                        # Hướng dẫn chi tiết máy chủ Relay & Cloudflare Tunnel
├── scripts/                             # Kịch bản tự động hóa hỗ trợ
│   ├── benchmark_profiler.ps1           # Đo kiểm RAM/CPU/Pin thiết bị Android qua ADB
│   └── generate_release_keystore.ps1    # Tự động sinh cặp khóa ký phát hành ứng dụng (JKS)
├── docs/                                # Kho tài liệu đặc tả kiến trúc học thuật KMA
│   ├── srs.md                           # Đặc tả yêu cầu phần mềm (SRS v4.2.0)
│   ├── sad.md                           # Thiết kế kiến trúc phần mềm (SAD v4.2.0)
│   ├── sdd.md                           # Thiết kế chi tiết hệ thống (SDD v4.2.0)
│   ├── thu-tu-doc-code.md               # Lộ trình đọc mã nguồn theo 8 Stage & 3 Kịch bản
│   └── img/                             # Ảnh chụp màn hình ứng dụng & sơ đồ minh họa
├── build.gradle.kts                     # Cấu hình Gradle gốc (Root build script)
├── settings.gradle.kts                  # Cấu hình module dự án
└── COMMIT_CONVENTION.md                 # Quy chuẩn commit Conventional Commits của dự án
```

---

## 5. YÊU CẦU MÔI TRƯỜNG & CÀI ĐẶT

### 5.1 Yêu cầu hệ thống
* **Hệ điều hành:** Windows 10/11, macOS, hoặc Linux.
* **Android Studio:** Bản Koala (2024.1.1) hoặc Ladybug (2024.2.1) trở lên.
* **Java Development Kit (JDK):** JDK 17 hoặc JDK 21 (đi kèm sẵn trong Android Studio JBR).
* **Android SDK:**
  * `minSdk`: **24** (Android 7.0 Nougat trở lên).
  * `targetSdk`: **35** (Android 15).
  * `compileSdk`: **37**.
* **Go Compiler (Tùy chọn khi chạy Relay):** Go phiên bản **1.22** trở lên (hoặc chạy trực tiếp file thực thi / Docker).
* **Cloudflare Tunnel:** Đã tích hợp sẵn file thực thi `server/cloudflared.exe`.

### 5.2 Thiết bị chạy thử nghiệm
* **Tùy chọn A (Tốt nhất):** 02 thiết bị Android thật, kết nối cùng một mạng Wi-Fi hoặc dùng 4G (để thử nghiệm quét Camera QR và cảm biến vân tay).
* **Tùy chọn B:** 02 máy ảo Android (AVD) chạy Android 10+ (API 29-35). *Lưu ý: Trên máy ảo có thể dùng tính năng Nhập mã chia sẻ thủ công / Smart Clipboard.*

---

## 6. HƯỚNG DẪN KHỞI CHẠY TỪNG BƯỚC (QUICKSTART)

### Bước 1: Tải mã nguồn & Cấu hình Git Hook
Mở PowerShell hoặc Terminal:
```bash
git clone https://github.com/huypham12/file-transfer.git
cd file-transfer

# Kích hoạt Git hook kiểm tra commit message theo Conventional Commits
./gradlew installGitHooks
```

---

### Bước 2: Cấu hình môi trường (`local.properties`)
Mở tệp `local.properties` tại thư mục gốc của dự án (nếu chưa có, hãy tạo mới). Bắt buộc khai báo đường dẫn SDK; các biến Relay chỉ cần thêm khi bạn muốn đóng gói sẵn địa chỉ server cố định:

```properties
sdk.dir=D\:\\android-sdk

# Không cần hardcode IP phát triển:
# - Cùng Wi-Fi: App ưu tiên truyền trực tiếp P2P (8889) và tự dò Go Relay qua UDP (:8081)
# - Máy ảo AVD: Tự động dùng 10.0.2.2:8080 khi chạy trên Emulator
# - Internet (Cloudflare Tunnel): Dán URL vào phần Cài đặt trong app (không cần build lại)
#
# Chỉ khai báo khi muốn cố định lúc build (Gradle hỗ trợ đọc qua -P, ENV hoặc local.properties):
# RELAY_HOST=your-relay-domain.example.com
# RELAY_PORT=443
# LAN_PORT=8889
```

---

### Bước 3: Khởi chạy Relay Server & Mở Internet bằng Cloudflare Tunnel

> **Lưu ý:**
> * Nếu hai thiết bị **chung mạng Wi-Fi**, ứng dụng truyền P2P trực tiếp qua cổng 8889 mà **không cần** bật Relay hay Cloudflare.
> * Khi hai thiết bị **khác hoàn toàn mạng Wi-Fi (hoặc dùng 4G/5G)**, hãy làm theo các bước dưới đây để mở Relay Server ra Internet toàn cầu hoàn toàn miễn phí:

#### 3.1 Khởi động Relay Server nội bộ (Cổng 8080)
Mở một cửa sổ dòng lệnh tại thư mục `server/`:
```cmd
cd server

# Cách nhanh nhất trên Windows: Nhấp đúp vào start_relay.bat
start_relay.bat

# Hoặc dùng lệnh Go:
go run cmd/relay/main.go -addr :8080
```
*Kiểm tra sức khỏe Relay:* Mở trình duyệt vào `http://localhost:8080/health` $\rightarrow$ Trả về JSON dạng `{"status":"UP","service":"filetransfer-zero-knowledge-relay",...}`. Đồng thời Relay tự mở **UDP Discovery (:8081)** để các máy cùng Wi-Fi tự tìm thấy nhau mà không cần nhập IP thủ công.

#### 3.2 Khởi động Cloudflare Tunnel (Mở đường hầm Internet ra toàn cầu)
Mở thêm **một cửa sổ dòng lệnh thứ hai** tại thư mục `server/` và chạy:
```cmd
cd server

# Cách nhanh nhất: Nhấp đúp vào start_tunnel.bat
start_tunnel.bat

# Hoặc chạy lệnh trực tiếp bằng cloudflared.exe có sẵn:
.\cloudflared.exe tunnel --url http://localhost:8080
```
Sau vài giây, Cloudflare sẽ cấp một đường hầm HTTPS bảo mật và hiển thị một đường link dạng:
```text
+--------------------------------------------------------------------------------------------+
|  Your quick Tunnel has been created! Visit it at (it may take some time to be reachable):  |
|  https://quick-sample-tunnel-abc123.trycloudflare.com                                      |
+--------------------------------------------------------------------------------------------+
```
*(Hãy copy đường dẫn `https://quick-sample-tunnel-abc123.trycloudflare.com` này).*

#### 3.3 Thiết lập URL Cloudflare vào ứng dụng Android
Bạn có thể cấu hình linh hoạt theo 2 cách:

* **Cách 1: Thiết lập trực tiếp trên màn hình điện thoại (Tiện lợi nhất - Không cần build lại APK):**
  1. Mở app `filetransfer` trên cả 2 điện thoại.
  2. Bấm vào biểu tượng **Cài đặt ⚙️** ở góc trên bên phải màn hình chính.
  3. Cuộn xuống phần **Cài đặt nâng cao / Cấu hình mạng**.
  4. Tại ô **"Custom Relay Host / URL"**, dán link vừa copy (ví dụ: `https://quick-sample-tunnel-abc123.trycloudflare.com` hoặc `quick-sample-tunnel-abc123.trycloudflare.com`).
  5. Bấm **Lưu cấu hình**. Ứng dụng sẽ tự động phân tích và chuyển sang kết nối WebSocket bảo mật:  
     `wss://quick-sample-tunnel-abc123.trycloudflare.com/v1/stream`.
* **Cách 2: Cấu hình cố định trước khi build APK trong `local.properties`:**
  ```properties
  RELAY_HOST=quick-sample-tunnel-abc123.trycloudflare.com
  RELAY_PORT=443
  ```

---

### Bước 4: Biên dịch và Cài đặt Ứng Dụng Android
Mở thư mục `file-transfer` bằng **Android Studio**, chờ Gradle đồng bộ hoàn tất (Sync Project with Gradle Files).

* **Chạy bằng nút Run trên giao diện:** Chọn thiết bị/máy ảo và nhấn **Run ▶️** (Shift + F10).
* **Hoặc biên dịch qua dòng lệnh:**
  ```powershell
  # Biên dịch bản Debug APK
  ./gradlew assembleDebug

  # Cài đặt trực tiếp lên thiết bị đang cắm qua ADB
  ./gradlew installDebug
  ```
  *Tệp APK sau khi xuất xưởng sẽ nằm tại: `app/build/outputs/apk/debug/app-debug.apk`.*

---

## 7. KỊCH BẢN TRẢI NGHIỆM THỰC TẾ (WALKTHROUGH DEMO)

Để người dùng và ban giám khảo dễ dàng hình dung quy trình vận hành, dưới đây là các kịch bản demo tiêu chuẩn:

```text
[Thiết bị Gửi (Sender)]                                       [Thiết bị Nhận (Receiver)]
          │                                                               │
          ├──────── 1. Chọn tệp & Nhấn "Tạo mã nhận tệp"                   │
          │         (Tạo phiên, sinh QR v2 mang OOB secret & cert fp)     │
          │                                                               │
          │                               2. Mở "Nhận tệp" ───────────────┤
          │                                  (Quét mã QR hoặc Nhập mã)    │
          │                                                               │
          │◄─────── 3. Gửi yêu cầu kết nối qua TLS mTLS ──────────────────┤
          │            (Hiển thị model máy: "Xiaomi / Samsung...")        │
          │                                                               │
          ├──────── 4. Nhấn "Chấp nhận" (hoặc Cho phép tự động)           │
          │                                                               │
          ├════════ 5. Truyền luồng TLS qua LAN / Relay (256KB chunks) ══►│
          │            (BufferPoolManager + Sliding Window 4MB)           │
          │                                                               │
          │                               6. Kiểm tra SHA-256 & Lựa chọn ─┤
          │                                  (Mở tệp / Lưu Tải xuống /    │
          │                                   Cất vào Kho bảo mật PIN 6 số)│
          │                                                               │
          ├──────── 7. Lưu Lịch sử & Audit Log (Room + SQLCipher) ────────┤
```

### Kịch bản 1: Chia sẻ tệp qua mạng nội bộ Wi-Fi (Direct P2P LAN 1-N)
1. **Thiết bị A (Sender):** Vào **"Gửi tệp"** $\rightarrow$ Chọn tệp/nhiều tệp $\rightarrow$ Chọn chế độ duyệt (*Duyệt từng thiết bị* hoặc *Cho phép tự động*) $\rightarrow$ Bấm **"Tạo mã nhận tệp"**.
2. **Thiết bị B (Receiver):** Vào **"Nhận tệp"** $\rightarrow$ Quét mã QR trên màn hình Thiết bị A.
3. **Phê duyệt & Truyền tải:** Thiết bị A nhận yêu cầu kèm model Thiết bị B $\rightarrow$ Nhấn **"Chấp nhận"**. Hai máy truyền trực tiếp qua TLS Socket cổng `8889` không cần Relay.
4. **Hậu xử lý:** Nhận xong tự kiểm tra SHA-256 và lưu trong vùng ứng dụng; trên màn hình **Hoàn tất** hoặc **Lịch sử chia sẻ**, người dùng chọn **Mở tệp**, **Lưu vào thư mục Tải xuống**, hoặc bấm **Cất vào Kho bảo mật** (mã hóa với mã PIN 6 chữ số).

---

### Kịch bản 2: Chia sẻ khi không có Camera hoặc trên Máy ảo (Manual Code & Clipboard)
1. Trên màn hình mã QR của Thiết bị A: Nhấn nút **"Sao chép mã chia sẻ"**.
2. Trên Thiết bị B: Mở **"Nhận tệp"** $\rightarrow$ Nhấn **"Nhập mã thủ công"** (hoặc dùng **Smart Clipboard** nếu hệ thống gợi ý từ bộ nhớ tạm) $\rightarrow$ Dán mã và bấm **"Kết nối"**.

---

### Kịch bản 3: Chia sẻ qua Internet khi hai máy khác mạng Wi-Fi / 4G (qua Cloudflare Tunnel)
1. **Khởi động Relay & Tunnel trên máy tính:** Chạy `server/start_relay.bat` và `server/start_tunnel.bat` để lấy link `https://*.trycloudflare.com`.
2. **Cấu hình trên 2 điện thoại:** Cả Thiết bị A (ví dụ: dùng 4G) và Thiết bị B (dùng Wi-Fi) mở **Cài đặt ⚙️** $\rightarrow$ Dán link Cloudflare vào mục **"Custom Relay Host / URL"**.
3. **Thao tác gửi nhận:** Thiết bị A bấm **"Tạo mã nhận tệp"**; khi Thiết bị B không thể kết nối trực tiếp LAN, hai máy tự chuyển tiếp đầu cuối qua WebSocket TLS mTLS trên Relay/Cloudflare (có thể đối chiếu mã bảo mật trên màn hình khi dùng chế độ tự động qua Internet).

---

## 8. KIỂM THỬ & ĐẢM BẢO CHẤT LƯỢNG (QA & TESTS)

Dự án sở hữu bộ kiểm thử tự động toàn diện bao quát từ tầng mật mã học, giao thức mạng, tầng dữ liệu đến các bài kiểm thử E2E tích hợp:

### 8.1 Chạy 61 bộ kiểm thử Android Client
Chạy lệnh kiểm thử đơn vị và tích hợp từ thư mục gốc:
```powershell
./gradlew testDebugUnitTest
```
*Các nhóm test tiêu biểu:*
* `BinaryFrameProtocolTest`: Kiểm tra đóng/mở gói khung tin nhị phân của giao thức.
* `SessionSecretDeriverTest` & `VaultCryptoTest`: Kiểm thử dẫn xuất bí mật HKDF và PBKDF2/Tink của Kho bảo mật.
* `ZipSlipVulnerabilityTest` & `FilenameSanitizerTest`: Kiểm chứng triệt tiêu lỗ hổng Zip Slip và Path Traversal.
* `StatFsAuditorTest` & `BufferPoolMemoryBenchmarkTest`: Kiểm chứng phòng thủ Storage DoS và ngân sách bộ đệm RAM.
* `VaultViewModelTest`, `HistoryViewModelTest`, `SenderViewModelTest`, `ReceiverViewModelTest`, `NetworkConfigDiscoveryTest`: Kiểm thử trạng thái Kho bảo mật, Lịch sử 4 trạng thái và UDP Relay Discovery.
* `LanTransferE2ETest` & `RelayTransferE2ETest`: Kịch bản truyền nhận hoàn chỉnh.

### 8.2 Chạy kiểm thử Máy chủ Chuyển tiếp Go Relay
Xác minh cam kết Zero-Knowledge (truyền thuần trên RAM, không ghi đĩa):
```bash
cd server
go test -v ./internal/relay
```
*Bài kiểm thử `TestZeroKnowledge_FullTraffic_NoDiskWrites` sẽ mô phỏng đẩy 1 MB dữ liệu nhị phân qua WebSocket và quét kiểm tra toàn bộ thư mục tạm `os.TempDir()` để đảm bảo không một byte nào bị ghi xuống đĩa.*

### 8.3 Đo kiểm hiệu năng thực tế qua ADB
Sử dụng script PowerShell đã chuẩn bị sẵn để theo dõi mức chiếm dụng RAM (Memory PSS), CPU % và tiêu thụ Pin:
```powershell
.\scripts\benchmark_profiler.ps1 -PackageName "com.filetransfer.app" -DurationSeconds 60
```
*Dữ liệu sẽ được xuất ra tệp `benchmark_metrics.csv` phục vụ vẽ đồ thị đánh giá hiệu năng.*

### 8.4 Sinh cặp khóa phát hành (Release Keystore)
Tự động sinh Keystore ECDSA secp256r1 phục vụ đóng gói Release APK:
```powershell
.\scripts\generate_release_keystore.ps1
```

---

## 9. XỬ LÝ SỰ CỐ THƯỜNG GẶP (TROUBLESHOOTING / FAQ)

* **Hỏi: Hai điện thoại ở hai nơi khác nhau, dùng 2 mạng Wi-Fi khác nhau hoặc 4G thì làm thế nào để truyền file?**
  * **Giải thích & Khắc phục:** Bạn chỉ cần khởi động Relay Server và mở Cloudflare Tunnel bằng cách chạy `start_relay.bat` và `start_tunnel.bat` trong thư mục `server/`. Sau đó lấy link `https://*.trycloudflare.com` dán vào mục **Cài đặt ⚙️** trên app của cả 2 điện thoại. Dữ liệu sẽ được truyền an toàn qua đường hầm Cloudflare được mã hóa E2EE mà không cần hai máy phải ở gần nhau.
* **Hỏi: Hai máy kết nối cùng Wi-Fi nhưng máy nhận không kết nối được vào máy gửi?**
  * **Giải thích:** Một số bộ định tuyến (Router Wi-Fi) bật tính năng **AP Isolation** (Client Isolation) ngăn các máy trong cùng mạng nói chuyện trực tiếp với nhau.
  * **Khắc phục:** Chuyển sang dùng Cloudflare Relay Server như hướng dẫn ở trên, hoặc dùng một điện thoại phát Wi-Fi Hotspot cho máy kia kết nối vào.
* **Hỏi: Máy ảo Android Studio (AVD) không có camera để quét mã QR thì làm sao?**
  * **Khắc phục:** Ở màn hình hiển thị QR của máy gửi, nhấn nút **"Sao chép mã chia sẻ"**. Sang máy ảo nhận, nhấn **"Nhập mã nhận tệp"** $\rightarrow$ Nhấn **"Dán từ bộ nhớ tạm"**.
* **Hỏi: Ứng dụng báo lỗi `0x302` (Không đủ bộ nhớ trống)?**
  * **Giải thích:** Cơ chế an toàn `StatFsStorageAuditor` phát hiện dung lượng trống trên máy nhận nhỏ hơn kích thước tệp + 50 MB biên an toàn nhằm chống tấn công cạn kiệt bộ nhớ (Storage DoS).
  * **Khắc phục:** Xóa bớt dữ liệu rác trên máy nhận để đảm bảo đủ dung lượng trống.
* **Hỏi: Khi tắt màn hình trong lúc truyền tệp lớn, tiến trình có bị dừng không?**
  * **Giải thích:** Không. Ứng dụng kích hoạt `TransferForegroundService` với `foregroundServiceType="dataSync"` cùng `WakeLock` và `WifiLock`, đảm bảo không bị hệ điều hành Android tiêu diệt ngầm theo chính sách tiết kiệm pin Doze Mode.

---

## 10. QUY CHUẨN ĐÓNG GÓP & TÀI LIỆU THAM KHẢO

### 10.1 Quy chuẩn Commit
Dự án áp dụng chặt chẽ chuẩn **Conventional Commits** và tự động kiểm tra bằng Git Hook:
```text
<type>(<scope>): <subject>
```
*Ví dụ:*
* `feat(crypto): tích hợp thuật toán HKDF sinh mã xác thực SAS 6 chữ số`
* `fix(network): xử lý socket timeout khi ngắt kết nối đột ngột`
* `docs(readme): bổ sung hướng dẫn chạy Cloudflare Tunnel cho hai máy khác Wi-Fi`

*Chi tiết tham khảo tại:* [COMMIT_CONVENTION.md](COMMIT_CONVENTION.md)

### 10.2 Kho tài liệu đặc tả kiến trúc chuyên sâu
Để tìm hiểu sâu hơn về cơ sở toán học, phân tích mối đe dọa STRIDE và thiết kế chi tiết từng module, mời bạn đọc tra cứu:
* 📄 [Đặc tả Yêu cầu Phần mềm (SRS v4.2.0)](docs/srs.md): Chi tiết 20 Yêu cầu Chức năng (FR) và Phi chức năng (NFR).
* 🏛️ [Thiết kế Kiến trúc Phần mềm (SAD v4.2.0)](docs/sad.md): Sơ đồ lớp, tuần tự, phân tích đánh đổi và 8 Quyết định Kiến trúc (ADRs).
* 🔍 [Thiết kế Chi tiết Hệ thống (SDD v4.2.0)](docs/sdd.md): Thiết kế cấu trúc bảng Room, luồng nghiệp vụ cụ thể.
* 🧭 [Hướng dẫn Lộ trình Đọc Mã Nguồn (thu-tu-doc-code.md)](docs/thu-tu-doc-code.md): Lộ trình đọc hiểu toàn bộ dự án qua 8 Stage kỹ thuật hoặc 3 Kịch bản nhanh.
* 🌐 [Tài liệu Máy chủ Zero-Knowledge Relay](server/README.md): Cơ chế chuyển tiếp RAM, giao thức WebSocket và Cloudflare Tunnel.

---

<p align="center">
  <b>HỌC VIỆN KỸ THUẬT MẬT MÃ – KHOA CÔNG NGHỆ THÔNG TIN</b><br>
  <i>Đề tài Nghiên cứu & Phát triển Ứng dụng An toàn Bảo mật Di động © 2026</i>
</p>


## 11. Kho bảo mật (Secure Vault — cập nhật 12/2026)

Kho bảo mật bảo vệ cả **tệp đã nhận qua app** (cất 1 chạm từ màn hoàn tất/Lịch sử và tự dọn bản tạm) lẫn **tệp thêm trực tiếp từ thiết bị** (`+ Thêm tệp từ thiết bị`):
- Dùng chung **1 mã PIN 6 chữ số** cho toàn kho (PBKDF2 150.000 vòng + bọc khóa phần cứng `AndroidKeyStore`; tự nâng cấp ngầm cấu hình cũ).
- Tự động khóa khi tắt màn hình hoặc rời khỏi màn Kho (miễn khóa 1 lần cho system SAF picker để tránh văng khi chọn/xuất tệp), bảo vệ `FLAG_SECURE`.
- Nếu quên mã PIN hoặc gỡ ứng dụng, dữ liệu trong Kho không thể khôi phục; thao tác xóa plaintext là best effort trên flash. Xem chi tiết thiết kế tại [secure-vault.md](docs/implementation/secure-vault.md).
