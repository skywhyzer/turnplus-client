package main

// turnHealth — короткоживущая health-таблица TURN-эндпоинтов (host:port +
// транспорт). В отличие от hashPool (пул VK-звонков с необратимым failover по
// хешу), здесь ошибка TURN-адреса — временная: адрес «остывает» на
// turnHealthCooldown и снова считается живым, когда TTL истёк. Логика
// повторяет dns_chain.go (failedUntil/order/markFailed/markOK), но ключ —
// TURN-адрес, а не DNS-сервер.
//
// Таблица нужна для двух вещей:
//   - selectTurnTarget сначала перебирает живые адреса, «остывающие» — только
//     если живых не осталось;
//   - серия UDP-отказов на одном адресе (turnTCPFallbackAfterUDPFails)
//     включает одну попытку TCP на тот же адрес (см. RunSession).

import (
	"log"
	"sync"
	"time"
)

const (
	// turnHealthCooldown — сколько адрес считается «мёртвым» после ошибки
	// dial/Allocate. 45 с — в пределах требуемых 30–60 с.
	turnHealthCooldown = 45 * time.Second
	// turnTCPFallbackAfterUDPFails — сколько подряд UDP-отказов на одном
	// адресе нужно, чтобы попробовать TCP.
	turnTCPFallbackAfterUDPFails = 2
)

// turnHealthKey — адрес вместе с транспортом: один и тот же host:port по UDP
// и по TCP — разные эндпоинты, и «мёртвый UDP» не должен охлаждать TCP.
type turnHealthKey struct {
	addr      string
	transport string
}

type turnHealth struct {
	mu          sync.Mutex
	cooldown    time.Duration
	now         func() time.Time
	failedUntil map[turnHealthKey]time.Time
	udpFails    map[string]int // серия UDP-отказов по host:port
}

func newTurnHealth() *turnHealth {
	return newTurnHealthWithClock(time.Now)
}

// newTurnHealthWithClock — вариант с инъекцией часов для тестов.
func newTurnHealthWithClock(now func() time.Time) *turnHealth {
	return &turnHealth{
		cooldown:    turnHealthCooldown,
		now:         now,
		failedUntil: make(map[turnHealthKey]time.Time),
		udpFails:    make(map[string]int),
	}
}

func (h *turnHealth) key(t turnTarget) turnHealthKey {
	return turnHealthKey{addr: t.Addr, transport: t.Transport}
}

// isCooling — адрес сейчас в cooldown после ошибки.
func (h *turnHealth) isCooling(t turnTarget) bool {
	if h == nil {
		return false
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.now().Before(h.failedUntil[h.key(t)])
}

// markFailed помечает эндпоинт мёртвым на cooldown и увеличивает серию
// UDP-отказов. Первый отказ по адресу логируется, повторные — нет (как в
// dns_chain.go), чтобы не залить лог на массовом переподключении.
func (h *turnHealth) markFailed(t turnTarget, err error) {
	if h == nil {
		return
	}
	h.mu.Lock()
	now := h.now()
	k := h.key(t)
	first := h.failedUntil[k].IsZero() || now.After(h.failedUntil[k])
	h.failedUntil[k] = now.Add(h.cooldown)
	if t.Transport == turnTransportUDP {
		h.udpFails[t.Addr]++
	}
	h.mu.Unlock()

	if first {
		log.Printf("[TURN Health] %s (%s) не отвечает: %v — охлаждаем на %v",
			t.Addr, t.Transport, err, h.cooldown)
	}
}

// markOK снимает cooldown с эндпоинта и сбрасывает серию UDP-отказов.
func (h *turnHealth) markOK(t turnTarget) {
	if h == nil {
		return
	}
	h.mu.Lock()
	k := h.key(t)
	delete(h.failedUntil, k)
	if t.Transport == turnTransportUDP {
		h.udpFails[t.Addr] = 0
	}
	h.mu.Unlock()
}

// shouldFallbackToTCP — на этом адресе уже была серия UDP-отказов, значит
// имеет смысл одна повторная попытка TCP (по локальной копии turnTarget).
func (h *turnHealth) shouldFallbackToTCP(t turnTarget) bool {
	if h == nil || t.Transport != turnTransportUDP {
		return false
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.udpFails[t.Addr] >= turnTCPFallbackAfterUDPFails
}

// udpFailStreak — для тестов/диагностики.
func (h *turnHealth) udpFailStreak(addr string) int {
	if h == nil {
		return 0
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.udpFails[addr]
}

// orderTargets стабильно переставляет кандидатов: сначала живые (в исходном
// порядке ротации), затем «остывающие». Если живых нет — остывающие всё равно
// возвращаются: лучше попробовать, чем сдаться.
func (h *turnHealth) orderTargets(targets []turnTarget) []turnTarget {
	if h == nil || len(targets) < 2 {
		return targets
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	now := h.now()
	alive := make([]turnTarget, 0, len(targets))
	cooling := make([]turnTarget, 0, len(targets))
	for _, t := range targets {
		if now.Before(h.failedUntil[h.key(t)]) {
			cooling = append(cooling, t)
		} else {
			alive = append(alive, t)
		}
	}
	return append(alive, cooling...)
}
