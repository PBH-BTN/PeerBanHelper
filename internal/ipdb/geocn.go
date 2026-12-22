package ipdb

import (
	"net"
	"net/netip"

	"github.com/oschwald/maxminddb-golang"
)

// GeoCNData mirrors Java's util/ipdb/geocn/GeoCN1.java & GeoCN2.java lookup result.
type GeoCNData struct {
	ISP      string `maxminddb:"isp" json:"isp,omitempty"`
	Net      string `maxminddb:"net" json:"net,omitempty"`
	Province string `maxminddb:"province" json:"province,omitempty"`
	City     string `maxminddb:"city" json:"city,omitempty"`
	District string `maxminddb:"district" json:"district,omitempty"`
}

// GeoCN wraps an optional GeoCN MMDB database for mainland China ISP/province/city resolution.
type GeoCN struct {
	reader *maxminddb.Reader
}

func OpenGeoCN(path string) (*GeoCN, error) {
	r, err := maxminddb.Open(path)
	if err != nil {
		return nil, err
	}
	return &GeoCN{reader: r}, nil
}

func (g *GeoCN) Lookup(addr netip.Addr) (GeoCNData, bool) {
	if g == nil || g.reader == nil || !addr.IsValid() {
		return GeoCNData{}, false
	}
	var out GeoCNData
	if err := g.reader.Lookup(net.IP(addr.Unmap().AsSlice()), &out); err != nil {
		return GeoCNData{}, false
	}
	if out.ISP == "" && out.Province == "" && out.City == "" && out.Net == "" {
		return GeoCNData{}, false
	}
	return out, true
}

func (g *GeoCN) Close() error {
	if g == nil || g.reader == nil {
		return nil
	}
	return g.reader.Close()
}
