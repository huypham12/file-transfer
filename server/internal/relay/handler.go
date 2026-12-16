package relay

import (
	"encoding/json"
	"log"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/gorilla/websocket"
)

var upgrader = websocket.Upgrader{
	CheckOrigin: func(r *http.Request) bool {
		return true // Cho phép kết nối từ mọi thiết bị Android
	},
	ReadBufferSize:  64 * 1024,
	WriteBufferSize: 64 * 1024,
}

// AttachStreamMessage đại diện cho bản tin JSON thiết lập kênh từ Client (Protocol v2 / ADR-08 [8B]).
type AttachStreamMessage struct {
	Action         string `json:"action"`
	StreamId       string `json:"streamId"`
	Role           string `json:"role"` // "SENDER" hoặc "RECEIVER"
	AuthTicket     string `json:"authTicket,omitempty"`
	PeerTicketHash string `json:"peerTicketHash,omitempty"` // 64 lowercase hex SHA-256(relayTicketR), chỉ dùng bởi SENDER
	ClientId       string `json:"clientId,omitempty"`       // Định danh phiên ngẫu nhiên phía Receiver để phân biệt reconnect với máy khác
	TtlSeconds     int    `json:"ttlSeconds,omitempty"`
}

// AttachResponse phản hồi xác nhận kênh đã gắn thành công.
type AttachResponse struct {
	Status   string `json:"status"`
	StreamId string `json:"streamId"`
	Role     string `json:"role"`
	Message  string `json:"message,omitempty"`
}

// HandleStream xử lý nâng cấp WebSocket cho endpoint /v1/stream.
func HandleStream(hub *Hub) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			log.Printf("[Handler] Lỗi nâng cấp WebSocket: %v", err)
			return
		}

		// Đặt thời gian chờ đọc bản tin ATTACH_STREAM ban đầu
		_ = conn.SetReadDeadline(time.Now().Add(hub.Config().AttachTimeout))
		_, msgBytes, err := conn.ReadMessage()
		if err != nil {
			log.Printf("[Handler] Lỗi đọc bản tin ATTACH_STREAM: %v", err)
			_ = conn.Close()
			return
		}
		_ = conn.SetReadDeadline(time.Time{}) // Hủy deadline sau khi đã gắn kênh

		var attachMsg AttachStreamMessage
		if err := json.Unmarshal(msgBytes, &attachMsg); err != nil || attachMsg.Action != "ATTACH_STREAM" || attachMsg.StreamId == "" {
			log.Printf("[Handler] Bản tin ATTACH_STREAM không hợp lệ")
			_ = conn.WriteJSON(AttachResponse{
				Status:  "ERROR",
				Message: "Bản tin ATTACH_STREAM không hợp lệ",
			})
			_ = conn.Close()
			return
		}

		if attachMsg.Role != "SENDER" && attachMsg.Role != "RECEIVER" {
			log.Printf("[Handler] Vai trò không hợp lệ: %s", attachMsg.Role)
			_ = conn.WriteJSON(AttachResponse{
				Status:  "ERROR",
				Message: "Vai trò không hợp lệ (yêu cầu SENDER hoặc RECEIVER)",
			})
			_ = conn.Close()
			return
		}

		cfg := hub.Config()
		if cfg.RequireAuthTicket && len(strings.TrimSpace(attachMsg.AuthTicket)) < cfg.MinAuthTicketLength {
			log.Printf("[Handler] Từ chối stream [%s] (%s): thiếu authTicket hợp lệ", attachMsg.StreamId, attachMsg.Role)
			_ = conn.WriteJSON(AttachResponse{
				Status:   "ERROR",
				StreamId: attachMsg.StreamId,
				Role:     attachMsg.Role,
				Message:  "Yêu cầu authTicket hợp lệ để gắn kết nối vào Relay",
			})
			_ = conn.Close()
			return
		}
		if cfg.RequireAuthTicket && !VerifySignedTicket(attachMsg.StreamId, attachMsg.AuthTicket, cfg.AuthTicketSecret) {
			log.Printf("[Handler] Từ chối stream [%s] (%s): authTicket HMAC không hợp lệ", attachMsg.StreamId, attachMsg.Role)
			_ = conn.WriteJSON(AttachResponse{
				Status:   "ERROR",
				StreamId: attachMsg.StreamId,
				Role:     attachMsg.Role,
				Message:  "Chữ ký authTicket không hợp lệ",
			})
			_ = conn.Close()
			return
		}

		var peerHashBytes []byte
		if attachMsg.Role == "SENDER" {
			var ok bool
			peerHashBytes, ok = DecodePeerTicketHash(attachMsg.PeerTicketHash)
			if !ok {
				log.Printf("[Handler] Từ chối stream [%s] (SENDER): peerTicketHash không hợp lệ", attachMsg.StreamId)
				_ = conn.WriteJSON(AttachResponse{
					Status:   "ERROR",
					StreamId: attachMsg.StreamId,
					Role:     attachMsg.Role,
					Message:  "peerTicketHash phải là chuỗi SHA-256 hex 64 ký tự hợp lệ",
				})
				_ = conn.Close()
				return
			}
		}

		// Bọc SafeConn một lần duy nhất để mọi WriteJSON / WriteMessage đều đồng bộ qua writeMu
		safeConn := NewSafeConn(conn)

		// Thử tối đa 3 lần phòng trường hợp bridge cũ vừa chuyển StateClosed ngay khoảnh khắc tra cứu
		var outcome AttachOutcome
		for attempt := 0; attempt < 3; attempt++ {
			bridge, isNew := hub.GetOrCreateBridge(attachMsg.StreamId)
			if bridge == nil {
				_ = safeConn.WriteJSON(AttachResponse{
					Status:  "ERROR",
					Message: "Máy chủ đang quá tải số phiên chuyển tiếp đồng thời (vui lòng thử lại sau)",
				})
				_ = safeConn.Close()
				return
			}

			switch attachMsg.Role {
			case "SENDER":
				outcome = bridge.AttachSender(safeConn, attachMsg.AuthTicket, peerHashBytes, attachMsg.TtlSeconds)
			case "RECEIVER":
				outcome = bridge.AttachReceiver(safeConn, attachMsg.AuthTicket, attachMsg.ClientId)
			}

			if outcome == AttachClosed && !isNew {
				hub.RemoveBridgeIfSame(attachMsg.StreamId, bridge)
				continue
			}
			if outcome != AttachOK && isNew {
				bridge.Close()
			}
			break
		}

		switch outcome {
		case AttachAuthFailed:
			log.Printf("[Handler] Cảnh báo an ninh: authTicket không khớp cho stream [%s] (%s) từ %s", attachMsg.StreamId, attachMsg.Role, r.RemoteAddr)
			_ = safeConn.WriteJSON(AttachResponse{
				Status:   "ERROR",
				StreamId: attachMsg.StreamId,
				Role:     attachMsg.Role,
				Message:  "Xác thực authTicket thất bại hoặc vé ủy quyền không hợp lệ",
			})
			_ = safeConn.Close()
			return

		case AttachBusy:
			log.Printf("[Handler] Kênh %s đang bận phục vụ Receiver khác", attachMsg.StreamId)
			_ = safeConn.WriteJSON(AttachResponse{
				Status:   "BUSY",
				StreamId: attachMsg.StreamId,
				Role:     attachMsg.Role,
				Message:  "Kênh chuyển tiếp Relay hiện đang bận truyền dữ liệu cho một thiết bị khác. Vui lòng chờ thiết bị trước hoàn tất hoặc kết nối chung mạng Wi-Fi (LAN) để nhận đồng thời.",
			})
			_ = safeConn.Close()
			return

		case AttachClosed:
			log.Printf("[Handler] Không thể gắn kết nối: phiên %s đã đóng", attachMsg.StreamId)
			_ = safeConn.WriteJSON(AttachResponse{
				Status:   "ERROR",
				StreamId: attachMsg.StreamId,
				Role:     attachMsg.Role,
				Message:  "Phiên chuyển tiếp đã đóng",
			})
			_ = safeConn.Close()
			return
		}

		log.Printf("[Relay] Stream [%s]: Da gan ket noi %s thanh cong (dia chi: %s)", attachMsg.StreamId, attachMsg.Role, r.RemoteAddr)
	}
}

// GetHostLanIP tự động phát hiện địa chỉ IPv4 Wi-Fi / LAN của máy tính đang chạy Relay Server.
func GetHostLanIP() string {
	interfaces, err := net.Interfaces()
	if err != nil {
		return ""
	}

	var candidates []string
	for _, iface := range interfaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.IsLoopback() || ip.To4() == nil {
				continue
			}
			ipStr := ip.String()
			if strings.HasPrefix(ipStr, "169.254.") {
				continue
			}
			nameLower := strings.ToLower(iface.Name)
			if strings.Contains(nameLower, "wi-fi") || strings.Contains(nameLower, "wlan") || strings.Contains(nameLower, "wireless") {
				return ipStr
			}
			if !strings.Contains(nameLower, "vmnet") && !strings.Contains(nameLower, "vbox") && !strings.Contains(nameLower, "virtual") {
				candidates = append(candidates, ipStr)
			}
		}
	}
	if len(candidates) > 0 {
		return candidates[0]
	}
	return ""
}

// HandleHealth xử lý endpoint kiểm tra sức khỏe hệ thống /health và trả về IP LAN của máy chủ.
func HandleHealth(hub *Hub) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]interface{}{
			"status":        "UP",
			"service":       "filetransfer-zero-knowledge-relay",
			"activeBridges": hub.CountActiveBridges(),
			"hostIp":        GetHostLanIP(),
			"timestamp":     time.Now().Unix(),
		})
	}
}
