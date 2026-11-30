package relay

import (
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

type ipBucket struct {
	tokens     float64
	lastRefill time.Time
	lastSeen   time.Time
}

// IPRateLimiter thực hiện giới hạn tần suất kết nối theo IP bằng thuật toán Token Bucket
// thuần thư viện chuẩn Go, chống tấn công WebSocket DoS / flood socket.
type IPRateLimiter struct {
	rps           float64
	burst         float64
	maxBuckets    int
	trustProxy    bool
	trustLoopback bool
	mu            sync.Mutex
	buckets       map[string]*ipBucket
	stopChan      chan struct{}
	stopOnce      sync.Once
}

// NewIPRateLimiter khởi tạo bộ giới hạn tần suất và goroutine dọn dẹp bucket hết hạn.
func NewIPRateLimiter(rps float64, burst int, trustProxy bool) *IPRateLimiter {
	return NewIPRateLimiterWithOptions(rps, burst, trustProxy, true, 10000)
}

// NewIPRateLimiterWithOptions khởi tạo IPRateLimiter với giới hạn kích thước bảng bucket và tùy chọn proxy loopback.
func NewIPRateLimiterWithOptions(rps float64, burst int, trustProxy bool, trustLoopback bool, maxBuckets int) *IPRateLimiter {
	if rps <= 0 {
		rps = 10.0
	}
	if burst <= 0 {
		burst = 20
	}
	if maxBuckets <= 0 {
		maxBuckets = 10000
	}
	rl := &IPRateLimiter{
		rps:           rps,
		burst:         float64(burst),
		maxBuckets:    maxBuckets,
		trustProxy:    trustProxy,
		trustLoopback: trustLoopback,
		buckets:       make(map[string]*ipBucket),
		stopChan:      make(chan struct{}),
	}
	go rl.cleanupLoop()
	return rl
}

func (rl *IPRateLimiter) cleanupLoop() {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-rl.stopChan:
			return
		case now := <-ticker.C:
			rl.mu.Lock()
			for ip, b := range rl.buckets {
				if now.Sub(b.lastSeen) > 5*time.Minute {
					delete(rl.buckets, ip)
				}
			}
			rl.mu.Unlock()
		}
	}
}

// Stop dừng goroutine dọn dẹp của bộ giới hạn tần suất.
func (rl *IPRateLimiter) Stop() {
	rl.stopOnce.Do(func() {
		close(rl.stopChan)
	})
}

// Allow kiểm tra xem địa chỉ IP nguồn có được phép gửi thêm yêu cầu hay không.
func (rl *IPRateLimiter) Allow(ip string) bool {
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()

	b, exists := rl.buckets[ip]
	if !exists {
		if rl.maxBuckets > 0 && len(rl.buckets) >= rl.maxBuckets {
			for k, existing := range rl.buckets {
				if now.Sub(existing.lastSeen) > 5*time.Minute {
					delete(rl.buckets, k)
				}
			}
			if len(rl.buckets) >= rl.maxBuckets {
				return false
			}
		}
		rl.buckets[ip] = &ipBucket{
			tokens:     rl.burst - 1.0,
			lastRefill: now,
			lastSeen:   now,
		}
		return true
	}

	elapsed := now.Sub(b.lastRefill).Seconds()
	if elapsed > 0 {
		b.tokens += elapsed * rl.rps
		if b.tokens > rl.burst {
			b.tokens = rl.burst
		}
		b.lastRefill = now
	}
	b.lastSeen = now

	if b.tokens < 1.0 {
		return false
	}
	b.tokens -= 1.0
	return true
}

// Middleware bọc HTTP handler với kiểm soát tốc độ theo IP, trả về HTTP 429 khi vượt ngưỡng.
func (rl *IPRateLimiter) Middleware(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		clientIP := rl.extractClientIP(r)
		if !rl.Allow(clientIP) {
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("Retry-After", "1")
			w.WriteHeader(http.StatusTooManyRequests)
			_ = json.NewEncoder(w).Encode(map[string]string{
				"status":  "ERROR",
				"message": "Quá nhiều yêu cầu từ địa chỉ IP của bạn, vui lòng thử lại sau.",
			})
			return
		}
		next(w, r)
	}
}

func (rl *IPRateLimiter) extractClientIP(r *http.Request) string {
	remoteHost, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		remoteHost = r.RemoteAddr
	}
	parsed := net.ParseIP(remoteHost)
	isLocalProxy := parsed != nil && parsed.IsLoopback()

	if rl.trustProxy || (rl.trustLoopback && isLocalProxy) {
		if cfIP := parseHeaderIP(r.Header.Get("CF-Connecting-IP")); cfIP != "" {
			return cfIP
		}
		if realIP := parseHeaderIP(r.Header.Get("X-Real-IP")); realIP != "" {
			return realIP
		}
		if xff := strings.TrimSpace(r.Header.Get("X-Forwarded-For")); xff != "" {
			parts := strings.Split(xff, ",")
			if len(parts) > 0 {
				if parsedXff := parseHeaderIP(parts[0]); parsedXff != "" {
					return parsedXff
				}
			}
		}
	}
	return remoteHost
}

func parseHeaderIP(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	if ip := net.ParseIP(trimmed); ip != nil {
		return ip.String()
	}
	return ""
}
