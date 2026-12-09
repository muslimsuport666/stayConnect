package main

import (
	"bytes"
	"net/http/httptest"
	"testing"
)

func grantBody(to [32]byte, amount uint32, memo string) []byte {
	w := &W{}
	w.Fixed(to[:])
	w.U32(amount)
	w.Str(memo)
	w.Bytes(nonce())
	return w.Out()
}

func TestAdminGrant(t *testing.T) {
	n, _, _ := testNotary(t)
	admin, user, other := newActor("a"), newActor("u"), newActor("o")
	n.admins = map[[32]byte]bool{admin.pub: true}
	register(t, n, admin)
	register(t, n, user)

	e := mustSubmit(t, n, admin.tx(TxGrant, grantBody(user.pub, 250, "приз")))
	if len(e.Transfers) != 1 || !isZero(e.Transfers[0].From[:]) || e.Transfers[0].Amount != 250 {
		t.Fatalf("grant transfer: %+v", e.Transfers)
	}
	if b := balances(t, n); b[user.pub] != 260 || b[admin.pub] != 10 {
		t.Fatalf("balances: user %d admin %d", b[user.pub], b[admin.pub])
	}
	// Не администратор, получатель не зарегистрирован, сумма вне пределов.
	for name, req := range map[string][]byte{
		"not admin": user.tx(TxGrant, grantBody(admin.pub, 5, "")),
		"unknown":   admin.tx(TxGrant, grantBody(other.pub, 5, "")),
		"zero":      admin.tx(TxGrant, grantBody(user.pub, 0, "")),
		"too much":  admin.tx(TxGrant, grantBody(user.pub, MaxGrant+1, "")),
	} {
		if _, err := n.Submit(req); err == nil {
			t.Errorf("%s: grant accepted", name)
		}
	}
	// Список администраторов публикуется в /n/v1/info после списка кластера.
	rec := httptest.NewRecorder()
	n.handleInfo(rec, httptest.NewRequest("GET", "/n/v1/info", nil))
	r := NewR(rec.Body.Bytes())
	r.Fixed(32 + 6*4 + 1)
	for i := r.UV(); i > 0; i-- {
		r.Str(256)
	}
	if r.UV() != 1 || !bytes.Equal(r.Fixed(32), admin.pub[:]) || r.Done() != nil {
		t.Fatal("info: admin list")
	}
}

func adminBody(target [32]byte, add bool) []byte {
	w := &W{}
	w.Fixed(target[:])
	if add {
		w.U8(1)
	} else {
		w.U8(0)
	}
	w.Str("")
	w.Bytes(nonce())
	return w.Out()
}

func TestAdminsViaLedger(t *testing.T) {
	n, _, _ := testNotary(t)
	root, helper, user, stranger := newActor("r"), newActor("h"), newActor("u"), newActor("s")
	n.admins = map[[32]byte]bool{root.pub: true}
	for _, a := range []*actor{root, helper, user} {
		register(t, n, a)
	}
	if _, err := n.Submit(user.tx(TxAdmin, adminBody(user.pub, true))); err == nil {
		t.Fatal("non-admin added itself")
	}
	mustSubmit(t, n, root.tx(TxAdmin, adminBody(helper.pub, true)))
	if !n.IsAdmin(helper.pub) {
		t.Fatal("helper is not admin")
	}
	// Новый администратор может начислять и назначать других.
	mustSubmit(t, n, helper.tx(TxGrant, grantBody(user.pub, 3, "")))
	mustSubmit(t, n, helper.tx(TxAdmin, adminBody(user.pub, true)))
	for name, req := range map[string][]byte{
		"remove root":    helper.tx(TxAdmin, adminBody(root.pub, false)),
		"add twice":      root.tx(TxAdmin, adminBody(helper.pub, true)),
		"unregistered":   root.tx(TxAdmin, adminBody(stranger.pub, true)),
		"remove unknown": root.tx(TxAdmin, adminBody(stranger.pub, false)),
	} {
		if _, err := n.Submit(req); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	// Снимок кластера переносит назначенных администраторов.
	snap, err := n.dumpState()
	if err != nil {
		t.Fatal(err)
	}
	// Снять себя может только сам администратор — так же, как в приложении (leaveAdmin).
	mustSubmit(t, n, helper.tx(TxAdmin, adminBody(helper.pub, false)))
	if n.IsAdmin(helper.pub) || len(n.adminList()) != 2 {
		t.Fatalf("after removal: admins %d", len(n.adminList()))
	}
	if _, err := n.Submit(helper.tx(TxGrant, grantBody(user.pub, 3, ""))); err == nil {
		t.Fatal("removed admin granted points")
	}
	if err := n.loadState(snap); err != nil {
		t.Fatal(err)
	}
	if !n.IsAdmin(helper.pub) || !n.IsAdmin(user.pub) {
		t.Fatal("snapshot lost admins")
	}
}
