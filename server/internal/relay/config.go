package relay

import (
	"os"
	"strconv"
	"strings"
	"time"
)

// ServerConfig chứa toàn bộ cấu hình kỹ thuật và môi trường cho Relay Server.
// Hỗ trợ nạp linh hoạt từ biến môi trường (ENV) với giá trị dự phòng chuẩn kỹ thuật.
type ServerConfig struct {
	Port                string
	MaxActiveBridges    int
	ChannelQueueSize    int
	SocketBufferSize    int
	AttachTimeout       time.Duration
	WriteTimeout        time.Duration
	ReadTimeout         time.Duration
	IdleTimeout         time.Duration
	GracefulStopTimeout time.Duration
	RequireAuthTicket   bool
	MinAuthTicketLength int
	AuthTicketSecret    string
	RateLimitRPS        float64
	RateLimitBurst      int
	RateLimitMaxBuckets int
	TrustProxyHeaders    bool
	TrustLoopbackProxy   bool
	PreSenderWaitTimeout time.Duration
	MaxBridgeTTL         time.Duration
	PingInterval         time.Duration
	PongWait             time.Duration
	DiscoveryEnabled     bool
	DiscoveryPort        int
}

// DefaultConfig nạp cấu hình mặc định, ưu tiên đọc biến môi trường nếu có.
func DefaultConfig() *ServerConfig {
	port := getEnv("PORT", "8080")
	maxBridges := getEnvAsInt("MAX_ACTIVE_BRIDGES", 200)
	queueSize := getEnvAsInt("CHANNEL_QUEUE_SIZE", 80)
	socketBuf := getEnvAsInt("SOCKET_BUFFER_BYTES", 64*1024)
	requireTicket := getEnvAsBool("REQUIRE_AUTH_TICKET", true)
	minTicketLen := getEnvAsInt("MIN_AUTH_TICKET_LENGTH", 16)
	ticketSecret := strings.TrimSpace(getEnv("AUTH_TICKET_SECRET", ""))
	rateRPS := getEnvAsFloat("RATE_LIMIT_RPS", 10.0)
	rateBurst := getEnvAsInt("RATE_LIMIT_BURST", 20)
	rateMaxBuckets := getEnvAsInt("RATE_LIMIT_MAX_BUCKETS", 10000)
	trustProxy := getEnvAsBool("TRUST_PROXY_HEADERS", false)
	trustLoopback := getEnvAsBool("TRUST_LOOPBACK_PROXY", true)
	preSenderWaitSec := clampInt(getEnvAsInt("PRE_SENDER_WAIT_TIMEOUT_SECONDS", 30), 5, 120)
	maxBridgeTtlSec := clampInt(getEnvAsInt("MAX_BRIDGE_TTL_SECONDS", 3600), 60, 86400)
	discoveryEnabled := getEnvAsBool("RELAY_DISCOVERY_ENABLED", true)
	discoveryPort := clampInt(getEnvAsInt("RELAY_DISCOVERY_PORT", 8081), 1, 65535)

	return &ServerConfig{
		Port:                 port,
		MaxActiveBridges:     maxBridges,
		ChannelQueueSize:     queueSize,
		SocketBufferSize:     socketBuf,
		AttachTimeout:        15 * time.Second,
		WriteTimeout:         30 * time.Second,
		ReadTimeout:          30 * time.Second,
		IdleTimeout:          120 * time.Second,
		GracefulStopTimeout:  10 * time.Second,
		RequireAuthTicket:    requireTicket,
		MinAuthTicketLength:  minTicketLen,
		AuthTicketSecret:     ticketSecret,
		RateLimitRPS:         rateRPS,
		RateLimitBurst:       rateBurst,
		RateLimitMaxBuckets:  rateMaxBuckets,
		TrustProxyHeaders:    trustProxy,
		TrustLoopbackProxy:   trustLoopback,
		PreSenderWaitTimeout: time.Duration(preSenderWaitSec) * time.Second,
		MaxBridgeTTL:         time.Duration(maxBridgeTtlSec) * time.Second,
		PingInterval:         15 * time.Second,
		PongWait:             35 * time.Second,
		DiscoveryEnabled:     discoveryEnabled,
		DiscoveryPort:        discoveryPort,
	}
}

func clampInt(v, minVal, maxVal int) int {
	if v < minVal {
		return minVal
	}
	if v > maxVal {
		return maxVal
	}
	return v
}

func getEnv(key, fallback string) string {
	if val := os.Getenv(key); val != "" {
		return val
	}
	return fallback
}

func getEnvAsInt(key string, fallback int) int {
	if valStr := os.Getenv(key); valStr != "" {
		if val, err := strconv.Atoi(valStr); err == nil {
			return val
		}
	}
	return fallback
}

func getEnvAsFloat(key string, fallback float64) float64 {
	if valStr := os.Getenv(key); valStr != "" {
		if val, err := strconv.ParseFloat(valStr, 64); err == nil {
			return val
		}
	}
	return fallback
}

func getEnvAsBool(key string, fallback bool) bool {
	if valStr := os.Getenv(key); valStr != "" {
		switch strings.ToLower(strings.TrimSpace(valStr)) {
		case "true", "1", "yes":
			return true
		case "false", "0", "no":
			return false
		}
	}
	return fallback
}
