// stayConnect server: хранит зашифрованные подписанные записи о Wi-Fi сетях,
// выдаёт доступ по ключам владельца и проксирует распознавание фото в OpenRouter.
//
// Сервер никогда не видит пароли из записей: они зашифрованы на телефоне.
// Исключение — /v1/extract: фото проходит через сервер в OpenRouter и не сохраняется.
package main

import (
	"context"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"time"
)

func env(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func envInt(key string, def int) int {
	if v, err := strconv.Atoi(os.Getenv(key)); err == nil {
		return v
	}
	return def
}

func main() {
	st, err := openStore(env("SC_DB", "stayconnect.db"))
	if err != nil {
		log.Fatalf("open db: %v", err)
	}
	defer st.Close()

	var models []string
	for _, m := range strings.Split(env("SC_OCR_MODELS", "google/gemini-3.1-flash-lite,qwen/qwen3-vl-30b-a3b-instruct"), ",") {
		if m = strings.TrimSpace(m); m != "" {
			models = append(models, m)
		}
	}
	ex := newExtractor(os.Getenv("OPENROUTER_API_KEY"), os.Getenv("SC_OCR_BASE_URL"), models,
		envInt("SC_EXTRACT_DAILY", 3000), envInt("SC_EXTRACT_GLOBAL_DAILY", 20000))
	if ex.apiKey == "" && ex.isOpenRouter() {
		log.Print("OPENROUTER_API_KEY не задан — распознавание фото отключено")
	} else {
		log.Printf("OCR через %s, модели: %v", ex.baseURL, ex.models)
	}

	s := newServer(st, ex, os.Getenv("SC_REGISTRATION_TOKEN"))

	// Ключ узла — свой у каждого сервера; ключ нотариуса — общий для всего кластера.
	keyPath := env("SC_KEY", "stayconnect-server.key")
	id, err := loadIdentity(keyPath)
	if err != nil {
		log.Fatalf("server key: %v", err)
	}
	// Новый узел-нотариус: ключ журнала выдаёт уже работающий нотариус, если администраторы внесли узел в список.
	if join := os.Getenv("SC_JOIN"); join != "" {
		if err := fetchNotaryKey(join, id, env("SC_NOTARY_KEY", keyPath), os.Getenv("SC_SOCKS")); err != nil {
			log.Fatalf("SC_JOIN: %v", err)
		}
	}
	notaryID, err := loadIdentity(env("SC_NOTARY_KEY", keyPath))
	if err != nil {
		log.Fatalf("notary key: %v", err)
	}
	att, err := NewAttestor(env("SC_APP_PACKAGE", "com.stayconnect.app"), os.Getenv("SC_APP_CERT_SHA256"), os.Getenv("SC_ALLOW_SELF_SIGNED") == "1")
	if err != nil {
		log.Fatal(err)
	}
	att.RequireLockedBoot = os.Getenv("SC_REQUIRE_LOCKED_BOOT") == "1"
	attestation := env("SC_ATTESTATION", "off") != "off"
	if attestation {
		go att.RefreshRevocations(context.Background())
		if att.CertDigest == nil {
			log.Print("SC_APP_CERT_SHA256 не задан — подпись приложения при аттестации не проверяется")
		}
	} else {
		log.Print("SC_ATTESTATION=off — регистрация привязана к ANDROID_ID без аппаратной аттестации")
	}
	notary, err := NewNotary(st.db, notaryID, NotaryConfig{
		Starter:          uint32(envInt("SC_STARTER", 10)),
		PublishReward:    uint32(envInt("SC_PUBLISH_REWARD", 10)),
		ConfirmReward:    uint32(envInt("SC_CONFIRM_REWARD", 2)),
		MaxPrice:         uint32(envInt("SC_MAX_PRICE", 20)),
		TicketTTL:        time.Hour,
		RefundWindow:     24 * time.Hour,
		RefundLimit:      3,
		TicketsPerDay:    envInt("SC_TICKETS_PER_DAY", 20),
		AccessPerDay:     envInt("SC_NEARBY_PER_DAY", 100),
		UseReward:        uint32(envInt("SC_USE_REWARD", 10)),
		UseRewardsPerDay: envInt("SC_USE_REWARDS_PER_DAY", 100),
		MemberPrice:      uint32(envInt("SC_MEMBER_PRICE", 100)),
		OpenPasswords:    os.Getenv("SC_OPEN_PASSWORDS") == "1",
		ReportsToStale:   envInt("SC_REPORTS_TO_STALE", 2),
		FixedPrice:       uint32(envInt("SC_FIXED_PRICE", 10)),
		OcrReward:        uint32(envInt("SC_OCR_REWARD", 1)),
		OcrRewardsPerDay: envInt("SC_OCR_REWARDS_PER_DAY", 50),
		Attestation:      attestation,
	}, att)
	if err != nil {
		log.Fatalf("notary: %v", err)
	}
	if notary.admins, err = ParseAdminKeys(os.Getenv("SC_ADMIN_KEYS")); err != nil {
		log.Fatal(err)
	}
	log.Printf("администраторов: %d", len(notary.admins))
	s.notary = notary
	var ygg [16]byte
	if a := os.Getenv("SC_YGG_ADDR"); a != "" {
		ip, err := netip.ParseAddr(a)
		if err != nil || !ip.Is6() {
			log.Fatalf("SC_YGG_ADDR: %q is not an IPv6 address", a)
		}
		ygg = ip.As16()
	} else {
		log.Print("SC_YGG_ADDR не задан — сервер работает нотариусом, но не объявляет себя узлом сети")
	}
	addr := env("SC_ADDR", ":8080")
	_, portStr, _ := net.SplitHostPort(addr)
	node, err := NewP2PNode(st.db, id, ygg, uint16(envInt("SC_PUBLIC_PORT", atoiOr(portStr, 8080))), notary.Pub(), envInt("SC_MAX_BLOCKS", 1000000))
	if err != nil {
		log.Fatalf("p2p: %v", err)
	}
	node.allow = func(k [32]byte) bool {
		return notary.IsActive(k) || notary.isNotaryNode(k) || k == [32]byte(notary.Pub())
	}
	if os.Getenv("SC_YGG_ADDR") != "" {
		y := os.Getenv("SC_YGG_ADDR")
		notary.self = NodeSelf{ID: env("SC_NODE_ID", "srv1"), HTTP: env("SC_PUBLIC_URL", "http://["+y+"]:8080"),
			Raft: env("SC_RAFT_ADVERTISE", "["+y+"]:8081"), Sign: hexKey(id.SignPub()), Box: hexKey(id.BoxPub())}
	}
	s.extra = append(s.extra, notary.register, node.register, s.registerAdmin)
	s.p2p = node
	go migrateLibrary(st.db, notary, node, notaryID) // подпись ключом нотариуса: его знает каждый узел
	log.Printf("notary key: %x", notary.Pub())
	log.Printf("node key:   %x", id.SignPub())

	// Пульс нотариуса: сервер виден телефонам как живой узел — телефон не забирает роль
	// нотариуса себе без нужды, иначе журнал сети распался бы на две цепочки.
	if os.Getenv("SC_PULSE") != "0" && os.Getenv("SC_YGG_ADDR") != "" {
		pulser := NewPulser(node, id.Sign, os.Getenv("SC_SOCKS"), 3*time.Second)
		defer pulser.Close()
		pulser.Start()
		node.onHeartbeat = func(key [32]byte, term uint64) { pulser.noteTerm(term) }
	}
	// Обход сети на стороне сервера: сервер сам ходит к узлам (телефонам) и обменивается с ними
	// объектами в обе стороны — раньше обходил только телефон.
	if os.Getenv("SC_CRAWL") != "0" {
		crawler := NewCrawler(node, os.Getenv("SC_SOCKS"), time.Duration(envInt("SC_CRAWL_INTERVAL_MIN", 5))*time.Minute)
		defer crawler.Close()
		crawler.Start()
		log.Printf("обход сети: каждые %d мин", envInt("SC_CRAWL_INTERVAL_MIN", 5))
	}
	if file := os.Getenv("SC_CLUSTER_FILE"); file != "" {
		cl, err := StartCluster(notary, node, ClusterConfig{
			NodeID:   env("SC_NODE_ID", "srv1"),
			File:     file,
			DataDir:  env("SC_RAFT_DIR", "raft"),
			RaftBind: env("SC_RAFT_BIND", "127.0.0.1:8081"),
			Socks:    os.Getenv("SC_SOCKS"),
			Join:     os.Getenv("SC_JOIN") != "",
		})
		if err != nil {
			log.Fatalf("cluster: %v", err)
		}
		defer cl.Close()
		log.Printf("кластер нотариусов: узел %s, файл %s", env("SC_NODE_ID", "srv1"), file)
	}
	if s.regToken == "" {
		log.Print("SC_REGISTRATION_TOKEN не задан — регистрация открыта для всех")
	}

	srv := &http.Server{
		Addr:              addr,
		Handler:           s.routes(),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       60 * time.Second,
		WriteTimeout:      150 * time.Second,
	}
	log.Printf("stayConnect server on %s, OCR models: %v", addr, models)
	if cert := os.Getenv("SC_TLS_CERT"); cert != "" {
		log.Fatal(srv.ListenAndServeTLS(cert, os.Getenv("SC_TLS_KEY")))
	}
	log.Fatal(srv.ListenAndServe())
}

func atoiOr(s string, def int) int {
	if v, err := strconv.Atoi(s); err == nil {
		return v
	}
	return def
}
