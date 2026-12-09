package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/hashicorp/go-hclog"
	"github.com/hashicorp/raft"
	raftboltdb "github.com/hashicorp/raft-boltdb/v2"
	bolt "go.etcd.io/bbolt"
)

// ClusterMember — строка файла кластера: «id http://[адрес]:8080 [адрес]:8081».
type ClusterMember struct {
	ID   string
	HTTP string
	Raft string
}

func loadClusterFile(path string) ([]ClusterMember, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var out []ClusterMember
	seen := map[string]bool{}
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		parts := strings.Fields(line)
		if len(parts) != 3 {
			return nil, fmt.Errorf("cluster file: want «id http-url raft-addr», got %q", line)
		}
		if seen[parts[0]] {
			return nil, fmt.Errorf("cluster file: duplicate id %q", parts[0])
		}
		seen[parts[0]] = true
		out = append(out, ClusterMember{ID: parts[0], HTTP: strings.TrimRight(parts[1], "/"), Raft: parts[2]})
	}
	if len(out) == 0 {
		return nil, errors.New("cluster file is empty")
	}
	return out, sc.Err()
}

// --- FSM: журнал нотариуса как конечный автомат Raft ---

type notaryFSM struct{ n *Notary }

type applyResult struct {
	entry []byte
	err   error
}

func (f *notaryFSM) Apply(l *raft.Log) interface{} {
	e, err := f.n.Apply(l.Index, l.Data)
	return applyResult{e, err}
}

func (f *notaryFSM) Snapshot() (raft.FSMSnapshot, error) {
	data, err := f.n.dumpState()
	return &notarySnapshot{data}, err
}

func (f *notaryFSM) Restore(rc io.ReadCloser) error {
	defer rc.Close()
	data, err := io.ReadAll(rc)
	if err != nil {
		return err
	}
	return f.n.loadState(data)
}

type notarySnapshot struct{ data []byte }

func (s *notarySnapshot) Persist(sink raft.SnapshotSink) error {
	if _, err := sink.Write(s.data); err != nil {
		sink.Cancel()
		return err
	}
	return sink.Close()
}

func (s *notarySnapshot) Release() {}

var notaryBuckets = [][]byte{bLedger, bAccounts, bDevices, bMarket, bPurchases, bPurchaseIdx, bNonces, bNotaryMeta, bAdmins}

func (n *Notary) dumpState() ([]byte, error) {
	w := &W{}
	w.Fixed([]byte("SCSNAP1"))
	err := n.db.View(func(tx *bolt.Tx) error {
		for _, name := range notaryBuckets {
			w.Bytes(name)
			b := tx.Bucket(name)
			seq := b.Sequence()
			w.U64(seq)
			if err := b.ForEach(func(k, v []byte) error {
				w.U8(1)
				w.Bytes(k)
				w.Bytes(v)
				return nil
			}); err != nil {
				return err
			}
			w.U8(0)
		}
		return nil
	})
	return w.Out(), err
}

func (n *Notary) loadState(data []byte) error {
	r := NewR(data)
	r.Magic("SCSNAP1")
	return n.db.Update(func(tx *bolt.Tx) error {
		// Снимок старой версии может не содержать новых корзин (bAdmins): читаем, пока есть данные.
		for _, name := range notaryBuckets {
			if tx.Bucket(name) != nil {
				if err := tx.DeleteBucket(name); err != nil {
					return err
				}
			}
			if _, err := tx.CreateBucket(name); err != nil {
				return err
			}
		}
		for r.Rest() > 0 {
			name := r.Bytes(64)
			if err := r.Err(); err != nil {
				return err
			}
			if tx.Bucket(name) != nil {
				if err := tx.DeleteBucket(name); err != nil {
					return err
				}
			}
			b, err := tx.CreateBucket(name)
			if err != nil {
				return err
			}
			seq := r.U64()
			for r.U8() == 1 {
				k, v := r.Bytes(1<<20), r.Bytes(1<<24)
				if err := r.Err(); err != nil {
					return err
				}
				if err := b.Put(k, v); err != nil {
					return err
				}
			}
			if err := b.SetSequence(seq); err != nil {
				return err
			}
		}
		return r.Done()
	})
}

// --- Транспорт Raft поверх Yggdrasil ---

type advAddr string

func (a advAddr) Network() string { return "tcp" }
func (a advAddr) String() string  { return string(a) }

// yggStream: входящие — на локальном порту (tcp_node пробрасывает оверлейный порт),
// исходящие — через SOCKS5 своего tcp_node к адресам 200::/7.
type yggStream struct {
	ln    net.Listener
	adv   advAddr
	socks string
}

func (s *yggStream) Accept() (net.Conn, error) { return s.ln.Accept() }
func (s *yggStream) Close() error              { return s.ln.Close() }
func (s *yggStream) Addr() net.Addr            { return s.adv }
func (s *yggStream) Dial(addr raft.ServerAddress, timeout time.Duration) (net.Conn, error) {
	return dialMaybeYgg(s.socks, string(addr), timeout)
}

func isYggHost(host string) bool {
	ip := net.ParseIP(strings.Trim(host, "[]"))
	return ip != nil && ip.To4() == nil && ip[0]&0xfe == 0x02
}

func dialMaybeYgg(socks, addr string, timeout time.Duration) (net.Conn, error) {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	if socks == "" || !isYggHost(host) {
		return net.DialTimeout("tcp", addr, timeout)
	}
	return socksDial(socks, addr, timeout)
}

// socksDial — SOCKS5 CONNECT без аутентификации (как в tcp_node --socks).
func socksDial(proxy, target string, timeout time.Duration) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	ip := net.ParseIP(host).To16()
	var port uint16
	fmt.Sscanf(portStr, "%d", &port)
	c, err := net.DialTimeout("tcp", proxy, timeout)
	if err != nil {
		return nil, err
	}
	c.SetDeadline(time.Now().Add(timeout))
	fail := func(e error) (net.Conn, error) { c.Close(); return nil, e }
	if _, err := c.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	hello := make([]byte, 2)
	if _, err := io.ReadFull(c, hello); err != nil || hello[0] != 5 || hello[1] != 0 {
		return fail(errors.New("socks: handshake refused"))
	}
	req := append([]byte{5, 1, 0, 4}, ip...)
	req = binary.BigEndian.AppendUint16(req, port)
	if _, err := c.Write(req); err != nil {
		return fail(err)
	}
	rep := make([]byte, 4)
	if _, err := io.ReadFull(c, rep); err != nil {
		return fail(err)
	}
	if rep[1] != 0 {
		return fail(fmt.Errorf("socks: connect to %s failed (code %d)", target, rep[1]))
	}
	skip := map[byte]int{1: 4 + 2, 4: 16 + 2}[rep[3]]
	if skip == 0 {
		return fail(errors.New("socks: unexpected address type"))
	}
	if _, err := io.ReadFull(c, make([]byte, skip)); err != nil {
		return fail(err)
	}
	c.SetDeadline(time.Time{})
	return c, nil
}

// --- Кластер ---

type ClusterConfig struct {
	NodeID    string
	File      string
	DataDir   string
	RaftBind  string // локальный адрес приёма Raft, например 127.0.0.1:8081
	Socks     string // SOCKS5 своего tcp_node для исходящих
	Transport raft.Transport
	Fast      bool // короткие таймауты (тесты)
	Join      bool // узел присоединяется к существующей сети и не создаёт свой кластер
}

type Cluster struct {
	n       *Notary
	p2p     *P2PNode
	cfg     ClusterConfig
	raft    *raft.Raft
	httpc   *http.Client
	mu      sync.Mutex
	members []ClusterMember
	since   map[string]uint64
	stop    chan struct{}
}

func StartCluster(n *Notary, p2p *P2PNode, cfg ClusterConfig) (*Cluster, error) {
	members, err := loadClusterFile(cfg.File)
	if err != nil {
		return nil, err
	}
	var self *ClusterMember
	for i := range members {
		if members[i].ID == cfg.NodeID {
			self = &members[i]
		}
	}
	if self == nil {
		return nil, fmt.Errorf("SC_NODE_ID %q is not in %s", cfg.NodeID, cfg.File)
	}
	if err := os.MkdirAll(cfg.DataDir, 0o700); err != nil {
		return nil, err
	}
	store, err := raftboltdb.New(raftboltdb.Options{Path: filepath.Join(cfg.DataDir, "raft.db")})
	if err != nil {
		return nil, err
	}
	snaps, err := raft.NewFileSnapshotStore(cfg.DataDir, 3, io.Discard)
	if err != nil {
		return nil, err
	}
	transport := cfg.Transport
	if transport == nil {
		ln, err := net.Listen("tcp", cfg.RaftBind)
		if err != nil {
			return nil, fmt.Errorf("raft listen %s: %w", cfg.RaftBind, err)
		}
		transport = raft.NewNetworkTransport(&yggStream{ln: ln, adv: advAddr(self.Raft), socks: cfg.Socks}, 3, 15*time.Second, io.Discard)
	}
	rc := raft.DefaultConfig()
	rc.LocalID = raft.ServerID(cfg.NodeID)
	rc.Logger = hclog.New(&hclog.LoggerOptions{Name: "raft", Level: hclog.LevelFromString(env("SC_RAFT_LOG", "warn"))})
	if cfg.Fast {
		rc.HeartbeatTimeout, rc.ElectionTimeout, rc.LeaderLeaseTimeout = 150*time.Millisecond, 150*time.Millisecond, 100*time.Millisecond
		rc.CommitTimeout = 10 * time.Millisecond
	} else {
		// Yggdrasil добавляет задержку: таймауты с запасом.
		rc.HeartbeatTimeout, rc.ElectionTimeout, rc.LeaderLeaseTimeout = 3*time.Second, 3*time.Second, 2*time.Second
	}
	n.applyKey = []byte("raftApplied")
	hasState, err := raft.HasExistingState(store, store, snaps)
	if err != nil {
		return nil, err
	}
	preexisting := n.lastLedgerSeq() > 0
	r, err := raft.NewRaft(rc, &notaryFSM{n}, store, store, snaps, transport)
	if err != nil {
		return nil, err
	}
	c := &Cluster{n: n, p2p: p2p, cfg: cfg, raft: r, members: members, since: map[string]uint64{}, stop: make(chan struct{})}
	c.httpc = &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{
		DialContext: nil,
		Proxy: func(req *http.Request) (*url.URL, error) {
			if cfg.Socks != "" && isYggHost(req.URL.Hostname()) {
				return &url.URL{Scheme: "socks5", Host: cfg.Socks}, nil
			}
			return nil, nil
		},
	}}
	// Кластер создаёт только первый сервер из файла; остальных добавляет лидер.
	// Узел, который присоединяется к существующей сети (SC_JOIN), кластер не создаёт никогда.
	if !hasState && !cfg.Join && members[0].ID == cfg.NodeID {
		if err := r.BootstrapCluster(raft.Configuration{Servers: []raft.Server{{ID: rc.LocalID, Address: raft.ServerAddress(self.Raft)}}}).Error(); err != nil {
			return nil, err
		}
		if preexisting {
			go c.snapshotExistingState()
		}
	}
	n.cluster = c
	n.urls = c.urls
	go c.reconcileLoop()
	if p2p != nil {
		go c.blockSyncLoop()
	}
	return c, nil
}

func (n *Notary) lastLedgerSeq() uint64 {
	var s uint64
	n.db.View(func(tx *bolt.Tx) error { s = tx.Bucket(bLedger).Sequence(); return nil })
	return s
}

// snapshotExistingState: журнал, накопленный до кластера, попадает к новым серверам снимком.
func (c *Cluster) snapshotExistingState() {
	for i := 0; i < 100 && c.raft.State() != raft.Leader; i++ {
		time.Sleep(100 * time.Millisecond)
	}
	cfg := c.raft.ReloadableConfig()
	saved := cfg.TrailingLogs
	cfg.TrailingLogs = 0
	if err := c.raft.ReloadConfig(cfg); err == nil {
		if err := c.raft.Snapshot().Error(); err != nil {
			log.Printf("cluster: initial snapshot: %v", err)
		}
		cfg.TrailingLogs = saved
		c.raft.ReloadConfig(cfg)
	}
}

func (c *Cluster) Close() {
	close(c.stop)
	c.raft.Shutdown().Error()
}

func (c *Cluster) urls() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := make([]string, 0, len(c.members))
	for _, m := range c.members {
		out = append(out, m.HTTP)
	}
	return out
}

func (c *Cluster) memberByRaft(addr string) *ClusterMember {
	c.mu.Lock()
	defer c.mu.Unlock()
	for i := range c.members {
		if c.members[i].Raft == addr {
			m := c.members[i]
			return &m
		}
	}
	return nil
}

// Submit: лидер проверяет заявку и записывает в журнал Raft; остальные пересылают лидеру.
func (c *Cluster) Submit(req []byte) ([]byte, error) { return c.submit(req, false) }

func (c *Cluster) submit(req []byte, forwarded bool) ([]byte, error) {
	if c.raft.State() != raft.Leader {
		if forwarded {
			return nil, reject(503, "leader changed, retry")
		}
		return c.forward(req)
	}
	cmd, err := c.n.Prepare(req, time.Now())
	if err != nil {
		return nil, err
	}
	f := c.raft.Apply(cmd, 20*time.Second)
	if err := f.Error(); err != nil {
		if errors.Is(err, raft.ErrNotLeader) || errors.Is(err, raft.ErrLeadershipLost) {
			return c.forward(req)
		}
		return nil, reject(503, "cluster: "+err.Error())
	}
	res := f.Response().(applyResult)
	return res.entry, res.err
}

func (c *Cluster) forward(req []byte) ([]byte, error) {
	addr, _ := c.raft.LeaderWithID()
	if addr == "" {
		return nil, reject(503, "no notary leader right now (cluster has no majority)")
	}
	m := c.memberByRaft(string(addr))
	if m == nil {
		return nil, reject(503, "leader is not in the cluster file")
	}
	hreq, _ := http.NewRequest(http.MethodPost, m.HTTP+"/n/v1/tx", bytes.NewReader(req))
	hreq.Header.Set("X-SC-Forwarded", "1")
	resp, err := c.httpc.Do(hreq)
	if err != nil {
		return nil, reject(503, "cannot reach leader: "+err.Error())
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return nil, reject(resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return body, nil
}

// reconcileLoop: файл кластера перечитывается; лидер добавляет новых и убирает исчезнувших.
func (c *Cluster) reconcileLoop() {
	t := time.NewTicker(10 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-c.stop:
			return
		case <-t.C:
		}
		// Список нотариусов ведут администраторы в журнале; файл — только пока списка нет.
		if nodes := c.n.NotaryNodes(); len(nodes) > 0 {
			var members []ClusterMember
			for _, nn := range nodes {
				members = append(members, ClusterMember{ID: nn.ID, HTTP: strings.TrimRight(nn.HTTP, "/"), Raft: nn.Raft})
			}
			c.mu.Lock()
			c.members = members
			c.mu.Unlock()
		} else if members, err := loadClusterFile(c.cfg.File); err == nil {
			c.mu.Lock()
			c.members = members
			c.mu.Unlock()
		} else {
			log.Printf("cluster file: %v", err)
			continue
		}
		c.Reconcile()
	}
}

func (c *Cluster) Reconcile() {
	if c.raft.State() != raft.Leader {
		return
	}
	cf := c.raft.GetConfiguration()
	if cf.Error() != nil {
		return
	}
	have := map[raft.ServerID]raft.ServerAddress{}
	for _, s := range cf.Configuration().Servers {
		have[s.ID] = s.Address
	}
	want := map[raft.ServerID]bool{}
	for _, m := range c.urlsMembers() {
		id := raft.ServerID(m.ID)
		want[id] = true
		if addr, ok := have[id]; !ok || string(addr) != m.Raft {
			if err := c.raft.AddVoter(id, raft.ServerAddress(m.Raft), 0, 20*time.Second).Error(); err != nil {
				log.Printf("cluster: add %s: %v", m.ID, err)
			} else {
				log.Printf("cluster: %s добавлен", m.ID)
			}
		}
	}
	for id := range have {
		if !want[id] && string(id) != c.cfg.NodeID {
			if err := c.raft.RemoveServer(id, 0, 20*time.Second).Error(); err == nil {
				log.Printf("cluster: %s удалён", id)
			}
		}
	}
}

func (c *Cluster) urlsMembers() []ClusterMember {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]ClusterMember(nil), c.members...)
}

// blockSyncLoop: серверы обмениваются узлами сети и блоками записей, чтобы каталог не зависел от одного сервера.
func (c *Cluster) blockSyncLoop() {
	t := time.NewTicker(2 * time.Minute)
	defer t.Stop()
	for {
		for _, m := range c.urlsMembers() {
			if m.ID != c.cfg.NodeID {
				if err := c.SyncFrom(m); err != nil {
					log.Printf("cluster sync from %s: %v", m.ID, err)
				}
			}
		}
		select {
		case <-c.stop:
			return
		case <-t.C:
		}
	}
}

func (c *Cluster) get(u string) ([]byte, error) {
	resp, err := c.httpc.Get(u)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("%s: HTTP %d", u, resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64<<20))
}

func (c *Cluster) SyncFrom(m ClusterMember) error {
	if raw, err := c.get(m.HTTP + "/p2p/v1/peers"); err == nil {
		r := NewR(raw)
		for i, n := uint64(0), r.UV(); i < n && r.Err() == nil; i++ {
			c.p2p.StorePeer(r.Bytes(512))
		}
	}
	c.mu.Lock()
	since := c.since[m.ID]
	c.mu.Unlock()
	started := uint64(time.Now().UnixMilli())
	raw, err := c.get(fmt.Sprintf("%s/p2p/v1/index?since=%d", m.HTTP, since))
	if err != nil {
		return err
	}
	r := NewR(raw)
	n := r.UV()
	for i := uint64(0); i < n && r.Err() == nil; i++ {
		var id [16]byte
		copy(id[:], r.Fixed(16))
		cid := r.Fixed(32)
		version := r.U64()
		if c.p2p.HasVersion(id, version) {
			continue
		}
		if block, err := c.get(fmt.Sprintf("%s/p2p/v1/block/%x", m.HTTP, cid)); err == nil {
			c.p2p.StoreBlock(block)
		}
	}
	if r.Err() == nil {
		c.mu.Lock()
		c.since[m.ID] = started - 60_000
		c.mu.Unlock()
	}
	return r.Err()
}
