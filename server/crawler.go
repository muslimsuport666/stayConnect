package main

// Обход сети на стороне сервера. Раньше обходил только телефон: сервер знал о сети лишь
// постольку, поскольку его об этом просили. Теперь сервер сам ходит к узлам (телефонам)
// и обменивается с ними объектами в обе стороны: забирает новые и раздаёт свои.
// Так ПК-сервер и телефон — равноправные участники одной сети.

import (
	"bytes"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"sync"
	"time"
)

type Crawler struct {
	node     *P2PNode
	client   *http.Client
	interval time.Duration

	mu   sync.Mutex
	pull map[string]uint64      // с какого момента забирали у соседа
	push map[string]blockCursor // позиция в индексе объектов, раздаваемых соседу
	stop chan struct{}
}

type blockCursor struct {
	since    uint64
	afterID  [16]byte
	hasAfter bool
}

func NewCrawler(node *P2PNode, socks string, interval time.Duration) *Crawler {
	c := &Crawler{
		node: node, interval: interval,
		pull: map[string]uint64{}, push: map[string]blockCursor{},
		stop: make(chan struct{}),
	}
	c.client = &http.Client{Timeout: 60 * time.Second, Transport: &http.Transport{
		Proxy: func(req *http.Request) (*url.URL, error) {
			// Адреса оверлея доступны только через узел Yggdrasil.
			if socks != "" && isYggHost(req.URL.Hostname()) {
				return &url.URL{Scheme: "socks5", Host: socks}, nil
			}
			return nil, nil
		},
	}}
	return c
}

func (c *Crawler) Close() { close(c.stop) }

// Start — обход в фоне: сервер обходит известные узлы сети по кругу.
func (c *Crawler) Start() {
	go func() {
		for {
			c.crawl()
			select {
			case <-c.stop:
				return
			case <-time.After(c.interval):
			}
		}
	}()
}

func (c *Crawler) crawl() {
	for _, p := range c.node.Peers() {
		if p.Port == 0 || p.Ygg[0]&0xfe != 0x02 {
			continue
		}
		base := fmt.Sprintf("http://[%s]:%d", yggText(p.Ygg), p.Port)
		if err := c.crawlPeer(base); err != nil {
			log.Printf("обход узла %s: %v", base, err)
		}
	}
}

// yggText — адрес узла оверлея в виде текста (как в URL: 200:7fb3:...).
func yggText(a [16]byte) string {
	return net.IP(a[:]).String()
}

func (c *Crawler) crawlPeer(base string) error {
	// 1. Объявляем себя: сосед узнаёт о сервере и добавит его в свой список узлов.
	if rec := c.node.nodeRec(); len(rec) > 0 {
		if err := c.post(base+"/p2p/v1/announce", rec); err != nil {
			return err
		}
	}
	// 2. Забираем у соседа новое: сначала индекс, затем сами объекты.
	pullSince := c.cursor(c.pull, base)
	raw, err := c.get(fmt.Sprintf("%s/p2p/v1/index?since=%d", base, pullSince))
	if err != nil {
		return err
	}
	r := NewR(raw)
	n := r.UV()
	started := uint64(time.Now().UnixMilli())
	pullComplete := true
	for i := uint64(0); i < n && r.Err() == nil; i++ {
		var id [16]byte
		copy(id[:], r.Fixed(16))
		cid := r.Fixed(32)
		version := r.U64()
		if c.node.HasVersion(id, version) {
			continue
		}
		block, err := c.get(fmt.Sprintf("%s/p2p/v1/block/%x", base, cid))
		if err != nil {
			pullComplete = false
			log.Printf("обход: блок %x с %s не получен: %v", cid, base, err)
			continue
		}
		if err := c.node.StoreBlock(block); err != nil {
			pullComplete = false
			log.Printf("обход: объект не сохранён: %v", err)
		}
	}
	if r.Err() != nil {
		return r.Err()
	}
	if pullComplete {
		c.setCursor(c.pull, base, started-60_000)
	}
	// 3. Раздаём своё: сосед заберёт у нас то, чего у него нет.
	pushAt := c.pushCursor(base)
	refs := c.node.BlocksSince(pushAt.since, pushAt.afterID, pushAt.hasAfter, 500)
	sent := 0
	for _, ref := range refs {
		block := c.node.Block(ref.CID)
		if len(block) == 0 {
			log.Printf("обход: локальный блок %x отсутствует", ref.CID)
			break
		}
		if err := c.put(base+"/p2p/v1/block", block); err != nil {
			log.Printf("обход: объект не раздан: %v", err)
			break
		}
		sent++
	}
	nextPushAt := pushAt
	if sent > 0 {
		lastSent := refs[sent-1]
		nextPushAt = blockCursor{since: lastSent.StoredAt, afterID: lastSent.ID, hasAfter: true}
	}
	if sent == len(refs) && len(refs) < 500 {
		nextPushAt = blockCursor{since: started}
	}
	c.setPushCursor(base, nextPushAt)
	return nil
}

func (c *Crawler) cursor(m map[string]uint64, base string) uint64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return m[base]
}

func (c *Crawler) setCursor(m map[string]uint64, base string, v uint64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	m[base] = v
}

func (c *Crawler) pushCursor(base string) blockCursor {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.push[base]
}

func (c *Crawler) setPushCursor(base string, cursor blockCursor) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.push[base] = cursor
}

func (c *Crawler) get(u string) ([]byte, error) {
	resp, err := c.client.Get(u)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("%s: HTTP %d", u, resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64<<20))
}

func (c *Crawler) post(u string, body []byte) error {
	resp, err := c.client.Post(u, "application/octet-stream", bytes.NewReader(body))
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
	if resp.StatusCode >= 300 {
		return fmt.Errorf("%s: HTTP %d", u, resp.StatusCode)
	}
	return nil
}

func (c *Crawler) put(u string, body []byte) error {
	req, err := http.NewRequest(http.MethodPut, u, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/octet-stream")
	resp, err := c.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
	if resp.StatusCode >= 300 {
		return fmt.Errorf("%s: HTTP %d", u, resp.StatusCode)
	}
	return nil
}
