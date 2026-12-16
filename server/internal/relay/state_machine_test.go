package relay

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http/httptest"
	"net/url"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func sha256Hex(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

func dialAndAttach(t *testing.T, wsUrl string, msg AttachStreamMessage) (*websocket.Conn, AttachResponse) {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
	if err != nil {
		t.Fatalf("Dial thất bại: %v", err)
	}
	if err := conn.WriteJSON(msg); err != nil {
		_ = conn.Close()
		t.Fatalf("Gửi ATTACH_STREAM thất bại: %v", err)
	}
	var resp AttachResponse
	if err := conn.ReadJSON(&resp); err != nil {
		_ = conn.Close()
		t.Fatalf("Đọc AttachResponse thất bại: %v", err)
	}
	return conn, resp
}

// Kịch bản 1A: Receiver hợp lệ đến trước Sender (EMPTY -> RECEIVER_WAITING -> ACTIVE), Dynamic TTL của Sender được áp dụng.
func TestStateMachine_ReceiverFirst_ValidDualTicket_PairsAndAppliesSenderTTL(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PreSenderWaitTimeout = 5 * time.Second
	cfg.MaxBridgeTTL = 3600 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_recv_first_valid_001"
	ticketS := "sender_ticket_0123456789"
	ticketR := "receiver_ticket_9876543210"
	peerHash := sha256Hex(ticketR)

	// Receiver đến trước
	recvConn, recvResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
	})
	defer recvConn.Close()
	if recvResp.Status != "ATTACHED" {
		t.Fatalf("Kỳ vọng Receiver ATTACHED, nhận: %+v", recvResp)
	}

	// Sender đến sau với ttlSeconds = 1800 và peerTicketHash
	sendConn, sendResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     1800,
	})
	defer sendConn.Close()
	if sendResp.Status != "ATTACHED" {
		t.Fatalf("Kỳ vọng Sender ATTACHED, nhận: %+v", sendResp)
	}

	// Kiểm tra Dynamic TTL đã cập nhật thành 1800s (không bị kẹt 300s như bug cũ!)
	bridge, _ := hub.GetOrCreateBridge(sid)
	bridge.mu.Lock()
	actualTtl := bridge.TtlDuration
	actualState := bridge.state
	bridge.mu.Unlock()
	if actualState != StateActive {
		t.Fatalf("Kỳ vọng StateActive, thực tế: %v", actualState)
	}
	if actualTtl != 1800*time.Second {
		t.Fatalf("Kỳ vọng Dynamic TTL = 1800s, thực tế: %v", actualTtl)
	}

	// Kiểm tra chuyển tiếp binary hoạt động 2 chiều
	payload := []byte("encrypted-tls-record-test")
	if err := sendConn.WriteMessage(websocket.BinaryMessage, payload); err != nil {
		t.Fatalf("Sender ghi binary thất bại: %v", err)
	}
	mt, got, err := recvConn.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || string(got) != string(payload) {
		t.Fatalf("Receiver nhận sai binary: err=%v mt=%d got=%q", err, mt, string(got))
	}
}

// Kịch bản 1B: Rogue Receiver chiếm slot trước với vé giả -> Sender thật đến sẽ ĐÁ Rogue Receiver và giữ phòng ở SENDER_ONLY cho Receiver thật!
func TestStateMachine_RogueReceiverSquatsFirst_KickedWhenRealSenderArrives(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PreSenderWaitTimeout = 5 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_rogue_squat_001"
	ticketS := "real_sender_ticket_123456"
	ticketR := "real_receiver_ticket_654321"
	rogueTicket := "attacker_rogue_ticket_0000"

	// 1. Kẻ tấn công gắn RECEIVER trước
	rogueConn, rogueResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: rogueTicket,
	})
	defer rogueConn.Close()
	if rogueResp.Status != "ATTACHED" {
		t.Fatalf("Rogue attach vào phòng chờ thất bại ngoài dự kiến: %+v", rogueResp)
	}

	// 2. Sender thật attach với peerTicketHash của Receiver thật -> Rogue phải bị đá ngay!
	sendConn, sendResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: sha256Hex(ticketR),
		TtlSeconds:     600,
	})
	defer sendConn.Close()
	if sendResp.Status != "ATTACHED" {
		t.Fatalf("Sender thật phải ATTACHED ngay cả khi Rogue chiếm slot trước, nhận: %+v", sendResp)
	}

	// Rogue phải nhận ERROR hoặc bị đóng kết nối
	_ = rogueConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	var kickResp AttachResponse
	err := rogueConn.ReadJSON(&kickResp)
	if err == nil && kickResp.Status != "ERROR" {
		t.Fatalf("Rogue phải nhận ERROR khi bị đá, thực tế: %+v", kickResp)
	}

	// 3. Receiver thật attach sau đó phải ghép cặp thành công!
	realRecvConn, realRecvResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
	})
	defer realRecvConn.Close()
	if realRecvResp.Status != "ATTACHED" {
		t.Fatalf("Receiver thật phải ATTACHED sau khi đá Rogue, nhận: %+v", realRecvResp)
	}
}

// Kịch bản 2 & 3: Hai Sender tranh chấp cùng sid (Sender giả bị chặn, Sender thật retry được chấp nhận và reset TTL).
func TestStateMachine_DuplicateSenderRace_RogueRejectedAndOwnerRetrySucceeds(t *testing.T) {
	hub := NewHub()
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_dup_sender_001"
	ticketS := "owner_sender_ticket_123456"
	ticketR := "owner_receiver_ticket_654321"
	peerHash := sha256Hex(ticketR)

	s1, resp1 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     300,
	})
	defer s1.Close()
	if resp1.Status != "ATTACHED" {
		t.Fatalf("Sender chính chủ lần 1 thất bại: %+v", resp1)
	}

	// Sender giả mạo khác vé -> bị chặn ERROR
	rogueS, rogueResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     "rogue_sender_ticket_999999",
		PeerTicketHash: peerHash,
	})
	_ = rogueS.Close()
	if rogueResp.Status != "ERROR" {
		t.Fatalf("Sender giả mạo phải bị từ chối ERROR, nhận: %+v", rogueResp)
	}

	// Sender chính chủ retry với cùng vé và TTL mới = 900s -> thành công
	s2, resp2 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     900,
	})
	defer s2.Close()
	if resp2.Status != "ATTACHED" {
		t.Fatalf("Sender chính chủ retry phải thành công, nhận: %+v", resp2)
	}
}

// Kịch bản 4: PreSenderWaitTimeout hết hạn khi Receiver đến trước nhưng Sender không bao giờ xuất hiện.
func TestStateMachine_PreSenderWaitTimeout_ClosesBridgeAndCleansHub(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PreSenderWaitTimeout = 200 * time.Millisecond
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_pre_sender_timeout_001"
	recvConn, resp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: "waiting_receiver_ticket_1234",
	})
	defer recvConn.Close()
	if resp.Status != "ATTACHED" {
		t.Fatalf("Kỳ vọng ATTACHED, nhận: %+v", resp)
	}

	_ = recvConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, err := recvConn.ReadMessage()
	if err == nil {
		t.Fatalf("Receiver phải bị đóng kết nối sau PreSenderWaitTimeout")
	}

	// Hub phải được dọn sạch bridge
	deadline := time.Now().Add(1 * time.Second)
	for time.Now().Before(deadline) {
		if hub.CountActiveBridges() == 0 {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("Hub chưa dọn bridge sau PreSenderWaitTimeout, còn: %d", hub.CountActiveBridges())
}

// Kịch bản 5 & 6: Concurrent Attach & TTL Reset Race Test (kiểm chứng với `go test -race -count=20`).
func TestStateMachine_ConcurrentAttachAndTTLReset_NoDataRace(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PreSenderWaitTimeout = 2 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_race_concurrent_001"
	ticketS := "race_sender_ticket_0123456"
	ticketR := "race_receiver_ticket_6543210"
	peerHash := sha256Hex(ticketR)

	var wg sync.WaitGroup
	wg.Add(3)

	go func() {
		defer wg.Done()
		c, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
		if err != nil {
			return
		}
		_ = c.WriteJSON(AttachStreamMessage{
			Action:         "ATTACH_STREAM",
			StreamId:       sid,
			Role:           "SENDER",
			AuthTicket:     ticketS,
			PeerTicketHash: peerHash,
			TtlSeconds:     120,
		})
		var resp AttachResponse
		_ = c.ReadJSON(&resp)
		time.Sleep(30 * time.Millisecond)
		_ = c.Close()
	}()

	go func() {
		defer wg.Done()
		c, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
		if err != nil {
			return
		}
		_ = c.WriteJSON(AttachStreamMessage{
			Action:     "ATTACH_STREAM",
			StreamId:   sid,
			Role:       "RECEIVER",
			AuthTicket: ticketR,
		})
		var resp AttachResponse
		_ = c.ReadJSON(&resp)
		time.Sleep(30 * time.Millisecond)
		_ = c.Close()
	}()

	go func() {
		defer wg.Done()
		c, _, err := websocket.DefaultDialer.Dial(wsUrl, nil)
		if err != nil {
			return
		}
		_ = c.WriteJSON(AttachStreamMessage{
			Action:     "ATTACH_STREAM",
			StreamId:   sid,
			Role:       "RECEIVER",
			AuthTicket: "rogue_concurrent_ticket_123",
		})
		var resp AttachResponse
		_ = c.ReadJSON(&resp)
		_ = c.Close()
	}()

	wg.Wait()
}

// Kịch bản 7: Cầu nối StateActive không bị ttlTimer (hết hạn QR) cắt ngang khi đang truyền dữ liệu.
func TestStateMachine_ActiveBridgeSurvivesQrTTLExpiry(t *testing.T) {
	cfg := DefaultConfig()
	cfg.MaxBridgeTTL = 60 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_active_survives_ttl_001"
	ticketS := "active_sender_ticket_012345"
	ticketR := "active_receiver_ticket_654321"
	peerHash := sha256Hex(ticketR)

	sendConn, sendResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     1,
	})
	defer sendConn.Close()
	if sendResp.Status != "ATTACHED" {
		t.Fatalf("Sender ATTACH thất bại: %+v", sendResp)
	}

	recvConn, recvResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
	})
	defer recvConn.Close()
	if recvResp.Status != "ATTACHED" {
		t.Fatalf("Receiver ATTACH thất bại: %+v", recvResp)
	}

	// Chờ vượt qua mốc ttlSeconds = 1s
	time.Sleep(1300 * time.Millisecond)

	bridge, _ := hub.GetOrCreateBridge(sid)
	if bridge.State() != StateActive {
		t.Fatalf("Bridge StateActive phải sống qua mốc hết hạn TTL, trạng thái thực tế: %v", bridge.State())
	}

	// Kênh chuyển tiếp vẫn phải gửi nhận frame bình thường sau TTL
	payload := []byte("chunk-after-qr-ttl-expired")
	if err := sendConn.WriteMessage(websocket.BinaryMessage, payload); err != nil {
		t.Fatalf("Sender ghi binary sau TTL thất bại: %v", err)
	}
	_ = recvConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	mt, got, err := recvConn.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || string(got) != string(payload) {
		t.Fatalf("Receiver đọc binary sau TTL thất bại: err=%v mt=%d got=%q", err, mt, string(got))
	}
}

// Kịch bản 8: Cầu nối StateSenderOnly (chưa có Receiver) vẫn đóng đúng hạn khi hết TTL.
func TestStateMachine_WaitingSenderOnlyClosesOnTTLExpiry(t *testing.T) {
	cfg := DefaultConfig()
	cfg.MaxBridgeTTL = 60 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_waiting_closes_ttl_001"
	sendConn, sendResp := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "SENDER",
		AuthTicket: "waiting_sender_ticket_012345",
		TtlSeconds: 1,
	})
	defer sendConn.Close()
	if sendResp.Status != "ATTACHED" {
		t.Fatalf("Sender ATTACH thất bại: %+v", sendResp)
	}

	_ = sendConn.SetReadDeadline(time.Now().Add(2500 * time.Millisecond))
	_, _, err := sendConn.ReadMessage()
	if err == nil {
		t.Fatalf("Bridge StateSenderOnly không có Receiver phải đóng sau TTL 1s")
	}

	deadline := time.Now().Add(1 * time.Second)
	for time.Now().Before(deadline) {
		if hub.CountActiveBridges() == 0 {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("Hub chưa dọn bridge StateSenderOnly sau TTL, còn: %d", hub.CountActiveBridges())
}

// Kịch bản 9: Khi bridge đang StateActive (half-open/kẹt handshake), Sender chính chủ tái kết nối phải đóng bridge cũ và mở bridge mới sạch cho Receiver ghép cặp lại.
func TestStateMachine_ActiveBridge_SenderReconnectResetsCleanly(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PingInterval = 5 * time.Second
	cfg.PongWait = 15 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_active_sender_reconnect_001"
	ticketS := "owner_sender_ticket_123456"
	ticketR := "owner_receiver_ticket_654321"
	peerHash := sha256Hex(ticketR)

	sOld, respS1 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     120,
	})
	defer sOld.Close()
	if respS1.Status != "ATTACHED" {
		t.Fatalf("Sender cũ ATTACH thất bại: %+v", respS1)
	}

	rOld, respR1 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
	})
	defer rOld.Close()
	if respR1.Status != "ATTACHED" {
		t.Fatalf("Receiver cũ ATTACH thất bại: %+v", respR1)
	}

	// Sender mới tái kết nối trong khi bridge cũ đang StateActive
	sNew, respS2 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     120,
	})
	defer sNew.Close()
	if respS2.Status != "ATTACHED" {
		t.Fatalf("Sender mới ATTACH thất bại: %+v", respS2)
	}

	// Receiver cũ phải bị đóng kết nối ngay để thoát trạng thái chờ handshake treo
	_ = rOld.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := rOld.ReadMessage(); err == nil {
		t.Fatalf("Receiver cũ trên bridge kẹt phải bị đóng kết nối ngay")
	}

	// Receiver mới gắn vào phải ghép cặp với Sender mới và truyền dữ liệu thành công
	rNew, respR2 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
	})
	defer rNew.Close()
	if respR2.Status != "ATTACHED" {
		t.Fatalf("Receiver mới ATTACH thất bại: %+v", respR2)
	}

	msg := []byte("clean-new-tls-client-hello")
	if err := rNew.WriteMessage(websocket.BinaryMessage, msg); err != nil {
		t.Fatalf("Receiver mới gửi thất bại: %v", err)
	}
	_ = sNew.SetReadDeadline(time.Now().Add(2 * time.Second))
	mt, got, err := sNew.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || string(got) != string(msg) {
		t.Fatalf("Sender mới đọc sai dữ liệu: err=%v mt=%d got=%q", err, mt, string(got))
	}
}

// Kịch bản 10: Receiver chính chủ cùng clientId và authTicket hợp lệ tái kết nối khi bridge đang StateActive (half-open) phải đóng bridge cũ và nối lại được, trong khi clientId khác vẫn nhận BUSY.
func TestStateMachine_ActiveBridge_ReceiverClientIdReconnectAndBusyIsolation(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PingInterval = 10 * time.Second
	cfg.PongWait = 30 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_recv_client_id_reconnect_001"
	ticketS := "owner_sender_ticket_123456"
	ticketR := "owner_receiver_ticket_654321"
	peerHash := sha256Hex(ticketR)
	clientIdA := "client-a-csprng-1234"
	clientIdB := "client-b-csprng-5678"

	sOld, respS1 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     120,
	})
	defer sOld.Close()
	if respS1.Status != "ATTACHED" {
		t.Fatalf("Sender cũ ATTACH thất bại: %+v", respS1)
	}

	rOld, respR1 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
		ClientId:   clientIdA,
	})
	defer rOld.Close()
	if respR1.Status != "ATTACHED" {
		t.Fatalf("Receiver A cũ ATTACH thất bại: %+v", respR1)
	}

	// Receiver B (clientId khác, dù cùng authTicket) vào khi bridge đang StateActive -> phải bị từ chối BUSY
	rOther, respOther := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
		ClientId:   clientIdB,
	})
	_ = rOther.Close()
	if respOther.Status != "BUSY" {
		t.Fatalf("Receiver khác clientId phải nhận BUSY, nhận được: %+v", respOther)
	}

	// Kẻ giả mạo biết clientIdA nhưng sai authTicket -> phải bị từ chối ERROR và không được đóng bridge
	rWrongTicket, respWrong := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: "forged_wrong_ticket_999999",
		ClientId:   clientIdA,
	})
	_ = rWrongTicket.Close()
	if respWrong.Status != "ERROR" {
		t.Fatalf("Sai authTicket dù trùng clientId phải bị ERROR, nhận được: %+v", respWrong)
	}

	// Receiver A chính chủ nối lại với cùng clientIdA (giả lập rOld bị half-open chưa đóng)
	rNew, respR2 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
		ClientId:   clientIdA,
	})
	defer rNew.Close()
	if respR2.Status != "ATTACHED" {
		t.Fatalf("Receiver A chính chủ tái kết nối phải nhận ATTACHED, nhận được: %+v", respR2)
	}

	// Sender cũ phải bị đóng kết nối để mở phiên nối lại sạch
	_ = sOld.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := sOld.ReadMessage(); err == nil {
		t.Fatalf("Sender cũ trên bridge Active cũ phải bị đóng kết nối khi Receiver chính chủ tái kết nối")
	}

	// Sender nối lại vào bridge mới đang ở StateReceiverWaiting -> ghép cặp thành công
	sNew, respS2 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:         "ATTACH_STREAM",
		StreamId:       sid,
		Role:           "SENDER",
		AuthTicket:     ticketS,
		PeerTicketHash: peerHash,
		TtlSeconds:     120,
	})
	defer sNew.Close()
	if respS2.Status != "ATTACHED" {
		t.Fatalf("Sender nối lại thất bại: %+v", respS2)
	}

	msg := []byte("resumed-after-receiver-wifi-toggle")
	if err := sNew.WriteMessage(websocket.BinaryMessage, msg); err != nil {
		t.Fatalf("Sender mới ghi binary thất bại: %v", err)
	}
	_ = rNew.SetReadDeadline(time.Now().Add(2 * time.Second))
	mt, got, err := rNew.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || string(got) != string(msg) {
		t.Fatalf("Receiver mới đọc sai binary: err=%v mt=%d got=%q", err, mt, string(got))
	}
}

// Kịch bản 11: Receiver chính chủ cùng clientId tái kết nối trong StateReceiverWaiting thay thế socket chờ cũ, trong khi sai vé hoặc khác clientId bị chặn.
func TestStateMachine_ReceiverWaiting_SameClientIdReplacesCleanly(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PreSenderWaitTimeout = 5 * time.Second
	hub := NewHub(cfg)
	server := httptest.NewServer(HandleStream(hub))
	defer server.Close()
	defer hub.CloseAll()

	u, _ := url.Parse(server.URL)
	u.Scheme = "ws"
	wsUrl := u.String()

	sid := "sm_recv_waiting_replace_001"
	ticketR := "waiting_receiver_ticket_654321"
	clientIdA := "waiting-client-a-1234"

	rOld, resp1 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
		ClientId:   clientIdA,
	})
	defer rOld.Close()
	if resp1.Status != "ATTACHED" {
		t.Fatalf("Receiver A lần 1 thất bại: %+v", resp1)
	}

	// Trùng clientId nhưng sai ticket -> ERROR
	rBad, respBad := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: "wrong_waiting_ticket_000000",
		ClientId:   clientIdA,
	})
	_ = rBad.Close()
	if respBad.Status != "ERROR" {
		t.Fatalf("Trùng clientId nhưng sai authTicket phải ERROR, nhận được: %+v", respBad)
	}

	// Khác clientId -> BUSY
	rOther, respOther := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
		ClientId:   "other-client-b-9999",
	})
	_ = rOther.Close()
	if respOther.Status != "BUSY" {
		t.Fatalf("Khác clientId trong RECEIVER_WAITING phải BUSY, nhận được: %+v", respOther)
	}

	// Trùng clientId + đúng authTicket -> thay thế rOld bằng rNew
	rNew, resp2 := dialAndAttach(t, wsUrl, AttachStreamMessage{
		Action:     "ATTACH_STREAM",
		StreamId:   sid,
		Role:       "RECEIVER",
		AuthTicket: ticketR,
		ClientId:   clientIdA,
	})
	defer rNew.Close()
	if resp2.Status != "ATTACHED" {
		t.Fatalf("Receiver A thay thế trong RECEIVER_WAITING thất bại: %+v", resp2)
	}

	_ = rOld.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := rOld.ReadMessage(); err == nil {
		t.Fatalf("Socket rOld phải bị đóng khi rNew cùng clientId thay thế")
	}
}
