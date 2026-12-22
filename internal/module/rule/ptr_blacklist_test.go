package rule

import (
	"context"
	"net/netip"
	"testing"
	"time"
)

func TestNetPTRResolverLoopback(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	_, _ = (netPTRResolver{}).LookupPTR(ctx, netip.MustParseAddr("127.0.0.1"))
}
