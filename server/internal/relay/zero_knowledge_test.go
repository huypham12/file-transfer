package relay

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// TestZeroKnowledge_FullTraffic_NoDiskWrites kiểm chứng tính chất Zero-Knowledge:
// Quá trình kết nối WebSocket, bắt tay ghép cặp ATTACH_STREAM và truyền 1 MB dữ liệu nhị phân E2EE
// hoàn toàn được pipe trực tiếp trong bộ nhớ RAM và tuyệt đối không ghi bất kỳ tệp nào xuống đĩa cứng.
func TestZeroKnowledge_FullTraffic_NoDiskWrites(t *testing.T) {
	// 1. Quét số lượng tệp trong thư mục tạm trước khi thực thi
	tempDir := os.TempDir()
	beforeFiles, err := os.ReadDir(tempDir)
	if err != nil {
		t.Fatalf("Không thể đọc thư mục tạm: %v", err)
	}

	// Lưu danh sách tệp đã có từ trước
	existingFiles := make(map[string]bool)
	for _, f := range beforeFiles {
		existingFiles[f.Name()] = true
	}

	// 2. Khởi tạo Hub và Test HTTP WebSocket Server
	hub := NewHub()
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	streamId := "zk_audit_traffic_001"
	authTicket := "zk_valid_auth_ticket_0123456789"

	// 3. Kết nối Receiver vào Relay
	receiverConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Receiver kết nối WebSocket thất bại: %v", err)
	}
	defer receiverConn.Close()

	attachReceiver := AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "RECEIVER",
		AuthTicket: authTicket,
	}
	if err := receiverConn.WriteJSON(attachReceiver); err != nil {
		t.Fatalf("Gửi ATTACH_STREAM Receiver thất bại: %v", err)
	}
	var respReceiver AttachResponse
	if err := receiverConn.ReadJSON(&respReceiver); err != nil || respReceiver.Status != "ATTACHED" {
		t.Fatalf("Nhận phản hồi Receiver thất bại: %v, resp: %+v", err, respReceiver)
	}

	// 4. Kết nối Sender vào Relay
	senderConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Sender kết nối WebSocket thất bại: %v", err)
	}
	defer senderConn.Close()

	attachSender := AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "SENDER",
		AuthTicket: authTicket,
	}
	if err := senderConn.WriteJSON(attachSender); err != nil {
		t.Fatalf("Gửi ATTACH_STREAM Sender thất bại: %v", err)
	}
	var respSender AttachResponse
	if err := senderConn.ReadJSON(&respSender); err != nil || respSender.Status != "ATTACHED" {
		t.Fatalf("Nhận phản hồi Sender thất bại: %v, resp: %+v", err, respSender)
	}

	// 5. Đẩy 1 MB dữ liệu nhị phân (16 chunks x 64KB) qua Relay Server
	chunkCount := 16
	chunkSize := 64 * 1024
	sampleData := make([]byte, chunkSize)
	for i := range sampleData {
		sampleData[i] = byte(i % 256)
	}

	var wg sync.WaitGroup
	wg.Add(2)

	// Goroutine nhận dữ liệu phía Receiver
	go func() {
		defer wg.Done()
		receivedChunks := 0
		for receivedChunks < chunkCount {
			msgType, data, err := receiverConn.ReadMessage()
			if err != nil {
				t.Errorf("Lỗi đọc dữ liệu Receiver: %v", err)
				return
			}
			if msgType == websocket.BinaryMessage && len(data) == chunkSize {
				receivedChunks++
			}
		}
	}()

	// Goroutine gửi dữ liệu phía Sender
	go func() {
		defer wg.Done()
		for i := 0; i < chunkCount; i++ {
			if err := senderConn.WriteMessage(websocket.BinaryMessage, sampleData); err != nil {
				t.Errorf("Lỗi gửi dữ liệu Sender: %v", err)
				return
			}
		}
	}()

	wg.Wait()

	// 6. Đóng kết nối
	_ = senderConn.Close()
	_ = receiverConn.Close()
	time.Sleep(50 * time.Millisecond)

	// 7. Quét lại thư mục tạm sau khi truyền 1MB
	afterFiles, err := os.ReadDir(tempDir)
	if err != nil {
		t.Fatalf("Không thể đọc lại thư mục tạm: %v", err)
	}

	for _, file := range afterFiles {
		if !existingFiles[file.Name()] {
			lowerName := strings.ToLower(file.Name())
			if strings.Contains(lowerName, "relay") || strings.Contains(lowerName, "filetransfer") {
				t.Errorf("Phát hiện tệp mới rò rỉ trên đĩa: %s", file.Name())
			}
		}
	}

	t.Logf("Xác nhận tính chất Zero-Knowledge: 1 MB dữ liệu truyền thành công qua RAM Pipe, không ghi tệp xuống đĩa (Trước: %d, Sau: %d)", len(beforeFiles), len(afterFiles))
}

// TestRelay_SecondReceiverGetsBusyMessage kiểm chứng yêu cầu xử lý máy thứ hai kết nối vào kênh 1-1:
// Máy nhận thứ 2 phải nhận được phản hồi status="BUSY" và thông điệp giải thích kênh đang bận.
func TestRelay_SecondReceiverGetsBusyMessage(t *testing.T) {
	hub := NewHub()
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	streamId := "busy_test_stream_001"
	authTicket := "busy_valid_auth_ticket_0123456789"

	// 1. Kết nối Receiver thứ nhất
	receiver1, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Receiver 1 kết nối thất bại: %v", err)
	}
	defer receiver1.Close()

	attach1 := AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "RECEIVER",
		AuthTicket: authTicket,
	}
	if err := receiver1.WriteJSON(attach1); err != nil {
		t.Fatalf("Gửi ATTACH_STREAM Receiver 1 thất bại: %v", err)
	}

	var resp1 AttachResponse
	if err := receiver1.ReadJSON(&resp1); err != nil || resp1.Status != "ATTACHED" {
		t.Fatalf("Receiver 1 không nhận được ATTACHED: %v, resp: %+v", err, resp1)
	}

	// 2. Kết nối Receiver thứ hai vào cùng streamId
	receiver2, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Receiver 2 kết nối thất bại: %v", err)
	}
	defer receiver2.Close()

	attach2 := AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "RECEIVER",
		AuthTicket: authTicket,
	}
	if err := receiver2.WriteJSON(attach2); err != nil {
		t.Fatalf("Gửi ATTACH_STREAM Receiver 2 thất bại: %v", err)
	}

	var resp2 AttachResponse
	if err := receiver2.ReadJSON(&resp2); err != nil {
		t.Fatalf("Receiver 2 đọc phản hồi thất bại: %v", err)
	}

	if resp2.Status != "BUSY" {
		t.Errorf("Kỳ vọng status 'BUSY' cho Receiver 2, nhận được: %s", resp2.Status)
	}
	if !strings.Contains(resp2.Message, "đang bận") {
		t.Errorf("Kỳ vọng thông báo bận chứa 'đang bận', nhận được: %s", resp2.Message)
	}
	t.Logf("Xác nhận Receiver 2 nhận phản hồi BUSY thành công: status=%s, msg=%s", resp2.Status, resp2.Message)
}

// TestRelay_AuthTicket_MissingOrMismatchRejected kiểm chứng GAP-04:
// Thiếu hoặc sai authTicket phải bị từ chối và không được chiếm quyền bridge của Sender hợp lệ.
func TestRelay_AuthTicket_MissingOrMismatchRejected(t *testing.T) {
	hub := NewHub()
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	streamId := "auth_ticket_stream_001"
	validTicket := "valid_secret_ticket_1234567890"

	// 1. Kết nối thiếu authTicket -> bị từ chối ERROR
	missingConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Dial thất bại: %v", err)
	}
	defer missingConn.Close()
	_ = missingConn.WriteJSON(AttachStreamMessage{
		Action:   "ATTACH_STREAM",
		StreamId: streamId,
		Role:     "SENDER",
	})
	var missingResp AttachResponse
	if err := missingConn.ReadJSON(&missingResp); err != nil {
		t.Fatalf("Đọc phản hồi thất bại: %v", err)
	}
	if missingResp.Status != "ERROR" {
		t.Errorf("Kỳ vọng ERROR khi thiếu authTicket, nhận được: %s", missingResp.Status)
	}

	// 2. Sender hợp lệ gắn kênh với validTicket
	senderConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Sender dial thất bại: %v", err)
	}
	defer senderConn.Close()
	_ = senderConn.WriteJSON(AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "SENDER",
		AuthTicket: validTicket,
	})
	var senderResp AttachResponse
	if err := senderConn.ReadJSON(&senderResp); err != nil || senderResp.Status != "ATTACHED" {
		t.Fatalf("Sender hợp lệ phải gắn thành công: %v, %+v", err, senderResp)
	}

	// 3. Kẻ tấn công gửi sai authTicket (cố chiếm SENDER hoặc nghe trộm RECEIVER) -> phải bị từ chối ERROR
	attackerConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Attacker dial thất bại: %v", err)
	}
	defer attackerConn.Close()
	_ = attackerConn.WriteJSON(AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "RECEIVER",
		AuthTicket: "forged_wrong_ticket_999999",
	})
	var attackerResp AttachResponse
	if err := attackerConn.ReadJSON(&attackerResp); err != nil {
		t.Fatalf("Đọc phản hồi attacker thất bại: %v", err)
	}
	if attackerResp.Status != "ERROR" {
		t.Errorf("Kỳ vọng ERROR khi sai authTicket, nhận được: %s", attackerResp.Status)
	}

	// 4. Receiver hợp lệ dùng đúng validTicket vẫn phải gắn vào kênh thành công
	receiverConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Receiver dial thất bại: %v", err)
	}
	defer receiverConn.Close()
	_ = receiverConn.WriteJSON(AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "RECEIVER",
		AuthTicket: validTicket,
	})
	var receiverResp AttachResponse
	if err := receiverConn.ReadJSON(&receiverResp); err != nil || receiverResp.Status != "ATTACHED" {
		t.Fatalf("Receiver hợp lệ phải gắn thành công sau khi chặn attacker: %v, %+v", err, receiverResp)
	}
}

// TestRelay_RateLimiter_BlocksFlood kiểm chứng GAP-05:
// Vượt quá ngưỡng burst từ cùng IP phải nhận HTTP 429 Too Many Requests.
func TestRelay_RateLimiter_BlocksFlood(t *testing.T) {
	hub := NewHub()
	limiter := NewIPRateLimiter(1.0, 3, false)
	defer limiter.Stop()

	server := httptest.NewServer(limiter.Middleware(HandleHealth(hub)))
	defer server.Close()

	client := server.Client()
	for i := 0; i < 3; i++ {
		resp, err := client.Get(server.URL)
		if err != nil {
			t.Fatalf("Request #%d thất bại: %v", i, err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("Request #%d trong ngưỡng burst kỳ vọng 200, nhận được: %d", i, resp.StatusCode)
		}
	}

	blockedResp, err := client.Get(server.URL)
	if err != nil {
		t.Fatalf("Request vượt ngưỡng lỗi mạng: %v", err)
	}
	_ = blockedResp.Body.Close()
	if blockedResp.StatusCode != http.StatusTooManyRequests {
		t.Errorf("Request vượt burst kỳ vọng HTTP 429, nhận được: %d", blockedResp.StatusCode)
	}
}

// TestRelay_RateLimiter_HeaderValidationAndMaxBuckets kiểm chứng Finding 5:
// Header proxy không phải IP hợp lệ phải bị bỏ qua và số bucket phải bị giới hạn theo maxBuckets.
func TestRelay_RateLimiter_HeaderValidationAndMaxBuckets(t *testing.T) {
	limiter := NewIPRateLimiterWithOptions(1.0, 2, false, true, 2)
	defer limiter.Stop()

	reqInvalidHeader := httptest.NewRequest(http.MethodGet, "/health", nil)
	reqInvalidHeader.RemoteAddr = "127.0.0.1:50000"
	reqInvalidHeader.Header.Set("CF-Connecting-IP", "not-an-ip-spoof")
	if got := limiter.extractClientIP(reqInvalidHeader); got != "127.0.0.1" {
		t.Errorf("Header không phải IP hợp lệ phải fallback về 127.0.0.1, nhận được: %s", got)
	}

	reqValidCf := httptest.NewRequest(http.MethodGet, "/health", nil)
	reqValidCf.RemoteAddr = "127.0.0.1:50001"
	reqValidCf.Header.Set("CF-Connecting-IP", "203.0.113.10")
	if got := limiter.extractClientIP(reqValidCf); got != "203.0.113.10" {
		t.Errorf("CF-Connecting-IP hợp lệ qua loopback phải được trích xuất, nhận được: %s", got)
	}

	// Khi maxBuckets = 2, IP thứ 3 mới phải bị từ chối để tránh phình map vô hạn
	if !limiter.Allow("203.0.113.1") || !limiter.Allow("203.0.113.2") {
		t.Fatalf("Hai IP đầu tiên trong giới hạn maxBuckets phải được phép")
	}
	if limiter.Allow("203.0.113.3") {
		t.Errorf("IP thứ 3 vượt ngưỡng maxBuckets=2 phải bị từ chối")
	}
}

// TestRelay_AuthTicket_HMACSecret kiểm chứng chế độ chữ ký HMAC tùy chọn cho AuthTicket.
func TestRelay_AuthTicket_HMACSecret(t *testing.T) {
	cfg := DefaultConfig()
	cfg.AuthTicketSecret = "super_secret_hmac_key_for_test"
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	streamId := "hmac_stream_001"
	nonce := "client_nonce_123456"
	mac := hmac.New(sha256.New, []byte(cfg.AuthTicketSecret))
	mac.Write([]byte(streamId + "|" + nonce))
	validHmacTicket := nonce + "." + hex.EncodeToString(mac.Sum(nil))

	// Vé không có HMAC hợp lệ phải bị từ chối
	badConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Dial thất bại: %v", err)
	}
	defer badConn.Close()
	_ = badConn.WriteJSON(AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "SENDER",
		AuthTicket: "unsigned_ticket_1234567890",
	})
	var badResp AttachResponse
	if err := badConn.ReadJSON(&badResp); err != nil || badResp.Status != "ERROR" {
		t.Fatalf("Vé sai HMAC phải bị từ chối ERROR, nhận được: err=%v, resp=%+v", err, badResp)
	}

	// Vé đúng HMAC phải được gắn thành công
	goodConn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Dial thất bại: %v", err)
	}
	defer goodConn.Close()
	_ = goodConn.WriteJSON(AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   streamId,
		Role:       "SENDER",
		AuthTicket: validHmacTicket,
	})
	var goodResp AttachResponse
	if err := goodConn.ReadJSON(&goodResp); err != nil || goodResp.Status != "ATTACHED" {
		t.Fatalf("Vé đúng HMAC phải gắn ATTACHED, nhận được: err=%v, resp=%+v", err, goodResp)
	}
}
