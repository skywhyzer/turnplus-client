package main

// Установление TURN-аллокации вынесено из RunSession отдельным шагом: так
// UDP→TCP fallback повторяет весь путь (dial → NewClient → Listen → Allocate)
// на локальной копии turnTarget, не трогая глобальный tp.Transport и не
// дёргая getCredsFunc.

import (
	"context"
	"fmt"
	"io"
	"log"
	"net"
	"time"

	"github.com/pion/transport/v4/stdnet"
	"github.com/pion/turn/v5"
)

// turnAllocation — живая TURN-сессия: relay, закрыватор сокета и клиент
// (клиент нужен keepalive-горутине для SendBindingRequest).
type turnAllocation struct {
	relay  net.PacketConn
	closer io.Closer
	client *turn.Client
}

func (a *turnAllocation) close() {
	if a == nil {
		return
	}
	if a.relay != nil {
		_ = a.relay.Close()
	}
	if a.client != nil {
		a.client.Close()
	}
	if a.closer != nil {
		_ = a.closer.Close()
	}
}

// openTURNAllocationFunc — подменяется в тестах (fallback UDP→TCP).
var openTURNAllocationFunc = openTURNAllocation

// openTURNWithFallback открывает TURN-аллокацию и, если на этом адресе уже
// была серия UDP-отказов (turnHealth.shouldFallbackToTCP), делает ОДНУ
// повторную попытку по TCP на локальной копии turnTarget. Глобальный
// tp.Transport и креды не трогаются.
//
// Возвращает фактически использованный target (после возможного fallback).
func openTURNWithFallback(
	ctx context.Context,
	target turnTarget,
	creds *Credentials,
	peer *net.UDPAddr,
	allocateGate <-chan time.Time,
	health *turnHealth,
) (*turnAllocation, turnTarget, error) {
	alloc, err := openTURNAllocationFunc(ctx, target, creds, peer, allocateGate)
	if err != nil {
		// Отмена ctx и ошибки авторизации — не признак мёртвого TURN-адреса.
		canMark := health != nil && ctx.Err() == nil && !isAuthError(err)
		if canMark {
			health.markFailed(target, err)
		}
		if canMark && target.Transport == turnTransportUDP && health.shouldFallbackToTCP(target) {
			alt := target
			alt.Transport = turnTransportTCP
			log.Printf("[TURN] %s по UDP не проходит, пробуем TCP", alt.Addr)
			altAlloc, altErr := openTURNAllocationFunc(ctx, alt, creds, peer, allocateGate)
			if altErr == nil {
				health.markOK(alt)
				return altAlloc, alt, nil
			}
			if ctx.Err() == nil && !isAuthError(altErr) {
				health.markFailed(alt, altErr)
			}
			log.Printf("[TURN] TCP тоже не прошёл: %v", altErr)
		}
		return nil, target, err
	}
	if health != nil {
		health.markOK(target)
	}
	return alloc, target, nil
}

// openTURNAllocation открывает сокет до TURN-сервера и получает relay.
// Возвращает ошибку с сохранёнными префиксами ("TURN клиент:", "TURN Listen:",
// "TURN Allocate:"), на которые опираются group.go и диагностика.
func openTURNAllocation(
	ctx context.Context,
	target turnTarget,
	creds *Credentials,
	peer *net.UDPAddr,
	allocateGate <-chan time.Time,
) (*turnAllocation, error) {
	turnConn, turnConnCloser, err := dialTURNConn(ctx, target)
	if err != nil {
		return nil, err
	}

	// RequestedAddressFamily
	var addrFamily turn.RequestedAddressFamily
	if peer.IP.To4() != nil {
		addrFamily = turn.RequestedAddressFamilyIPv4
	} else {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}

	// Pion's default stdnet.NewNet enumerates network interfaces through
	// NETLINK_ROUTE. Some Huawei/Honor ROMs deny that operation to apps.
	// The zero-value stdnet.Net provides everything this UDP client uses
	// without performing the unnecessary interface enumeration.
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         target.Addr,
		TURNServerAddr:         target.Addr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               creds.User,
		Password:               creds.Pass,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		_ = turnConnCloser.Close()
		return nil, fmt.Errorf("TURN клиент: %w", err)
	}
	if err = tc.Listen(); err != nil {
		tc.Close()
		_ = turnConnCloser.Close()
		return nil, fmt.Errorf("TURN Listen: %w", err)
	}

	// Глобальный rate-limit на сам момент TURN Allocate (не только на старт
	// горутины воркера, см. workerDelay в group.go) — не более одной новой
	// TURN-аллокации за тик по всей группе, независимо от того, сколько
	// воркеров сейчас готовы её сделать. Без этого стаггеринг старта не
	// спасает: на нестабильной сети (ретраи/задержки Allocate) несколько
	// воркеров всё равно накладываются друг на друга и вместе выжигают
	// VK-квоту (error 486) быстрее, чем должны. Тот же приём использует
	// free-turn-proxy (internal/proxy/udprelay/loop.go, общий 200ms-тикер).
	if allocateGate != nil {
		select {
		case <-allocateGate:
		case <-ctx.Done():
			tc.Close()
			_ = turnConnCloser.Close()
			return nil, ctx.Err()
		}
	}

	relay, err := tc.Allocate()
	if err != nil {
		tc.Close()
		_ = turnConnCloser.Close()
		return nil, fmt.Errorf("TURN Allocate: %w", err)
	}

	return &turnAllocation{relay: relay, closer: turnConnCloser, client: tc}, nil
}
