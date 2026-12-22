package pow

import "testing"

func TestPoWServerAndClient(t *testing.T) {
	if _, err := NewServer(-1); err == nil {
		t.Fatal("expected error for negative difficulty")
	}
	srv, err := NewServer(10)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	if len(srv.ChallengeHex()) != 64 {
		t.Fatalf("expected 64-char hex challenge, got %d", len(srv.ChallengeHex()))
	}
	nonce := Solve(srv.Challenge, srv.DifficultyBits)
	if !srv.Verify(nonce) {
		t.Fatalf("solved nonce failed verification")
	}
	// Full byte boundary check (16 bits)
	srv16, _ := NewServer(8)
	n8 := Solve(srv16.Challenge, 8)
	if !srv16.Verify(n8) {
		t.Fatalf("8-bit PoW verify failed")
	}
	// Wrong nonce should usually fail with high difficulty
	srvHard, _ := NewServer(64)
	if srvHard.Verify([]byte{0, 1, 2, 3}) {
		t.Fatalf("unexpectedly verified 64-bit PoW")
	}
}
