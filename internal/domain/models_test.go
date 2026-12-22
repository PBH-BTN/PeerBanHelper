package domain

import (
	"encoding/json"
	"testing"
	"time"
)

func TestPeerActionString(t *testing.T) {
	cases := map[PeerAction]string{
		ActionNoAction:    "NO_ACTION",
		ActionBan:         "BAN",
		ActionSkip:        "SKIP",
		PeerAction(99):    "UNKNOWN",
	}
	for act, want := range cases {
		if got := act.String(); got != want {
			t.Fatalf("PeerAction(%d).String() = %q, want %q", act, got, want)
		}
	}
}

func TestEpochMillisJSON(t *testing.T) {
	now := time.UnixMilli(1783909182953).UTC()
	em := EpochMillis(now)
	if !em.Time().Equal(now) {
		t.Fatalf("Time() mismatch: %v vs %v", em.Time(), now)
	}
	if em.Time().UnixMilli() != 1783909182953 {
		t.Fatalf("UnixMilli = %d", em.Time().UnixMilli())
	}
	b, err := json.Marshal(em)
	if err != nil || string(b) != "1783909182953" {
		t.Fatalf("Marshal = %s, err=%v", b, err)
	}

	var zero EpochMillis
	zb, _ := json.Marshal(zero)
	if string(zb) != "0" {
		t.Fatalf("zero Marshal = %s", zb)
	}

	var decoded EpochMillis
	if err := json.Unmarshal([]byte("1783909182953"), &decoded); err != nil || decoded.Time().UnixMilli() != 1783909182953 {
		t.Fatalf("Unmarshal int64 failed: %v %v", decoded, err)
	}
	if err := json.Unmarshal([]byte(`"2026-07-01T00:00:00Z"`), &decoded); err != nil || decoded.Time().Year() != 2026 {
		t.Fatalf("Unmarshal RFC3339 failed: %v %v", decoded, err)
	}
	if err := json.Unmarshal([]byte(`""`), &decoded); err != nil || !decoded.Time().IsZero() {
		t.Fatalf("Unmarshal empty string failed: %v %v", decoded, err)
	}
	if err := json.Unmarshal([]byte(`{"bad":true}`), &decoded); err == nil {
		t.Fatalf("expected error on invalid EpochMillis")
	}
}

func TestFlexTextJSON(t *testing.T) {
	var ft FlexText
	if err := json.Unmarshal([]byte(`"plain text"`), &ft); err != nil || ft.String() != "plain text" {
		t.Fatalf("plain string failed: %q %v", ft, err)
	}
	if err := json.Unmarshal([]byte(`null`), &ft); err != nil || ft.String() != "" {
		t.Fatalf("null failed: %q %v", ft, err)
	}
	if err := json.Unmarshal([]byte(`{"key":"SIMPLE_KEY","params":[]}`), &ft); err != nil || ft.String() != "SIMPLE_KEY" {
		t.Fatalf("simple tc failed: %q %v", ft, err)
	}
	nested := `{"key":"MODULE_CNB_MATCH","params":[{"key":"MATCH_STARTS_WITH","params":["pcdn-filler"]},42,true]}`
	if err := json.Unmarshal([]byte(nested), &ft); err != nil || ft.String() != "MODULE_CNB_MATCH(MATCH_STARTS_WITH(pcdn-filler), 42, true)" {
		t.Fatalf("nested tc failed: %q %v", ft, err)
	}
	if err := json.Unmarshal([]byte(`[]`), &ft); err == nil {
		t.Fatalf("expected error on invalid FlexText array")
	}
}

func TestDownloaderRefAndPeerAddressRef(t *testing.T) {
	var dr DownloaderRef
	if err := json.Unmarshal([]byte(`"qb-main"`), &dr); err != nil || dr.ID != "qb-main" || dr.Name != "qb-main" {
		t.Fatalf("string DownloaderRef failed: %+v %v", dr, err)
	}
	if err := json.Unmarshal([]byte(`{"id":"u1","name":"test","type":"qBittorrent"}`), &dr); err != nil || dr.Type != "qBittorrent" {
		t.Fatalf("object DownloaderRef failed: %+v %v", dr, err)
	}
	if err := json.Unmarshal([]byte(`123`), &dr); err == nil {
		t.Fatalf("expected error on invalid DownloaderRef")
	}

	var pa PeerAddressRef
	if err := json.Unmarshal([]byte(`"1.2.3.4"`), &pa); err != nil || pa.IP != "1.2.3.4" {
		t.Fatalf("string PeerAddressRef failed: %+v %v", pa, err)
	}
	if err := json.Unmarshal([]byte(`{"ip":"5.6.7.8","port":51413}`), &pa); err != nil || pa.IP != "5.6.7.8" || pa.Port != 51413 {
		t.Fatalf("object PeerAddressRef failed: %+v %v", pa, err)
	}
	if err := json.Unmarshal([]byte(`123`), &pa); err == nil {
		t.Fatalf("expected error on invalid PeerAddressRef")
	}

	ps1 := PeerSummary{Address: PeerAddressRef{IP: "1.1.1.1", Port: 6881}, Port: 9999}
	if ps1.EffectiveIP() != "1.1.1.1" || ps1.EffectivePort() != 6881 {
		t.Fatalf("PeerSummary effective mismatch: %+v", ps1)
	}
	ps2 := PeerSummary{Address: PeerAddressRef{IP: "2.2.2.2"}, Port: 9999}
	if ps2.EffectivePort() != 9999 {
		t.Fatalf("PeerSummary fallback port mismatch: %d", ps2.EffectivePort())
	}
}

func TestParsePeerAddr(t *testing.T) {
	if a, ok := ParsePeerAddr(" [::ffff:192.0.2.10] "); !ok || a.String() != "192.0.2.10" {
		t.Fatalf("expected unmapped IPv4, got %v ok=%v", a, ok)
	}
	if a, ok := ParsePeerAddr("2001:db8::1"); !ok || a.String() != "2001:db8::1" {
		t.Fatalf("expected IPv6, got %v ok=%v", a, ok)
	}
	if _, ok := ParsePeerAddr(""); ok {
		t.Fatalf("expected empty string false")
	}
	if _, ok := ParsePeerAddr("peer.i2p"); ok {
		t.Fatalf("expected non-IP false")
	}
}

func TestFeatureFlagHas(t *testing.T) {
	f := FeatureFlag(1) | FeatureFlag(2)
	if !f.Has(FeatureFlag(1)) || f.Has(FeatureFlag(4)) {
		t.Fatalf("FeatureFlag.Has mismatch")
	}
}
