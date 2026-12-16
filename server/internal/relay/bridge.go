package relay

import (
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"log"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	// DefaultWriteDeadline xác định thời gian chờ ghi tối đa cho mỗi gói tin chuyển tiếp
	DefaultWriteDeadline = 20 * time.Second
	// DefaultBridgeTTL là thời gian sống mặc định của kênh nếu không được chỉ định trong handshake
	DefaultBridgeTTL = 300 * time.Second
	// DefaultPreSenderWaitTimeout là thời gian tối đa giữ chỗ RECEIVER_WAITING khi Receiver đến trước Sender
	DefaultPreSenderWaitTimeout = 30 * time.Second
	// DefaultMaxBridgeTTL là trần TTL tối đa bảo vệ tài nguyên máy chủ
	DefaultMaxBridgeTTL = 3600 * time.Second
	// DefaultPingInterval / DefaultPongWait phát hiện socket half-open khi mất mạng đột ngột
	DefaultPingInterval = 15 * time.Second
	DefaultPongWait     = 35 * time.Second
	// DefaultQueueCapacity là dung lượng hàng đợi đệm RAM mặc định
	DefaultQueueCapacity = 80
)

// BridgeState định nghĩa máy trạng thái nguyên tử 4+1 trạng thái cho ChannelBridge (ADR-08 [8B]).
type BridgeState int

const (
	StateEmpty BridgeState = iota
	StateSenderOnly
	StateReceiverWaiting
	StateActive
	StateClosed
)

// AttachOutcome phân biệt nguyên nhân thành công / từ chối khi gắn kết nối vào ChannelBridge.
type AttachOutcome int

const (
	AttachOK AttachOutcome = iota
	AttachAuthFailed
	AttachBusy
	AttachClosed
)

// SafeConn bọc websocket.Conn với Mutex để bảo đảm an toàn khi ghi đồng thời.
type SafeConn struct {
	*websocket.Conn
	writeMu sync.Mutex
}

func NewSafeConn(conn *websocket.Conn) *SafeConn {
	return &SafeConn{Conn: conn}
}

func (sc *SafeConn) WriteMessage(messageType int, data []byte) error {
	sc.writeMu.Lock()
	defer sc.writeMu.Unlock()
	_ = sc.Conn.SetWriteDeadline(time.Now().Add(DefaultWriteDeadline))
	return sc.Conn.WriteMessage(messageType, data)
}

func (sc *SafeConn) WriteJSON(v interface{}) error {
	sc.writeMu.Lock()
	defer sc.writeMu.Unlock()
	_ = sc.Conn.SetWriteDeadline(time.Now().Add(DefaultWriteDeadline))
	return sc.Conn.WriteJSON(v)
}

func (sc *SafeConn) WritePing() error {
	sc.writeMu.Lock()
	defer sc.writeMu.Unlock()
	deadline := time.Now().Add(DefaultWriteDeadline)
	return sc.Conn.WriteControl(websocket.PingMessage, nil, deadline)
}

type StreamPayload struct {
	MsgType int
	Data    []byte
}

// ChannelBridge đại diện cho một kênh chuyển tiếp hai chiều ghép cặp giữa Sender và Receiver trên RAM.
// Thực thi máy trạng thái nguyên tử dưới `mu` (ADR-08 [8B]):
//   EMPTY -> SENDER_ONLY | RECEIVER_WAITING -> ACTIVE -> CLOSED
// - Dynamic TTL qua `time.Timer` được bảo vệ bằng `timerGen` chống race condition.
// - Dual-ticket binding: tách biệt `senderTicketHash` và `expectedReceiverHash` (`peerTicketHash`).
// - CAM KẾT ZERO-KNOWLEDGE: 100% dữ liệu chuyển tiếp trong RAM, không lưu đĩa.
type ChannelBridge struct {
	StreamId                  string
	SenderConn                *SafeConn
	ReceiverConn              *SafeConn
	fromSender                chan StreamPayload
	fromReceiver              chan StreamPayload
	done                      chan struct{}
	doneOnce                  sync.Once
	CreatedAt                 time.Time
	TtlDuration               time.Duration
	preSenderWaitTimeout      time.Duration
	maxBridgeTTL              time.Duration
	pingInterval              time.Duration
	pongWait                  time.Duration
	requireAuthTicket         bool
	state                     BridgeState
	senderTicketHash          []byte
	expectedReceiverHash      []byte
	pendingReceiverTicketHash []byte
	receiverClientId          string
	ttlTimer                  *time.Timer
	maxTTLTimer               *time.Timer
	preSenderTimer            *time.Timer
	timerGen                  uint64
	forwardStarted            bool
	mu                        sync.Mutex
	closeOnce                 sync.Once
	onClosed                  func(streamId string)
}

// NewChannelBridge khởi tạo một cầu nối chuyển tiếp mới ở trạng thái StateEmpty.
func NewChannelBridge(streamId string, config *ServerConfig, onClosed func(streamId string)) *ChannelBridge {
	queueSize := DefaultQueueCapacity
	preWait := DefaultPreSenderWaitTimeout
	maxTTL := DefaultMaxBridgeTTL
	pingInterval := DefaultPingInterval
	pongWait := DefaultPongWait
	requireAuth := true
	if config != nil {
		if config.ChannelQueueSize > 0 {
			queueSize = config.ChannelQueueSize
		}
		if config.PreSenderWaitTimeout > 0 {
			preWait = config.PreSenderWaitTimeout
		}
		if config.MaxBridgeTTL > 0 {
			maxTTL = config.MaxBridgeTTL
		}
		if config.PingInterval > 0 {
			pingInterval = config.PingInterval
		}
		if config.PongWait > 0 {
			pongWait = config.PongWait
		}
		requireAuth = config.RequireAuthTicket
	}
	return &ChannelBridge{
		StreamId:             streamId,
		fromSender:           make(chan StreamPayload, queueSize),
		fromReceiver:         make(chan StreamPayload, queueSize),
		done:                 make(chan struct{}),
		CreatedAt:            time.Now(),
		TtlDuration:          DefaultBridgeTTL,
		preSenderWaitTimeout: preWait,
		maxBridgeTTL:         maxTTL,
		pingInterval:         pingInterval,
		pongWait:             pongWait,
		requireAuthTicket:    requireAuth,
		state:                StateEmpty,
		onClosed:             onClosed,
	}
}

// State trả về trạng thái hiện tại của ChannelBridge (phục vụ kiểm thử & giám sát).
func (b *ChannelBridge) State() BridgeState {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.state
}

// VerifySignedTicket kiểm tra chữ ký HMAC-SHA256 dạng "<nonce>.<hmacHex>" khi server cấu hình AUTH_TICKET_SECRET.
func VerifySignedTicket(streamId string, authTicket string, secret string) bool {
	if secret == "" {
		return true
	}
	dotIdx := strings.LastIndex(authTicket, ".")
	if dotIdx <= 0 || dotIdx >= len(authTicket)-1 {
		return false
	}
	nonce := authTicket[:dotIdx]
	sigHex := authTicket[dotIdx+1:]
	sigBytes, err := hex.DecodeString(sigHex)
	if err != nil || len(sigBytes) != sha256.Size {
		return false
	}
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(streamId))
	mac.Write([]byte("|"))
	mac.Write([]byte(nonce))
	expected := mac.Sum(nil)
	return hmac.Equal(sigBytes, expected)
}

// DecodePeerTicketHash kiểm tra và giải mã chuỗi hex SHA-256 (64 ký tự) của peerTicketHash.
func DecodePeerTicketHash(hexStr string) ([]byte, bool) {
	trimmed := strings.TrimSpace(hexStr)
	if trimmed == "" {
		return nil, true
	}
	if len(trimmed) != sha256.Size*2 {
		return nil, false
	}
	decoded, err := hex.DecodeString(trimmed)
	if err != nil || len(decoded) != sha256.Size {
		return nil, false
	}
	return decoded, true
}

func (b *ChannelBridge) clampTTL(ttlSeconds int) time.Duration {
	if ttlSeconds <= 0 {
		return DefaultBridgeTTL
	}
	d := time.Duration(ttlSeconds) * time.Second
	if b.maxBridgeTTL > 0 && d > b.maxBridgeTTL {
		return b.maxBridgeTTL
	}
	return d
}

func (b *ChannelBridge) stopTTLTimerLocked() {
	if b.ttlTimer != nil {
		b.ttlTimer.Stop()
		b.ttlTimer = nil
	}
}

func (b *ChannelBridge) ensureMaxTTLTimerLocked() {
	if b.maxTTLTimer != nil || b.maxBridgeTTL <= 0 {
		return
	}
	maxTTL := b.maxBridgeTTL
	b.maxTTLTimer = time.AfterFunc(maxTTL, func() {
		b.mu.Lock()
		if b.state == StateClosed {
			b.mu.Unlock()
			return
		}
		b.mu.Unlock()
		log.Printf("[Bridge %s] Đạt giới hạn thời gian tồn tại tối đa (%v). Đóng cầu nối.", b.StreamId, maxTTL)
		b.Close()
	})
}

// resetTTLTimerLocked khởi động hoặc cập nhật động bộ đếm TTL khi cầu nối chưa Active (chỉ gọi khi đang giữ b.mu).
func (b *ChannelBridge) resetTTLTimerLocked(ttl time.Duration) {
	b.TtlDuration = ttl
	b.ensureMaxTTLTimerLocked()
	if b.state == StateActive {
		b.stopTTLTimerLocked()
		return
	}
	b.stopTTLTimerLocked()
	b.timerGen++
	gen := b.timerGen
	b.ttlTimer = time.AfterFunc(ttl, func() {
		b.mu.Lock()
		if b.state == StateClosed || b.state == StateActive || b.timerGen != gen {
			b.mu.Unlock()
			return
		}
		b.mu.Unlock()
		log.Printf("[Bridge %s] Hết thời gian sống TTL (%v) trước khi ghép cặp. Đóng cầu nối.", b.StreamId, ttl)
		b.Close()
	})
}

// startPreSenderTimerLocked đặt thời hạn chờ Sender khi Receiver đến trước (chỉ gọi khi đang giữ b.mu).
func (b *ChannelBridge) startPreSenderTimerLocked() {
	if b.preSenderTimer != nil {
		b.preSenderTimer.Stop()
	}
	b.timerGen++
	gen := b.timerGen
	wait := b.preSenderWaitTimeout
	b.preSenderTimer = time.AfterFunc(wait, func() {
		b.mu.Lock()
		if b.state != StateReceiverWaiting || b.timerGen != gen {
			b.mu.Unlock()
			return
		}
		b.mu.Unlock()
		log.Printf("[Bridge %s] Quá thời gian chờ Sender (%v) cho Receiver đang đợi. Đóng cầu nối.", b.StreamId, wait)
		b.Close()
	})
}

func (b *ChannelBridge) stopPreSenderTimerLocked() {
	if b.preSenderTimer != nil {
		b.preSenderTimer.Stop()
		b.preSenderTimer = nil
	}
}

// AttachSender gắn kết nối SENDER một cách nguyên tử với dual-ticket binding & Dynamic TTL (ADR-08 [8B]).
func (b *ChannelBridge) AttachSender(newSender *SafeConn, authTicket string, peerTicketHashBytes []byte, ttlSeconds int) AttachOutcome {
	senderHash := sha256.Sum256([]byte(authTicket))
	expectedRecvHash := peerTicketHashBytes
	if len(expectedRecvHash) == 0 {
		// Tương thích ngược với các test nội bộ dùng cùng một authTicket cho 2 bên
		expectedRecvHash = make([]byte, len(senderHash))
		copy(expectedRecvHash, senderHash[:])
	}

	b.mu.Lock()
	if b.state == StateClosed {
		b.mu.Unlock()
		return AttachClosed
	}

	// Nếu đã có senderTicketHash trước đó (SENDER_ONLY hoặc ACTIVE), bắt buộc khớp constant-time!
	if b.requireAuthTicket && len(b.senderTicketHash) > 0 {
		if subtle.ConstantTimeCompare(b.senderTicketHash, senderHash[:]) != 1 {
			b.mu.Unlock()
			return AttachAuthFailed
		}
	}

	// Nếu cầu nối đang StateActive và chính chủ Sender vừa mở kết nối mới -> đóng bridge cũ trước khi chạm vào newSender
	if b.state == StateActive {
		b.mu.Unlock()
		log.Printf("[Bridge %s] Đóng bridge Active cũ khi Sender tái kết nối để tránh kẹt handshake", b.StreamId)
		b.Close()
		return AttachClosed
	}

	// Ràng buộc vé Sender & expectedReceiverHash từ Sender chính chủ
	if len(b.senderTicketHash) == 0 {
		b.senderTicketHash = make([]byte, len(senderHash))
		copy(b.senderTicketHash, senderHash[:])
		b.expectedReceiverHash = make([]byte, len(expectedRecvHash))
		copy(b.expectedReceiverHash, expectedRecvHash)
	}

	// Thay thế kết nối Sender cũ nếu Sender reconnect
	var oldSender *SafeConn
	if b.SenderConn != nil {
		log.Printf("[Bridge %s] Thay thế kết nối SENDER cũ bằng kết nối mới (Sender Retry)", b.StreamId)
		oldSender = b.SenderConn
	}
	b.SenderConn = newSender

	// Cập nhật Dynamic TTL theo giá trị của Sender
	ttl := b.clampTTL(ttlSeconds)
	b.resetTTLTimerLocked(ttl)

	var kickedRogueReceiver *SafeConn
	shouldStartForward := false

	switch b.state {
	case StateEmpty:
		b.state = StateSenderOnly
	case StateReceiverWaiting:
		b.stopPreSenderTimerLocked()
		// Đối chiếu pendingReceiverTicketHash với expectedReceiverHash của Sender
		if !b.requireAuthTicket || subtle.ConstantTimeCompare(b.pendingReceiverTicketHash, b.expectedReceiverHash) == 1 {
			b.state = StateActive
			b.stopTTLTimerLocked()
			if !b.forwardStarted {
				b.forwardStarted = true
				shouldStartForward = true
			}
		} else {
			// Phát hiện Rogue Receiver chiếm slot trước -> đá ngay, giữ cầu ở SENDER_ONLY!
			log.Printf("[Bridge %s] Cảnh báo an ninh: Đá Receiver giả mạo chiếm slot trước vì không khớp peerTicketHash", b.StreamId)
			kickedRogueReceiver = b.ReceiverConn
			b.ReceiverConn = nil
			b.pendingReceiverTicketHash = nil
			b.receiverClientId = ""
			b.state = StateSenderOnly
		}
	case StateSenderOnly:
		// Sender chính chủ reconnect khi chưa có Receiver -> giữ trạng thái SENDER_ONLY với TTL đã reset
	}
	b.mu.Unlock()

	if oldSender != nil {
		_ = oldSender.Close()
	}
	if kickedRogueReceiver != nil {
		_ = kickedRogueReceiver.WriteJSON(AttachResponse{
			Status:   "ERROR",
			StreamId: b.StreamId,
			Role:     "RECEIVER",
			Message:  "Xác thực vé ủy quyền thất bại khi đối chiếu với người gửi",
		})
		_ = kickedRogueReceiver.Close()
	}

	// Gửi xác nhận ATTACHED qua SafeConn (writeMu) TRƯỚC khi khởi động vòng lặp forwarding
	_ = newSender.WriteJSON(AttachResponse{
		Status:   "ATTACHED",
		StreamId: b.StreamId,
		Role:     "SENDER",
		Message:  "Đã kết nối vào kênh chuyển tiếp Zero-Knowledge thành công",
	})

	go b.readLoop(newSender, b.fromSender, "Sender")
	if shouldStartForward {
		go b.runForwardingLoops()
	}
	return AttachOK
}

// AttachReceiver gắn kết nối RECEIVER nguyên tử theo máy trạng thái 4 trạng thái (ADR-08 [8B]).
func (b *ChannelBridge) AttachReceiver(newRecv *SafeConn, authTicket string, clientId ...string) AttachOutcome {
	recvHash := sha256.Sum256([]byte(authTicket))
	trimmedClientId := ""
	if len(clientId) > 0 {
		trimmedClientId = strings.TrimSpace(clientId[0])
	}

	b.mu.Lock()
	if b.state == StateClosed {
		b.mu.Unlock()
		return AttachClosed
	}

	switch b.state {
	case StateEmpty:
		// Receiver đến trước Sender -> chỉ lưu tạm vào RECEIVER_WAITING, KHÔNG ghi senderTicketHash!
		b.ReceiverConn = newRecv
		b.pendingReceiverTicketHash = make([]byte, len(recvHash))
		copy(b.pendingReceiverTicketHash, recvHash[:])
		b.receiverClientId = trimmedClientId
		b.state = StateReceiverWaiting
		b.ensureMaxTTLTimerLocked()
		b.startPreSenderTimerLocked()
		b.mu.Unlock()
		_ = newRecv.WriteJSON(AttachResponse{
			Status:   "ATTACHED",
			StreamId: b.StreamId,
			Role:     "RECEIVER",
			Message:  "Đã kết nối vào kênh chuyển tiếp Zero-Knowledge thành công",
		})
		go b.readLoop(newRecv, b.fromReceiver, "Receiver")
		return AttachOK

	case StateSenderOnly:
		// Đối chiếu constant-time với expectedReceiverHash do Sender đăng ký
		if b.requireAuthTicket && subtle.ConstantTimeCompare(b.expectedReceiverHash, recvHash[:]) != 1 {
			b.mu.Unlock()
			return AttachAuthFailed
		}
		b.ReceiverConn = newRecv
		b.receiverClientId = trimmedClientId
		b.state = StateActive
		b.stopTTLTimerLocked()
		b.ensureMaxTTLTimerLocked()
		shouldStartForward := false
		if !b.forwardStarted {
			b.forwardStarted = true
			shouldStartForward = true
		}
		b.mu.Unlock()
		_ = newRecv.WriteJSON(AttachResponse{
			Status:   "ATTACHED",
			StreamId: b.StreamId,
			Role:     "RECEIVER",
			Message:  "Đã kết nối vào kênh chuyển tiếp Zero-Knowledge thành công",
		})
		go b.readLoop(newRecv, b.fromReceiver, "Receiver")
		if shouldStartForward {
			go b.runForwardingLoops()
		}
		return AttachOK

	case StateReceiverWaiting:
		if trimmedClientId != "" && b.receiverClientId != "" && subtle.ConstantTimeCompare([]byte(b.receiverClientId), []byte(trimmedClientId)) == 1 {
			if b.requireAuthTicket && subtle.ConstantTimeCompare(b.pendingReceiverTicketHash, recvHash[:]) != 1 {
				b.mu.Unlock()
				return AttachAuthFailed
			}
			oldRecv := b.ReceiverConn
			b.ReceiverConn = newRecv
			b.startPreSenderTimerLocked()
			b.mu.Unlock()
			if oldRecv != nil {
				_ = oldRecv.Close()
			}
			log.Printf("[Bridge %s] Thay thế kết nối RECEIVER đang chờ bằng kết nối mới (clientId khớp)", b.StreamId)
			_ = newRecv.WriteJSON(AttachResponse{
				Status:   "ATTACHED",
				StreamId: b.StreamId,
				Role:     "RECEIVER",
				Message:  "Đã kết nối vào kênh chuyển tiếp Zero-Knowledge thành công",
			})
			go b.readLoop(newRecv, b.fromReceiver, "Receiver")
			return AttachOK
		}
		// Chống DoS ghi đè slot chờ của Receiver trước
		b.mu.Unlock()
		return AttachBusy

	case StateActive:
		// Nếu vé sai -> báo lỗi xác thực; nếu chính chủ Receiver (trùng clientId) nối lại -> đóng bridge cũ để mở cầu nối mới sạch
		if b.requireAuthTicket && subtle.ConstantTimeCompare(b.expectedReceiverHash, recvHash[:]) != 1 {
			b.mu.Unlock()
			return AttachAuthFailed
		}
		if trimmedClientId != "" && b.receiverClientId != "" && subtle.ConstantTimeCompare([]byte(b.receiverClientId), []byte(trimmedClientId)) == 1 {
			b.mu.Unlock()
			log.Printf("[Bridge %s] Đóng bridge Active cũ khi Receiver chính chủ tái kết nối", b.StreamId)
			b.Close()
			return AttachClosed
		}
		log.Printf("[Bridge %s] Kênh đang bận phục vụ RECEIVER khác (1-1 Conflict)", b.StreamId)
		b.mu.Unlock()
		return AttachBusy
	}

	b.mu.Unlock()
	return AttachClosed
}

func (b *ChannelBridge) readLoop(conn *SafeConn, out chan<- StreamPayload, role string) {
	stopPing := make(chan struct{})
	defer func() {
		close(stopPing)
		b.mu.Lock()
		isCurrent := false
		if role == "Sender" && b.SenderConn == conn {
			isCurrent = true
		} else if role == "Receiver" && b.ReceiverConn == conn {
			isCurrent = true
		}
		b.mu.Unlock()

		if isCurrent {
			b.Close()
		}
	}()

	if b.pingInterval > 0 && b.pongWait > 0 {
		_ = conn.SetReadDeadline(time.Now().Add(b.pongWait))
		conn.SetPongHandler(func(string) error {
			_ = conn.SetReadDeadline(time.Now().Add(b.pongWait))
			return nil
		})
		go func() {
			ticker := time.NewTicker(b.pingInterval)
			defer ticker.Stop()
			for {
				select {
				case <-stopPing:
					return
				case <-b.done:
					return
				case <-ticker.C:
					if err := conn.WritePing(); err != nil {
						log.Printf("[Bridge %s] Ping tới %s thất bại (%v), đóng kết nối chết.", b.StreamId, role, err)
						_ = conn.Close()
						return
					}
				}
			}
		}()
	}

	for {
		msgType, data, err := conn.ReadMessage()
		if err != nil {
			b.mu.Lock()
			closed := b.state == StateClosed
			b.mu.Unlock()
			if !closed {
				log.Printf("[Bridge %s] Kết nối %s bị ngắt: %v", b.StreamId, role, err)
			}
			return
		}
		if b.pongWait > 0 {
			_ = conn.SetReadDeadline(time.Now().Add(b.pongWait))
		}

		select {
		case <-b.done:
			return
		case out <- StreamPayload{MsgType: msgType, Data: data}:
		case <-time.After(30 * time.Second):
			log.Printf("[Bridge %s] Bộ đệm RAM chuyển tiếp từ %s đầy quá 30s. Hủy phiên.", b.StreamId, role)
			return
		}
	}
}

func (b *ChannelBridge) runForwardingLoops() {
	log.Printf("[Bridge %s] Cả hai bên Sender và Receiver đã sẵn sàng. Bắt đầu chuyển tiếp E2EE...", b.StreamId)

	var wg sync.WaitGroup
	wg.Add(2)

	// Goroutine 1: Chuyển tiếp từ Sender sang Receiver
	go func() {
		defer wg.Done()
		for {
			select {
			case <-b.done:
				return
			case msg, ok := <-b.fromSender:
				if !ok {
					return
				}
				b.mu.Lock()
				rc := b.ReceiverConn
				b.mu.Unlock()
				if rc == nil {
					return
				}
				if err := rc.WriteMessage(msg.MsgType, msg.Data); err != nil {
					log.Printf("[Bridge %s] Lỗi gửi dữ liệu Sender -> Receiver: %v", b.StreamId, err)
					b.Close()
					return
				}
			}
		}
	}()

	// Goroutine 2: Chuyển tiếp từ Receiver sang Sender
	go func() {
		defer wg.Done()
		for {
			select {
			case <-b.done:
				return
			case msg, ok := <-b.fromReceiver:
				if !ok {
					return
				}
				b.mu.Lock()
				sc := b.SenderConn
				b.mu.Unlock()
				if sc == nil {
					return
				}
				if err := sc.WriteMessage(msg.MsgType, msg.Data); err != nil {
					log.Printf("[Bridge %s] Lỗi gửi dữ liệu Receiver -> Sender: %v", b.StreamId, err)
					b.Close()
					return
				}
			}
		}
	}()

	wg.Wait()
	log.Printf("[Bridge %s] Phiên chuyển tiếp hoàn tất và đã đóng an toàn.", b.StreamId)
}

// Close dọn dẹp timer, chuyển trạng thái sang StateClosed và đóng an toàn cả hai kết nối.
func (b *ChannelBridge) Close() {
	b.closeOnce.Do(func() {
		b.mu.Lock()
		b.state = StateClosed
		b.timerGen++
		if b.ttlTimer != nil {
			b.ttlTimer.Stop()
			b.ttlTimer = nil
		}
		if b.maxTTLTimer != nil {
			b.maxTTLTimer.Stop()
			b.maxTTLTimer = nil
		}
		if b.preSenderTimer != nil {
			b.preSenderTimer.Stop()
			b.preSenderTimer = nil
		}
		sc := b.SenderConn
		rc := b.ReceiverConn
		b.SenderConn = nil
		b.ReceiverConn = nil
		b.mu.Unlock()

		b.doneOnce.Do(func() {
			close(b.done)
		})

		if sc != nil {
			_ = sc.Close()
		}
		if rc != nil {
			_ = rc.Close()
		}

		if b.onClosed != nil {
			b.onClosed(b.StreamId)
		}
	})
}
