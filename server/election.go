package main

// Пульс нотариуса: сервер участвует в выборах наравне с телефонами.
// Формат тот же, что у Rust-ядра: "SCHB2" ‖ K32 key ‖ u64 ts ‖ u64 term ‖ S64 sig.
//
// Смысл: телефон, увидевший живой сервер, не забирает роль нотариуса себе без нужды.
// Иначе подписи расходятся и журнал сети распадается на две цепочки.

import (
	"bytes"
	"crypto/ed25519"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"
)

// heartbeatMessage — что подписывает узел: "SCHB2" ‖ K32 key ‖ u64 ts ‖ u64 term.
func heartbeatMessage(key [32]byte, ts, term uint64) []byte {
	w := &W{}
	w.Fixed([]byte("SCHB2"))
	w.Fixed(key[:])
	w.U64(ts)
	w.U64(term)
	return w.Out()
}

// parseHeartbeat — разбор чужого пульса: подпись, свежесть (±60 с) и номер срока.
func parseHeartbeat(raw []byte, now time.Time) ([32]byte, uint64, bool) {
	var key [32]byte
	r := NewR(raw)
	if string(r.Fixed(4)) != "SCHB2" {
		return key, 0, false
	}
	copy(key[:], r.Fixed(32))
	ts := r.U64()
	term := r.U64()
	signed := r.Pos()
	sig := r.Fixed(64)
	if r.Done() != nil {
		return key, 0, false
	}
	if d := now.Sub(time.UnixMilli(int64(ts))); d > time.Minute || d < -time.Minute {
		return key, 0, false
	}
	if !ed25519.Verify(key[:], raw[:signed], sig) {
		return key, 0, false
	}
	return key, term, true
}

// Pulser рассылает пульс соседям сети.
type Pulser struct {
	node     *P2PNode
	priv     ed25519.PrivateKey
	pub      [32]byte
	client   *http.Client
	interval time.Duration
	stop     chan struct{}

	mu   sync.Mutex
	term uint64
}

func NewPulser(node *P2PNode, priv ed25519.PrivateKey, socks string, interval time.Duration) *Pulser {
	p := &Pulser{node: node, priv: priv, interval: interval, stop: make(chan struct{})}
	copy(p.pub[:], priv.Public().(ed25519.PublicKey))
	p.client = &http.Client{Timeout: 20 * time.Second, Transport: &http.Transport{
		Proxy: func(req *http.Request) (*url.URL, error) {
			if socks != "" && isYggHost(req.URL.Hostname()) {
				return &url.URL{Scheme: "socks5", Host: socks}, nil
			}
			return nil, nil
		},
	}}
	return p
}

func (p *Pulser) Close() { close(p.stop) }

// Start — пульс в фоне: каждые несколько секунд соседям уходит подпись «я жив».
func (p *Pulser) Start() {
	go func() {
		for {
			p.beat()
			select {
			case <-p.stop:
				return
			case <-time.After(p.interval):
			}
		}
	}()
}

func (p *Pulser) beat() {
	msg := heartbeatMessage(p.pub, uint64(time.Now().UnixMilli()), p.currentTerm())
	sig := ed25519.Sign(p.priv, msg)
	out := append(append([]byte(nil), msg...), sig...)
	for _, peer := range p.node.Peers() {
		if peer.Port == 0 || peer.Ygg[0]&0xfe != 0x02 {
			continue
		}
		base := fmt.Sprintf("http://[%s]:%d", yggText(peer.Ygg), peer.Port)
		resp, err := p.client.Post(base+"/p2p/v1/hb", "application/octet-stream", bytes.NewReader(out))
		if err != nil {
			continue
		}
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
		resp.Body.Close()
	}
}

// currentTerm — срок, который сервер считает действующим: его поднимает чужой пульс.
func (p *Pulser) currentTerm() uint64 {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.term
}

// noteTerm — учёт чужого пульса: узел с большим сроком ведёт журнал.
func (p *Pulser) noteTerm(term uint64) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if term > p.term {
		p.term = term
	}
}
