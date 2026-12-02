package main

import (
	"errors"
	"fmt"
	"log"
	"strings"
	"sync"
)

type hashSlot struct {
	hash   string
	failed bool
	reason string
}

// hashPool координирует список VK-звонков на время активной сессии:
// закрепляет рабочий звонок за группой, при фатальном отказе исключает
// нерабочий звонок из пула на текущую сессию и переключает группу на следующий.
type hashPool struct {
	mu        sync.Mutex
	slots     []hashSlot
	exhausted bool
}

func newHashPool(hashes []string) *hashPool {
	slots := make([]hashSlot, 0, len(hashes))
	for _, h := range hashes {
		if h == "" {
			continue
		}
		slots = append(slots, hashSlot{hash: h})
	}
	return &hashPool{slots: slots}
}

// pickForGroup выбирает рабочий звонок для группы groupIndex.
// Если предпочтительный слот уже помечен нерабочим, берётся первый живой из пула.
func (p *hashPool) pickForGroup(groupIndex int) (string, bool) {
	if p == nil {
		return "", false
	}
	p.mu.Lock()
	defer p.mu.Unlock()

	if len(p.slots) == 0 {
		return "", false
	}
	pref := groupIndex
	if pref < 0 {
		pref = 0
	}
	pref %= len(p.slots)
	if !p.slots[pref].failed {
		return p.slots[pref].hash, true
	}
	for i := 0; i < len(p.slots); i++ {
		idx := (pref + i) % len(p.slots)
		if !p.slots[idx].failed {
			return p.slots[idx].hash, true
		}
	}
	return "", false
}

// markFailedAndNext помечает failedHash как нерабочий и возвращает следующий живой
// звонок из пула. При первом отказе звонка печатает HASH_FAILED, при переключении —
// HASH_SWITCHED, при исчерпании всего пула — HASH_POOL_EXHAUSTED.
func (p *hashPool) markFailedAndNext(failedHash, reason string) (string, bool) {
	if p == nil {
		return "", false
	}
	p.mu.Lock()
	defer p.mu.Unlock()

	failedIdx := -1
	newlyFailed := false
	for i := range p.slots {
		if p.slots[i].hash == failedHash {
			failedIdx = i
			if !p.slots[i].failed {
				p.slots[i].failed = true
				p.slots[i].reason = reason
				newlyFailed = true
			}
			break
		}
	}
	if newlyFailed {
		cleanReason := sanitizeHashCheckMessage(reason)
		fmt.Printf("HASH_FAILED|%s|%s\n", failedHash, cleanReason)
		log.Printf("[VK Pool] Звонок %s помечен нерабочим: %s", shortLink(failedHash), cleanReason)
	}

	if len(p.slots) == 0 {
		return "", false
	}
	start := 0
	if failedIdx >= 0 {
		start = (failedIdx + 1) % len(p.slots)
	}
	for i := 0; i < len(p.slots); i++ {
		idx := (start + i) % len(p.slots)
		if !p.slots[idx].failed {
			nextHash := p.slots[idx].hash
			if newlyFailed {
				fmt.Printf("HASH_SWITCHED|%s|%s\n", failedHash, nextHash)
				log.Printf("[VK Pool] Переключение на запасной звонок: %s -> %s", shortLink(failedHash), shortLink(nextHash))
			}
			return nextHash, true
		}
	}

	if !p.exhausted {
		p.exhausted = true
		fmt.Printf("HASH_POOL_EXHAUSTED|%s\n", sanitizeHashCheckMessage(reason))
		log.Printf("[VK Pool] Все звонки в пуле оказались нерабочими (%s)", sanitizeHashCheckMessage(reason))
	}
	return "", false
}

func isFatalCallCredsError(err error) bool {
	if err == nil {
		return false
	}
	if _, ok := asCallUnavailableError(err); ok {
		return true
	}
	// VK закрыл анонимный вход в звонки: VK-хеш нерабочий навсегда, пул должен
	// пометить его HASH_FAILED и переключиться на следующий (нужна ОК-ссылка).
	if _, ok := asVKAnonymousDisabledError(err); ok {
		return true
	}
	var vkErr *vkCallsVKAPIError
	if errors.As(err, &vkErr) {
		if vkErr.Code == 951 || vkErr.Code == 954 || (vkErr.Code >= 9000 && vkErr.Code <= 9999) {
			return true
		}
	}
	text := strings.ToLower(err.Error())
	return strings.Contains(text, "call not found") ||
		strings.Contains(text, "invalid join link") ||
		strings.Contains(text, "callunavailable") ||
		strings.Contains(text, "хеш мёртв") ||
		strings.Contains(text, "anonymous calls are disabled") ||
		strings.Contains(text, "анонимный вход")
}
