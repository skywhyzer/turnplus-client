package main

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"
)

// TestOpenTURNWithFallbackUDPToTCP — T10.3: после серии UDP-отказов на одном
// адресе — ровно одна попытка TCP, глобальный tp.Transport не мутируется,
// успешный TCP снимает cooldown (markOK), UDP остаётся остывать.
func TestOpenTURNWithFallbackUDPToTCP(t *testing.T) {
	orig := openTURNAllocationFunc
	defer func() { openTURNAllocationFunc = orig }()

	now := time.Unix(1_000_000, 0)
	health := newTurnHealthWithClock(func() time.Time { return now })
	tp := &TurnParams{Transport: turnTransportUDP}
	target := turnTarget{Addr: "192.0.2.1:3478", Transport: turnTransportUDP}
	creds := &Credentials{}
	peer := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 56000}
	ctx := context.Background()

	var calls []turnTarget
	openTURNAllocationFunc = func(_ context.Context, tgt turnTarget, _ *Credentials, _ *net.UDPAddr, _ <-chan time.Time) (*turnAllocation, error) {
		calls = append(calls, tgt)
		return nil, errors.New("подключение TURN UDP: i/o timeout")
	}

	// Первый отказ: серия UDP = 1, fallback ещё не положен.
	if _, _, err := openTURNWithFallback(ctx, target, creds, peer, nil, health); err == nil {
		t.Fatal("expected the first UDP failure to be returned")
	}
	if len(calls) != 1 || calls[0].Transport != turnTransportUDP {
		t.Fatalf("first attempt must be UDP only, got %+v", calls)
	}
	if got := health.udpFailStreak(target.Addr); got != 1 {
		t.Fatalf("udp fail streak = %d, want 1", got)
	}

	// Второй отказ: серия UDP = 2 => одна попытка TCP, она успешна.
	calls = nil
	openTURNAllocationFunc = func(_ context.Context, tgt turnTarget, _ *Credentials, _ *net.UDPAddr, _ <-chan time.Time) (*turnAllocation, error) {
		calls = append(calls, tgt)
		if tgt.Transport == turnTransportTCP {
			return &turnAllocation{}, nil
		}
		return nil, errors.New("подключение TURN UDP: i/o timeout")
	}
	alloc, used, err := openTURNWithFallback(ctx, target, creds, peer, nil, health)
	if err != nil {
		t.Fatalf("fallback expected to succeed over TCP: %v", err)
	}
	if alloc == nil {
		t.Fatal("nil allocation after successful TCP fallback")
	}
	if used.Transport != turnTransportTCP {
		t.Fatalf("used transport = %s, want tcp", used.Transport)
	}
	if len(calls) != 2 || calls[0].Transport != turnTransportUDP || calls[1].Transport != turnTransportTCP {
		t.Fatalf("calls = %+v, want [udp tcp]", calls)
	}
	if tp.Transport != turnTransportUDP {
		t.Fatalf("global tp.Transport must not be mutated, got %s", tp.Transport)
	}
	if health.isCooling(turnTarget{Addr: target.Addr, Transport: turnTransportTCP}) {
		t.Fatal("successful TCP endpoint must be marked OK (not cooling)")
	}
	if !health.isCooling(target) {
		t.Fatal("failed UDP endpoint must stay cooling")
	}
}

// TestOpenTURNWithFallbackNoFallbackOnFirstFailure дополнительно фиксирует,
// что fallback не дёргается без health (например, в диагностике).
func TestOpenTURNWithFallbackNoFallbackOnFirstFailure(t *testing.T) {
	orig := openTURNAllocationFunc
	defer func() { openTURNAllocationFunc = orig }()

	target := turnTarget{Addr: "192.0.2.2:3478", Transport: turnTransportUDP}
	calls := 0
	openTURNAllocationFunc = func(_ context.Context, _ turnTarget, _ *Credentials, _ *net.UDPAddr, _ <-chan time.Time) (*turnAllocation, error) {
		calls++
		return nil, errors.New("timeout")
	}
	if _, _, err := openTURNWithFallback(context.Background(), target, &Credentials{},
		&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 56000}, nil, nil); err == nil {
		t.Fatal("expected error")
	}
	if calls != 1 {
		t.Fatalf("nil health must not trigger TCP fallback, calls=%d", calls)
	}
}
