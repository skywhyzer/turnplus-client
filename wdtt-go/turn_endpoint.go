package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"time"

	"github.com/pion/turn/v5"
)

// Транспорт до TURN-relay VK. Сама TURN/RTP-obfs логика от него не зависит,
// меняется только то, как телефон доходит до сервера VK:
//   - udp: как раньше;
//   - tcp: STUN/ChannelData поверх обычного TCP (turn.NewSTUNConn).
//
// TURN по TLS проверяли: VK не выдаёт turns:-адресов и не принимает TLS на
// своих TURN-серверах, поэтому такого транспорта нет.
const (
	turnTransportUDP = "udp"
	turnTransportTCP = "tcp"

	defaultTURNPort = "3478"
	turnDialTimeout = 10 * time.Second
)

func normalizeTurnTransport(s string) string {
	if strings.EqualFold(strings.TrimSpace(s), turnTransportTCP) {
		return turnTransportTCP
	}
	return turnTransportUDP
}

// turnURLsToAddresses приводит turn_server.urls из ответа VK к виду host:port.
func turnURLsToAddresses(urls []string) []string {
	var addresses []string
	for _, urlStr := range urls {
		clean := strings.Split(strings.TrimSpace(urlStr), "?")[0]
		address := strings.TrimPrefix(strings.TrimPrefix(clean, "turn:"), "turns:")
		if address != "" {
			addresses = append(addresses, address)
		}
	}
	return addresses
}

// splitHostPortDefault — net.SplitHostPort, но допускает адрес без порта.
func splitHostPortDefault(s, defPort string) (string, string, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return "", "", fmt.Errorf("пустой адрес")
	}
	if host, port, err := net.SplitHostPort(s); err == nil {
		if host == "" {
			return "", "", fmt.Errorf("пустой хост в %q", s)
		}
		return host, port, nil
	}
	host := strings.TrimSuffix(strings.TrimPrefix(s, "["), "]")
	if strings.ContainsAny(host, "[]") {
		return "", "", fmt.Errorf("некорректный адрес %q", s)
	}
	return host, defPort, nil
}

// parseTurnHosts разбирает список своих TURN-адресов из -turn
// ("1.2.3.4, 5.6.7.8:3478, [2001:db8::1]:443").
func parseTurnHosts(s string) []string {
	var hosts []string
	for _, part := range strings.FieldsFunc(s, func(r rune) bool {
		return r == ',' || r == ';' || r == ' ' || r == '\n' || r == '\t'
	}) {
		if part = strings.TrimSpace(part); part != "" {
			hosts = append(hosts, part)
		}
	}
	return hosts
}

// turnTarget — куда и как подключаться к TURN для одной сессии.
type turnTarget struct {
	Addr      string // host:port для dial и для turn.ClientConfig
	Transport string
}

// selectTurnTarget выбирает TURN-адрес для сессии idx с учётом номера
// попытки attempt: базовый кандидат — entries[(idx+attempt) % len(entries)],
// то есть при каждом ретрае воркера адрес сдвигается на следующий, а не
// долбится один и тот же. Свои адреса (tp.Hosts) заменяют хост VK и
// ротируются тем же индексом; порт из своего адреса важнее -port, а -port
// важнее порта VK.
//
// health (может быть nil) переставляет кандидатов: сначала живые адреса в
// порядке ротации, «остывающие» — только если живых не осталось.
func selectTurnTarget(tp *TurnParams, entries []string, idx, attempt int, health *turnHealth) (turnTarget, error) {
	if len(entries) == 0 {
		return turnTarget{}, fmt.Errorf("нет TURN URL в учетных данных")
	}
	base := idx + attempt
	if base < 0 {
		base = -base
	}

	candidates := make([]turnTarget, 0, len(entries))
	var lastErr error
	for k := 0; k < len(entries); k++ {
		pos := base + k
		entry := entries[pos%len(entries)]
		host, port, err := splitHostPortDefault(entry, defaultTURNPort)
		if err != nil {
			lastErr = fmt.Errorf("разбор TURN URL %q: %w", entry, err)
			continue
		}
		if tp.Port != "" {
			port = tp.Port
		}
		if len(tp.Hosts) > 0 {
			h, p, hostErr := splitHostPortDefault(tp.Hosts[pos%len(tp.Hosts)], "")
			if hostErr != nil {
				lastErr = fmt.Errorf("свой TURN-адрес: %w", hostErr)
				continue
			}
			host = h
			if p != "" {
				port = p
			}
		}
		candidates = append(candidates, turnTarget{
			Addr:      net.JoinHostPort(host, port),
			Transport: normalizeTurnTransport(tp.Transport),
		})
	}
	if len(candidates) == 0 {
		if lastErr != nil {
			return turnTarget{}, lastErr
		}
		return turnTarget{}, fmt.Errorf("нет валидных TURN-адресов")
	}
	if health != nil {
		candidates = health.orderTargets(candidates)
	}
	return candidates[0], nil
}

// connectedUDPConn — обёртка для connected UDP socket → PacketConn
type connectedUDPConn struct{ *net.UDPConn }

func (c *connectedUDPConn) WriteTo(p []byte, _ net.Addr) (int, error) { return c.Write(p) }

// dialTURNConn открывает сокет до TURN-сервера и оборачивает его в
// net.PacketConn, которого ждёт turn.ClientConfig.Conn.
//
// TCP использует штатный turn.NewSTUNConn из pion/turn (см.
// examples/turn-client/tcp): он сам разбирает STUN/ChannelData framing поверх
// потока. Нужен на сетях (замечено на Ростелекоме), где UDP до TURN-relay
// душится, а TCP проходит — сравни github.com/anton48/vk-turn-proxy-ios,
// который к той же VK/OK TURN-инфре по умолчанию ходит через TCP.
func dialTURNConn(ctx context.Context, t turnTarget) (net.PacketConn, io.Closer, error) {
	if t.Transport == turnTransportTCP {
		d := net.Dialer{Timeout: turnDialTimeout}
		c, err := d.DialContext(ctx, "tcp", t.Addr)
		if err != nil {
			return nil, nil, fmt.Errorf("подключение TURN TCP: %w", err)
		}
		return turn.NewSTUNConn(c), c, nil
	}
	resolved, err := net.ResolveUDPAddr("udp", t.Addr)
	if err != nil {
		return nil, nil, fmt.Errorf("резолв TURN: %w", err)
	}
	c, err := net.DialUDP("udp", nil, resolved)
	if err != nil {
		return nil, nil, fmt.Errorf("подключение TURN UDP: %w", err)
	}
	_ = c.SetReadBuffer(socketBufSize)
	_ = c.SetWriteBuffer(socketBufSize)
	return &connectedUDPConn{c}, c, nil
}
