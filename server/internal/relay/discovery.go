package relay

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"strconv"
	"strings"
)

const (
	// DiscoveryProbePrefix là tiền tố gói tin UDP dùng để thiết bị Android dò tìm Relay Server trong LAN.
	DiscoveryProbePrefix = "FILETRANSFER_RELAY_DISCOVER_V1:"
	// DiscoveryServiceName khớp với tên dịch vụ trả về tại endpoint /health.
	DiscoveryServiceName = "filetransfer-zero-knowledge-relay"
	maxDiscoveryPacket   = 512
)

// DiscoveryResponse là bản tin JSON phản hồi qua UDP unicast tới thiết bị gửi probe.
type DiscoveryResponse struct {
	Service string `json:"service"`
	Scheme  string `json:"scheme"`
	Port    int    `json:"port"`
	HostIp  string `json:"hostIp,omitempty"`
	Nonce   string `json:"nonce"`
}

// StartLanDiscoveryResponder lắng nghe gói probe UDP4 trong LAN và phản hồi thông tin kết nối Relay.
// Không làm dừng HTTP/WebSocket server nếu cổng UDP bị chiếm dụng.
func StartLanDiscoveryResponder(ctx context.Context, cfg *ServerConfig) {
	if cfg == nil || !cfg.DiscoveryEnabled || cfg.DiscoveryPort <= 0 {
		return
	}
	addr := fmt.Sprintf(":%d", cfg.DiscoveryPort)
	pc, err := net.ListenPacket("udp4", addr)
	if err != nil {
		log.Printf("[Discovery] Cảnh báo: không thể mở UDP LAN Discovery tại %s: %v", addr, err)
		return
	}
	log.Printf("[filetransfer Relay] LAN Discovery   : UDP %s (auto-discovery trên Wi-Fi)", pc.LocalAddr().String())
	go serveDiscoveryLoop(ctx, pc, cfg)
}

func serveDiscoveryLoop(ctx context.Context, pc net.PacketConn, cfg *ServerConfig) {
	defer func() { _ = pc.Close() }()

	go func() {
		<-ctx.Done()
		_ = pc.Close()
	}()

	buf := make([]byte, maxDiscoveryPacket)
	for {
		n, remoteAddr, err := pc.ReadFrom(buf)
		if err != nil {
			if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			log.Printf("[Discovery] Lỗi đọc gói UDP: %v", err)
			continue
		}

		nonce, ok := parseDiscoveryProbe(buf[:n])
		if !ok {
			continue
		}

		payload, err := buildDiscoveryResponse(cfg, nonce)
		if err != nil {
			continue
		}

		if _, err := pc.WriteTo(payload, remoteAddr); err != nil && ctx.Err() == nil {
			log.Printf("[Discovery] Không thể phản hồi tới %v: %v", remoteAddr, err)
		}
	}
}

func parseDiscoveryProbe(raw []byte) (string, bool) {
	text := strings.TrimSpace(string(raw))
	if !strings.HasPrefix(text, DiscoveryProbePrefix) {
		return "", false
	}
	nonce := strings.TrimPrefix(text, DiscoveryProbePrefix)
	if len(nonce) < 8 || len(nonce) > 64 {
		return "", false
	}
	for i := 0; i < len(nonce); i++ {
		c := nonce[i]
		isValid := (c >= 'a' && c <= 'z') ||
			(c >= 'A' && c <= 'Z') ||
			(c >= '0' && c <= '9') ||
			c == '-' || c == '_'
		if !isValid {
			return "", false
		}
	}
	return nonce, true
}

func buildDiscoveryResponse(cfg *ServerConfig, nonce string) ([]byte, error) {
	relayPort := 8080
	if cfg != nil && cfg.Port != "" {
		if parsed, err := strconv.Atoi(strings.TrimSpace(cfg.Port)); err == nil && parsed > 0 && parsed <= 65535 {
			relayPort = parsed
		}
	}
	resp := DiscoveryResponse{
		Service: DiscoveryServiceName,
		Scheme:  "ws",
		Port:    relayPort,
		HostIp:  GetHostLanIP(),
		Nonce:   nonce,
	}
	return json.Marshal(resp)
}
