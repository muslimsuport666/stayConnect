package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"testing"

	bolt "go.etcd.io/bbolt"
)

func useBody(seq uint64) []byte {
	w := &W{}
	w.U64(seq)
	w.Bytes(nonce())
	return w.Out()
}

func TestNearbyAccessIsFreeAndUseRewardsAuthor(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.AccessPerDay, n.cfg.UseReward, n.cfg.UseRewardsPerDay = 2, 3, 1
	pub, user, other := newActor("pub"), newActor("user"), newActor("other")
	for _, a := range []*actor{pub, user, other} {
		register(t, n, a)
	}
	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(5)
	pb.Bytes(nonce())
	mustSubmit(t, n, pub.tx(TxPublish, pb.Out()))

	// Доступ бесплатный даже к неподтверждённой записи; свою запись так не открыть.
	if _, err := n.Submit(pub.tx(TxNearby, accessBody(rid, pub.boxPub(), pub.pub))); err == nil {
		t.Fatal("own record via nearby access")
	}
	acc := mustSubmit(t, n, user.tx(TxNearby, accessBody(rid, user.boxPub(), pub.pub)))
	if len(acc.Transfers) != 0 {
		t.Fatal("nearby access is not free")
	}
	// Использование: автору новые баллы, один раз на доступ, только тому, кто получил доступ.
	if _, err := n.Submit(other.tx(TxUse, useBody(acc.Seq))); err == nil {
		t.Fatal("foreign access used")
	}
	use := mustSubmit(t, n, user.tx(TxUse, useBody(acc.Seq)))
	if len(use.Transfers) != 1 || use.Transfers[0].To != pub.pub || use.Transfers[0].Amount != 3 || !isZero(use.Transfers[0].From[:]) {
		t.Fatalf("reward: %+v", use.Transfers)
	}
	if _, err := n.Submit(user.tx(TxUse, useBody(acc.Seq))); err == nil {
		t.Fatal("same access rewarded twice")
	}
	// Предел начислений автору в сутки: использование засчитано, но без баллов.
	acc2 := mustSubmit(t, n, user.tx(TxNearby, accessBody(rid, user.boxPub(), pub.pub)))
	if u := mustSubmit(t, n, user.tx(TxUse, useBody(acc2.Seq))); len(u.Transfers) != 0 {
		t.Fatal("daily reward limit ignored")
	}
	// Предел бесплатных доступов в сутки.
	if _, err := n.Submit(user.tx(TxNearby, accessBody(rid, user.boxPub(), pub.pub))); err == nil {
		t.Fatal("daily access limit ignored")
	}
	// Вернуть «цену» бесплатного доступа нельзя.
	rf := &W{}
	rf.U64(acc.Seq)
	rf.Bytes(nonce())
	if _, err := n.Submit(user.tx(TxRefund, rf.Out())); err == nil {
		t.Fatal("refund of free access")
	}
	if b := balances(t, n); b[pub.pub] != 13 || b[user.pub] != 10 {
		t.Fatalf("balances: pub %d user %d", b[pub.pub], b[user.pub])
	}
}

func TestUseRewardFollowsReplacedKey(t *testing.T) {
	n, _, _ := testNotary(t)
	pub, user := newActor("pub-phone"), newActor("user")
	register(t, n, pub)
	register(t, n, user)
	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(5)
	pb.Bytes(nonce())
	mustSubmit(t, n, pub.tx(TxPublish, pb.Out()))
	acc := mustSubmit(t, n, user.tx(TxNearby, accessBody(rid, user.boxPub(), pub.pub)))
	// Автор переустановил приложение: новый ключ на том же телефоне.
	fresh := newActor("pub-phone")
	register(t, n, fresh)
	use := mustSubmit(t, n, user.tx(TxUse, useBody(acc.Seq)))
	if len(use.Transfers) != 1 || use.Transfers[0].To != fresh.pub {
		t.Fatalf("reward did not follow the new key: %+v", use.Transfers)
	}
}

func memberSetBody(target [32]byte, on bool) []byte {
	w := &W{}
	w.Fixed(target[:])
	if on {
		w.U8(1)
	} else {
		w.U8(0)
	}
	w.Bytes(nonce())
	return w.Out()
}

func TestMembershipBuyBurnsAndAdminGrants(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.MemberPrice = 8
	root, rich, poor := newActor("r"), newActor("rich"), newActor("poor")
	n.admins = map[[32]byte]bool{root.pub: true}
	for _, a := range []*actor{root, rich, poor} {
		register(t, n, a)
	}
	buy := func(a *actor) ([]byte, error) {
		w := &W{}
		w.Bytes(nonce())
		return n.Submit(a.tx(TxMemberBuy, w.Out()))
	}
	raw, err := buy(rich)
	if err != nil {
		t.Fatal(err)
	}
	e, _ := ParseEntry(raw, n.Pub())
	if len(e.Transfers) != 1 || e.Transfers[0].From != rich.pub || !isZero(e.Transfers[0].To[:]) || e.Transfers[0].Amount != 8 {
		t.Fatalf("burn: %+v", e.Transfers)
	}
	if _, err := buy(rich); err == nil {
		t.Fatal("bought twice")
	}
	n.cfg.MemberPrice = 50
	if _, err := buy(poor); err == nil {
		t.Fatal("bought without points")
	}
	// Выдать доступ может только ключ группы администраторов.
	if _, err := n.Submit(root.tx(TxMemberSet, memberSetBody(poor.pub, true))); err == nil {
		t.Fatal("member set without group key")
	}
	g := newGroup()
	mustSubmit(t, n, g.a.tx(TxAdminKeys, adminKeysBody(t, 1, g, []*actor{root}, root)))
	// Админ выдал доступ poor — такой доступ можно и забрать.
	mustSubmit(t, n, g.a.tx(TxMemberSet, memberSetBody(poor.pub, true)))
	// Купленный доступ rich администратор забрать не может.
	if _, err := n.Submit(g.a.tx(TxMemberSet, memberSetBody(rich.pub, false))); err == nil {
		t.Fatal("purchased access must not be removable")
	}
	// Выданный доступ poor забрать можно.
	mustSubmit(t, n, g.a.tx(TxMemberSet, memberSetBody(poor.pub, false)))
	n.db.View(func(tx *bolt.Tx) error {
		a, _ := getJ[Account](tx.Bucket(bAccounts), poor.pub[:])
		b, _ := getJ[Account](tx.Bucket(bAccounts), rich.pub[:])
		if a.Member || !b.Member || b.Balance != 2 {
			t.Errorf("state: poor %+v rich %+v", a, b)
		}
		return nil
	})
}

func TestPasswordsOnlyWithFullAccess(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.OpenPasswords = false
	pub, user := newActor("p"), newActor("u")
	register(t, n, pub)
	register(t, n, user)
	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(5)
	pb.Bytes(nonce())
	mustSubmit(t, n, pub.tx(TxPublish, pb.Out()))
	for name, typ := range map[string]byte{"nearby": TxNearby, "ticket": TxTicket, "purchase": TxPurchase} {
		if _, err := n.Submit(user.tx(typ, accessBody(rid, user.boxPub(), pub.pub))); err == nil {
			t.Errorf("%s without full access accepted", name)
		}
	}
	n.db.Update(func(tx *bolt.Tx) error {
		a, _ := getJ[Account](tx.Bucket(bAccounts), user.pub[:])
		a.Member = true
		return putJ(tx.Bucket(bAccounts), user.pub[:], a)
	})
	mustSubmit(t, n, user.tx(TxNearby, accessBody(rid, user.boxPub(), pub.pub)))
}

// Секрет отпечатка в тестах — от ключа (в приложении он случайный и лежит в сейфе).
func secretOf(a *actor) [32]byte { return sha256.Sum256(append([]byte("r"), a.pub[:]...)) }

func leaveProof(a *actor, epoch uint32) []byte {
	r := secretOf(a)
	return append(append(append([]byte(nil), a.pub[:]...), r[:]...), ed25519.Sign(a.priv, leaveMessage(epoch))...)
}

func adminKeysList(t *testing.T, epoch uint32, g *group, members []*actor, creator, leaver *actor) []byte {
	w := &W{}
	w.Fixed(adminKeysBody(t, epoch, g, members, creator))
	w.UV(uint64(len(members)))
	for _, m := range members {
		c := AdminCommitment(m.pub, secretOf(m))
		w.Fixed(c[:])
	}
	if leaver != nil {
		w.Bytes(leaveProof(leaver, epoch))
	} else {
		w.Bytes(nil)
	}
	return w.Out()
}

func TestAdminCanRemoveOnlyThemselves(t *testing.T) {
	n, _, _ := testNotary(t)
	a, b, c := newActor("a"), newActor("b"), newActor("c")
	n.admins = map[[32]byte]bool{a.pub: true}
	for _, x := range []*actor{a, b, c} {
		register(t, n, x)
	}
	g1 := newGroup()
	mustSubmit(t, n, g1.a.tx(TxAdminKeys, adminKeysList(t, 1, g1, []*actor{a, b}, a, nil)))
	// Добавить можно.
	g2 := newGroup()
	mustSubmit(t, n, g1.a.tx(TxAdminKeys, adminKeysList(t, 2, g2, []*actor{a, b, c}, nil, nil)))
	g3 := newGroup()
	// Снять другого (даже с «подписью ухода» от себя) — нельзя; двоих сразу — нельзя.
	if _, err := n.Submit(g2.a.tx(TxAdminKeys, adminKeysList(t, 3, g3, []*actor{a, c}, nil, nil))); err == nil {
		t.Fatal("removed another admin without their consent")
	}
	if _, err := n.Submit(g2.a.tx(TxAdminKeys, adminKeysList(t, 3, g3, []*actor{a, c}, nil, a))); err == nil {
		t.Fatal("leave proof of a different admin accepted")
	}
	if _, err := n.Submit(g2.a.tx(TxAdminKeys, adminKeysList(t, 3, g3, []*actor{a}, nil, b))); err == nil {
		t.Fatal("two admins removed at once")
	}
	// Уйти самому — можно.
	mustSubmit(t, n, g2.a.tx(TxAdminKeys, adminKeysList(t, 3, g3, []*actor{a, c}, nil, b)))
	if g, _ := n.Group(); len(g.Members) != 2 {
		t.Fatalf("members: %+v", g.Members)
	}
	// Без открытого состава после его появления — нельзя.
	if _, err := n.Submit(g3.a.tx(TxAdminKeys, adminKeysBody(t, 4, newGroup(), []*actor{a}, nil))); err == nil {
		t.Fatal("admin keys without the member list accepted")
	}
}

func TestBuyAccessForAnotherParticipant(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.MemberPrice = 4
	payer, friend, stranger := newActor("payer"), newActor("friend"), newActor("stranger")
	register(t, n, payer)
	register(t, n, friend)
	gift := func(to [32]byte) error {
		w := &W{}
		w.Bytes(nonce())
		w.Fixed(to[:])
		_, err := n.Submit(payer.tx(TxMemberBuy, w.Out()))
		return err
	}
	if err := gift(stranger.pub); err == nil {
		t.Fatal("gift to an unregistered key")
	}
	if err := gift(friend.pub); err != nil {
		t.Fatal(err)
	}
	if err := gift(friend.pub); err == nil {
		t.Fatal("gift to someone who already has access")
	}
	n.db.View(func(tx *bolt.Tx) error {
		p, _ := getJ[Account](tx.Bucket(bAccounts), payer.pub[:])
		f, _ := getJ[Account](tx.Bucket(bAccounts), friend.pub[:])
		if p.Member || !f.Member || p.Balance != 6 || f.Balance != 10 {
			t.Errorf("payer %+v friend %+v", p, f)
		}
		return nil
	})
}

func reportBody(id [16]byte) []byte { w := &W{}; w.Fixed(id[:]); w.Bytes(nonce()); return w.Out() }

func replaceBody(old, nw [16]byte) []byte {
	w := &W{}
	w.Fixed(old[:])
	w.Fixed(nw[:])
	w.Bytes(nonce())
	return w.Out()
}

func publishBody(id [16]byte, version uint64) []byte {
	pb := &W{}
	pb.Fixed(id[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(version)
	pb.U32(5)
	pb.Bytes(nonce())
	return pb.Out()
}

func TestOtherParticipantReplacesBrokenPassword(t *testing.T) {
	n, _, _ := testNotary(t)
	author, fixer, other, verifier := newActor("author"), newActor("fixer"), newActor("other"), newActor("verifier")
	for _, a := range []*actor{author, fixer, other, verifier} {
		register(t, n, a)
	}
	var oldID, newID, newID2 [16]byte
	rand.Read(oldID[:])
	rand.Read(newID[:])
	rand.Read(newID2[:])
	mustSubmit(t, n, author.tx(TxPublish, publishBody(oldID, 1)))
	mustSubmit(t, n, fixer.tx(TxPublish, publishBody(newID, 1)))
	state := func(id [16]byte) int {
		var s int
		n.db.View(func(tx *bolt.Tx) error {
			m, _ := getJ[MarketRecord](tx.Bucket(bMarket), id[:])
			s = m.State
			return nil
		})
		return s
	}
	// Без своей жалобы заменить нельзя; автор не жалуется на себя; жалоба одна с устройства.
	if _, err := n.Submit(fixer.tx(TxReplace, replaceBody(oldID, newID))); err == nil {
		t.Fatal("replace without a report")
	}
	if _, err := n.Submit(author.tx(TxReport, reportBody(oldID))); err == nil {
		t.Fatal("author reported own record")
	}
	mustSubmit(t, n, fixer.tx(TxReport, reportBody(oldID)))
	if _, err := n.Submit(fixer.tx(TxReport, reportBody(oldID))); err == nil {
		t.Fatal("second report from the same device")
	}
	// Заменить чужой записью нельзя; своей — можно, старая пока остаётся (ждём подтверждения).
	if _, err := n.Submit(other.tx(TxReplace, replaceBody(oldID, newID))); err == nil {
		t.Fatal("replaced with someone else's record")
	}
	mustSubmit(t, n, fixer.tx(TxReplace, replaceBody(oldID, newID)))
	if state(oldID) != StateUnverified {
		t.Fatalf("old record changed before confirmation: %d", state(oldID))
	}
	// Другой участник подтвердил новый пароль — старая запись снята.
	ticket := mustSubmit(t, n, verifier.tx(TxTicket, accessBody(newID, verifier.boxPub(), fixer.pub)))
	cb := &W{}
	cb.Fixed(newID[:])
	cb.U64(ticket.Seq)
	cb.U8(1)
	cb.Bytes(nonce())
	mustSubmit(t, n, verifier.tx(TxConfirm, cb.Out()))
	if state(oldID) != StateReplaced {
		t.Fatalf("old record not replaced after confirmation: %d", state(oldID))
	}
	if _, err := n.Submit(other.tx(TxNearby, accessBody(oldID, other.boxPub(), author.pub))); err == nil {
		t.Fatal("access to a replaced record")
	}
	// Автор может обновить свою запись — она снова в работе, жалобы сброшены.
	mustSubmit(t, n, author.tx(TxPublish, publishBody(oldID, 2)))
	if state(oldID) != StateUnverified {
		t.Fatalf("author update: %d", state(oldID))
	}
	// Две жалобы с разных устройств снимают запись, после этого замена — сразу.
	mustSubmit(t, n, fixer.tx(TxReport, reportBody(oldID)))
	mustSubmit(t, n, other.tx(TxReport, reportBody(oldID)))
	if state(oldID) != StateStale {
		t.Fatalf("two reports: %d", state(oldID))
	}
	mustSubmit(t, n, other.tx(TxPublish, publishBody(newID2, 1)))
	mustSubmit(t, n, other.tx(TxReplace, replaceBody(oldID, newID2)))
	if state(oldID) != StateReplaced {
		t.Fatalf("replace of a stale record: %d", state(oldID))
	}
}

func TestAdminListIsHidden(t *testing.T) {
	n, _, _ := testNotary(t)
	a, b := newActor("a"), newActor("b")
	n.admins = map[[32]byte]bool{a.pub: true}
	register(t, n, a)
	register(t, n, b)
	g := newGroup()
	mustSubmit(t, n, g.a.tx(TxAdminKeys, adminKeysList(t, 1, g, []*actor{a, b}, a, nil)))
	gs, _ := n.Group()
	for _, h := range gs.Members {
		if h == hexKey(a.pub) || h == hexKey(b.pub) {
			t.Fatal("admin key stored in clear")
		}
	}
	if len(gs.Members) != 2 {
		t.Fatalf("count: %d", len(gs.Members))
	}
}

func TestUseRewardOncePerNewUser(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.UseReward = 10
	pub, u1, u2 := newActor("p"), newActor("u1"), newActor("u2")
	for _, a := range []*actor{pub, u1, u2} {
		register(t, n, a)
	}
	var rid [16]byte
	rand.Read(rid[:])
	mustSubmit(t, n, pub.tx(TxPublish, publishBody(rid, 1)))
	use := func(a *actor) int {
		acc := mustSubmit(t, n, a.tx(TxNearby, accessBody(rid, a.boxPub(), pub.pub)))
		return len(mustSubmit(t, n, a.tx(TxUse, useBody(acc.Seq))).Transfers)
	}
	if use(u1) != 1 || use(u1) != 0 || use(u2) != 1 {
		t.Fatal("reward must be once per new user")
	}
	if b := balances(t, n); b[pub.pub] != 30 {
		t.Fatalf("author balance %d", b[pub.pub])
	}
}

func TestFixedPrice(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.FixedPrice = 10
	a := newActor("a")
	register(t, n, a)
	var rid [16]byte
	rand.Read(rid[:])
	pb := &W{}
	pb.Fixed(rid[:])
	pb.Fixed(make([]byte, 32))
	pb.U64(1)
	pb.U32(7)
	pb.Bytes(nonce())
	if _, err := n.Submit(a.tx(TxPublish, pb.Out())); err == nil {
		t.Fatal("non-fixed price accepted")
	}
	pb2 := &W{}
	pb2.Fixed(rid[:])
	pb2.Fixed(make([]byte, 32))
	pb2.U64(1)
	pb2.U32(10)
	pb2.Bytes(nonce())
	mustSubmit(t, n, a.tx(TxPublish, pb2.Out()))
}

func ocrBody(node [32]byte, img [32]byte) []byte {
	w := &W{}
	w.Fixed(node[:])
	w.Fixed(img[:])
	w.Bytes(nonce())
	return w.Out()
}

func TestOcrRewardToNode(t *testing.T) {
	n, _, _ := testNotary(t)
	n.cfg.OcrRewardsPerDay = 2
	node, user, stranger := newActor("node"), newActor("user"), newActor("stranger")
	register(t, n, node)
	register(t, n, user)
	img := sha256.Sum256([]byte("photo"))
	e := mustSubmit(t, n, user.tx(TxOcrServed, ocrBody(node.pub, img)))
	if len(e.Transfers) != 1 || e.Transfers[0].To != node.pub || e.Transfers[0].Amount != 1 {
		t.Fatalf("reward: %+v", e.Transfers)
	}
	if _, err := n.Submit(user.tx(TxOcrServed, ocrBody(node.pub, img))); err == nil {
		t.Fatal("same photo paid twice")
	}
	if _, err := n.Submit(user.tx(TxOcrServed, ocrBody(stranger.pub, sha256.Sum256([]byte("x"))))); err == nil {
		t.Fatal("reward to an unregistered node")
	}
	if _, err := n.Submit(node.tx(TxOcrServed, ocrBody(node.pub, sha256.Sum256([]byte("y"))))); err == nil {
		t.Fatal("node paid itself")
	}
	mustSubmit(t, n, user.tx(TxOcrServed, ocrBody(node.pub, sha256.Sum256([]byte("2")))))
	if _, err := n.Submit(user.tx(TxOcrServed, ocrBody(node.pub, sha256.Sum256([]byte("3"))))); err == nil {
		t.Fatal("daily limit ignored")
	}
}
