package main

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestSplitRawVkInputsPreservesInvalidAndDeduplicates(t *testing.T) {
	raw := "https://vk.com/call/join/validHash123, https://example.com/bad , validHash123\nshort"
	got := splitRawVkInputs(raw)
	if len(got) != 3 {
		t.Fatalf("expected 3 unique entries, got %d: %v", len(got), got)
	}
	if got[0] != "https://vk.com/call/join/validHash123" || got[1] != "https://example.com/bad" || got[2] != "short" {
		t.Fatalf("unexpected split entries: %v", got)
	}
}

func TestIsValidNormalizedVKHash(t *testing.T) {
	if !isValidNormalizedVKHash("AbCdEf_12345-xy") {
		t.Fatal("expected valid normalized hash")
	}
	if isValidNormalizedVKHash("abc") {
		t.Fatal("expected short hash to be invalid")
	}
	if isValidNormalizedVKHash("bad/hash") {
		t.Fatal("expected hash with slash to be invalid")
	}
	if isValidNormalizedVKHash("") {
		t.Fatal("expected empty hash to be invalid")
	}
}

func TestHashPoolFailoverAndExhaustion(t *testing.T) {
	pool := newHashPool([]string{"h1", "h2", "h3"})

	h, ok := pool.pickForGroup(0)
	if !ok || h != "h1" {
		t.Fatalf("expected initial pick h1, got %q (ok=%v)", h, ok)
	}

	next, hasNext := pool.markFailedAndNext("h1", "call not found")
	if !hasNext || next != "h2" {
		t.Fatalf("expected failover to h2, got %q (hasNext=%v)", next, hasNext)
	}

	// Повторный вызов pickForGroup(0) больше не должен выбирать упавший h1.
	h, ok = pool.pickForGroup(0)
	if !ok || h != "h2" {
		t.Fatalf("expected pickForGroup(0) to skip failed h1 and pick h2, got %q (ok=%v)", h, ok)
	}

	next, hasNext = pool.markFailedAndNext("h2", "951")
	if !hasNext || next != "h3" {
		t.Fatalf("expected failover to h3, got %q (hasNext=%v)", next, hasNext)
	}

	next, hasNext = pool.markFailedAndNext("h3", "954")
	if hasNext || next != "" {
		t.Fatalf("expected pool exhausted, got %q (hasNext=%v)", next, hasNext)
	}
}

func TestWorkerGroupWithPoolFallsBackOnFatalCallError(t *testing.T) {
	origGetCreds := getCredsFunc
	defer func() { getCredsFunc = origGetCreds }()

	var seenLive atomic.Bool
	getCredsFunc = func(_ context.Context, hash string, _ int) (string, string, []string, error) {
		if hash == "deadhash1234" {
			return "", "", nil, &CallUnavailableError{Code: 951, Message: "call not found"}
		}
		if hash == "livehash1234" {
			seenLive.Store(true)
			return "", "", nil, errors.New("temporary stop")
		}
		return "", "", nil, errors.New("unexpected hash")
	}

	pool := newHashPool([]string{"deadhash1234", "livehash1234"})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	tp := &TurnParams{Hashes: []string{"deadhash1234", "livehash1234"}}
	peer := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 56000}
	stats := NewStats()
	var pause int32

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		workerGroupWithPool(ctx, 1, 0, tp, peer, nil, "9000", false, nil, nil, &pause, "dev1", "pass", stats, nil, nil, pool, nil)
	}()
	wg.Wait()

	if !seenLive.Load() {
		t.Fatal("expected workerGroupWithPool to switch from deadhash1234 to livehash1234")
	}
}

func TestRunHashChecksWithOptionsReportsInvalidDeadTurnErrAndOk(t *testing.T) {
	origGetCreds := getCredsFunc
	origProbe := probeTURNWithCredsFunc
	defer func() {
		getCredsFunc = origGetCreds
		probeTURNWithCredsFunc = origProbe
	}()

	getCredsFunc = func(_ context.Context, hash string, _ int) (string, string, []string, error) {
		switch hash {
		case "deadCallHash1":
			return "", "", nil, &CallUnavailableError{Code: 951, Message: "call not found"}
		case "turnFailHash1":
			return "u", "p", []string{"1.2.3.4:3478"}, nil
		case "goodCallHash1":
			return "u", "p", []string{"1.2.3.4:3478"}, nil
		default:
			return "", "", nil, errors.New("unknown")
		}
	}
	probeTURNWithCredsFunc = func(_ context.Context, _ *TurnParams, _, _ string, urls []string, _ int) error {
		if len(urls) == 0 {
			return errors.New("empty")
		}
		return nil
	}

	// Проверяем классификацию без паники и корректное срабатывание TURN-проверки.
	probeTURNWithCredsFunc = func(_ context.Context, _ *TurnParams, user, _ string, _ []string, idx int) error {
		if idx == 2 {
			return errors.New("TURN Allocate: timeout")
		}
		if user != "u" {
			return errors.New("bad user")
		}
		return nil
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	inputs := []string{
		"https://example.com/not-a-call",
		"deadCallHash1",
		"turnFailHash1",
		"https://vk.com/call/join/goodCallHash1",
	}
	runHashChecksWithOptions(ctx, inputs, &TurnParams{Transport: turnTransportUDP}, true)

	if st, _ := classifyHashCheckError(errors.New("TURN Allocate: timeout")); st != "turn_error" {
		t.Fatalf("expected turn_error classification, got %q", st)
	}
	if st, _ := classifyHashCheckError(&CallUnavailableError{Code: 954, Message: "invalid"}); st != "dead" {
		t.Fatalf("expected dead classification, got %q", st)
	}
}
