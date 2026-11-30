package main

import (
	"strings"
	"testing"
	"time"
)

func TestBuildAuthPayload(t *testing.T) {
	got := string(BuildAuth("dev-1", "p@ss"))
	if got != "AUTH:dev-1|p@ss" {
		t.Fatalf("BuildAuth = %q, want AUTH:dev-1|p@ss", got)
	}
	if !strings.HasPrefix(got, "AUTH:") {
		t.Fatal("AUTH payload must keep the AUTH: prefix")
	}
}

func TestAuthRetransmitPlanStopsOnFirstRX(t *testing.T) {
	t0 := time.Unix(1_000_000, 0)
	p := newAuthRetransmitPlan(t0)

	// Тишина 1 с — рано.
	if send, done := p.step(t0.Add(time.Second), false); send || done {
		t.Fatalf("1s silence: send=%v done=%v, want false/false", send, done)
	}
	// Тишина 4 с — первый повтор.
	if send, done := p.step(t0.Add(authRetransmitInterval), false); !send || done {
		t.Fatalf("4s silence: send=%v done=%v, want true/false", send, done)
	}
	// Любой RX после этого — немедленный стоп, без смещения AUTH: → READY.
	if send, done := p.step(t0.Add(authRetransmitInterval+time.Second), true); send || !done {
		t.Fatalf("RX after first retransmit: send=%v done=%v, want false/true", send, done)
	}
}

func TestAuthRetransmitPlanMaxAttempts(t *testing.T) {
	t0 := time.Unix(1_000_000, 0)
	p := newAuthRetransmitPlan(t0)
	sends := 0
	now := t0
	for i := 0; i < 100; i++ {
		now = now.Add(authRetransmitPoll)
		send, done := p.step(now, false)
		if send {
			sends++
		}
		if done {
			break
		}
	}
	if sends != authRetransmitMax {
		t.Fatalf("retransmits = %d, want %d (всего ≤ 3 отправок)", sends, authRetransmitMax)
	}
	// После исчерпания лимита step больше не шлёт и завершается.
	if send, done := p.step(now.Add(time.Hour), false); send || !done {
		t.Fatalf("after max: send=%v done=%v, want false/true", send, done)
	}
}

func TestAuthRetransmitPlanNoSendBeforeInterval(t *testing.T) {
	t0 := time.Unix(1_000_000, 0)
	p := newAuthRetransmitPlan(t0)
	for _, dt := range []time.Duration{0, 500 * time.Millisecond, authRetransmitInterval - time.Millisecond} {
		if send, done := p.step(t0.Add(dt), false); send || done {
			t.Fatalf("dt=%v: send=%v done=%v, want false/false", dt, send, done)
		}
	}
}
