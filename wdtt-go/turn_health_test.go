package main

import (
	"errors"
	"testing"
	"time"
)

func TestTurnHealthCooldownAndMarkOK(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	clock := func() time.Time { return now }
	h := newTurnHealthWithClock(clock)

	udp := turnTarget{Addr: "1.2.3.4:3478", Transport: turnTransportUDP}
	if h.isCooling(udp) {
		t.Fatal("fresh target must not be cooling")
	}

	h.markFailed(udp, errors.New("dial timeout"))
	if !h.isCooling(udp) {
		t.Fatal("target must be cooling right after markFailed")
	}
	if got := h.udpFailStreak(udp.Addr); got != 1 {
		t.Fatalf("udp fail streak = %d, want 1", got)
	}

	// Транспорт различается: «мёртвый UDP» не охлаждает TCP на том же адресе.
	tcp := turnTarget{Addr: udp.Addr, Transport: turnTransportTCP}
	if h.isCooling(tcp) {
		t.Fatal("TCP target on the same addr must not be cooling")
	}

	// TTL: через cooldown адрес снова живой.
	now = now.Add(turnHealthCooldown + time.Second)
	if h.isCooling(udp) {
		t.Fatal("target must leave cooldown after TTL")
	}

	// markOK снимает cooldown и сбрасывает серию UDP-отказов.
	h.markFailed(udp, errors.New("timeout"))
	h.markOK(udp)
	if h.isCooling(udp) {
		t.Fatal("markOK must clear cooldown")
	}
	if got := h.udpFailStreak(udp.Addr); got != 0 {
		t.Fatalf("markOK must reset udp streak, got %d", got)
	}
}

func TestTurnHealthOrderPrefersAlive(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	h := newTurnHealthWithClock(func() time.Time { return now })
	a := turnTarget{Addr: "1.1.1.1:3478", Transport: turnTransportUDP}
	b := turnTarget{Addr: "2.2.2.2:3478", Transport: turnTransportUDP}
	c := turnTarget{Addr: "3.3.3.3:3478", Transport: turnTransportUDP}

	h.markFailed(a, errors.New("timeout"))
	order := h.orderTargets([]turnTarget{a, b, c})
	if order[0] != b || order[1] != c || order[2] != a {
		t.Fatalf("alive targets must go first in rotation order, got %+v", order)
	}

	// Все остывают — возвращаются все (лучше попробовать, чем сдаться).
	h.markFailed(b, errors.New("timeout"))
	h.markFailed(c, errors.New("timeout"))
	order = h.orderTargets([]turnTarget{a, b, c})
	if len(order) != 3 {
		t.Fatalf("all-cooling order must keep all targets, got %+v", order)
	}
}

func TestTurnHealthSelectTurnTargetSkipsCooling(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	h := newTurnHealthWithClock(func() time.Time { return now })
	entries := []string{"1.1.1.1:3478", "2.2.2.2:3478"}
	tp := &TurnParams{}

	// Базовый кандидат (idx+attempt=0) — 1.1.1.1, он остывает => берём 2.2.2.2.
	h.markFailed(turnTarget{Addr: "1.1.1.1:3478", Transport: turnTransportUDP}, errors.New("timeout"))
	got, err := selectTurnTarget(tp, entries, 0, 0, h)
	if err != nil {
		t.Fatal(err)
	}
	if got.Addr != "2.2.2.2:3478" {
		t.Fatalf("selectTurnTarget must skip cooling target, got %s", got.Addr)
	}

	// Когда остывают оба — возвращается базовый кандидат.
	h.markFailed(turnTarget{Addr: "2.2.2.2:3478", Transport: turnTransportUDP}, errors.New("timeout"))
	got, err = selectTurnTarget(tp, entries, 0, 0, h)
	if err != nil {
		t.Fatal(err)
	}
	if got.Addr != "1.1.1.1:3478" {
		t.Fatalf("all cooling: base candidate expected, got %s", got.Addr)
	}
}

func TestTurnHealthUDPFallbackThreshold(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	h := newTurnHealthWithClock(func() time.Time { return now })
	udp := turnTarget{Addr: "1.2.3.4:3478", Transport: turnTransportUDP}
	tcp := turnTarget{Addr: udp.Addr, Transport: turnTransportTCP}

	h.markFailed(udp, errors.New("timeout"))
	if h.shouldFallbackToTCP(udp) {
		t.Fatal("one UDP failure is not enough for TCP fallback")
	}
	h.markFailed(udp, errors.New("timeout"))
	if !h.shouldFallbackToTCP(udp) {
		t.Fatal("two consecutive UDP failures must trigger TCP fallback")
	}
	if h.shouldFallbackToTCP(tcp) {
		t.Fatal("fallback is UDP-only")
	}
}
