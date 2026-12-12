package relay

import (
	"context"
	"encoding/json"
	"net"
	"testing"
	"time"
)

func TestLanDiscoveryResponder_ValidProbeAndIgnoreInvalid(t *testing.T) {
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Không mở được UDP listener test: %v", err)
	}

	cfg := DefaultConfig()
	cfg.Port = "8080"

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	go serveDiscoveryLoop(ctx, pc, cfg)

	clientConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Không mở được UDP client test: %v", err)
	}
	defer func() { _ = clientConn.Close() }()

	// 1. Gửi gói rác -> không nhận được phản hồi
	_, _ = clientConn.WriteTo([]byte("RANDOM_NOISE_PACKET"), pc.LocalAddr())
	_ = clientConn.SetReadDeadline(time.Now().Add(120 * time.Millisecond))
	buf := make([]byte, 1024)
	if n, _, err := clientConn.ReadFrom(buf); err == nil && n > 0 {
		t.Fatalf("Kỳ vọng bỏ qua gói rác nhưng lại nhận được %d bytes", n)
	}

	// 2. Gửi gói probe chuẩn kèm nonce -> nhận JSON đầy đủ
	nonce := "abc123_XYZ-987"
	if _, err := clientConn.WriteTo([]byte(DiscoveryProbePrefix+nonce), pc.LocalAddr()); err != nil {
		t.Fatalf("Gửi probe thất bại: %v", err)
	}

	_ = clientConn.SetReadDeadline(time.Now().Add(1 * time.Second))
	n, _, err := clientConn.ReadFrom(buf)
	if err != nil {
		t.Fatalf("Không nhận được phản hồi UDP discovery: %v", err)
	}

	var resp DiscoveryResponse
	if err := json.Unmarshal(buf[:n], &resp); err != nil {
		t.Fatalf("JSON phản hồi không hợp lệ (%s): %v", string(buf[:n]), err)
	}

	if resp.Service != DiscoveryServiceName {
		t.Errorf("service sai: got %q, want %q", resp.Service, DiscoveryServiceName)
	}
	if resp.Scheme != "ws" {
		t.Errorf("scheme sai: got %q, want ws", resp.Scheme)
	}
	if resp.Port != 8080 {
		t.Errorf("port sai: got %d, want 8080", resp.Port)
	}
	if resp.Nonce != nonce {
		t.Errorf("nonce sai: got %q, want %q", resp.Nonce, nonce)
	}
}
