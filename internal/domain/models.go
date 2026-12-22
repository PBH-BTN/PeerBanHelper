package domain

import (
	"encoding/json"
	"fmt"
	"net/netip"
	"strings"
	"time"
)

// PeerAction mirrors PeerBanHelper's PeerAction enum with explicit priority.
type PeerAction int

const (
	ActionNoAction PeerAction = iota
	ActionSkip
	ActionBanForDisconnect
	ActionBan
)

func (a PeerAction) String() string {
	switch a {
	case ActionNoAction:
		return "NO_ACTION"
	case ActionSkip:
		return "SKIP"
	case ActionBanForDisconnect:
		return "BAN_FOR_DISCONNECT"
	case ActionBan:
		return "BAN"
	default:
		return "UNKNOWN"
	}
}

// FeatureFlag represents capabilities supported by a downloader adapter.
type FeatureFlag uint32

const (
	FlagReadPeerSpeed FeatureFlag = 1 << iota
	FlagLiveUpdateBTBanList
	FlagUnbanIP
	FlagTrafficStats
	FlagPrivateTorrent
)

func (f FeatureFlag) Has(flag FeatureFlag) bool {
	return f&flag != 0
}

// EpochMillis serializes as Unix milliseconds (matching Java PBH) and accepts
// either Unix milliseconds or RFC3339 strings when unmarshaling.
type EpochMillis time.Time

func (e EpochMillis) Time() time.Time { return time.Time(e) }

func (e EpochMillis) IsZero() bool { return time.Time(e).IsZero() }

func (e EpochMillis) MarshalJSON() ([]byte, error) {
	if e.IsZero() {
		return []byte("0"), nil
	}
	return json.Marshal(time.Time(e).UnixMilli())
}

func (e *EpochMillis) UnmarshalJSON(b []byte) error {
	var ms int64
	if err := json.Unmarshal(b, &ms); err == nil {
		*e = EpochMillis(time.UnixMilli(ms))
		return nil
	}
	var s string
	if err := json.Unmarshal(b, &s); err == nil {
		if s == "" {
			*e = EpochMillis{}
			return nil
		}
		if t, err := time.Parse(time.RFC3339Nano, s); err == nil {
			*e = EpochMillis(t)
			return nil
		}
	}
	return fmt.Errorf("invalid EpochMillis: %s", string(b))
}

// FlexText decodes either a plain JSON string or a Java PBH TranslationComponent
// object {"key":"...","params":[...]}.
type FlexText string

func (f FlexText) String() string { return string(f) }

func (f *FlexText) UnmarshalJSON(b []byte) error {
	trimmed := strings.TrimSpace(string(b))
	if trimmed == "" || trimmed == "null" {
		*f = ""
		return nil
	}
	var s string
	if err := json.Unmarshal(b, &s); err == nil {
		*f = FlexText(s)
		return nil
	}
	var tc struct {
		Key    string     `json:"key"`
		Params []FlexText `json:"params"`
	}
	if err := json.Unmarshal(b, &tc); err == nil && tc.Key != "" {
		if len(tc.Params) > 0 {
			parts := make([]string, len(tc.Params))
			for i, p := range tc.Params {
				parts[i] = string(p)
			}
			*f = FlexText(fmt.Sprintf("%s(%s)", tc.Key, strings.Join(parts, ", ")))
		} else {
			*f = FlexText(tc.Key)
		}
		return nil
	}
	var num float64
	if err := json.Unmarshal(b, &num); err == nil {
		*f = FlexText(trimmed)
		return nil
	}
	var bv bool
	if err := json.Unmarshal(b, &bv); err == nil {
		*f = FlexText(trimmed)
		return nil
	}
	return fmt.Errorf("invalid FlexText: %s", string(b))
}

// DownloaderRef matches Java PBH's {"id","name","type"} object in BanMetadata and BanLogEntry.
type DownloaderRef struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Type string `json:"type"`
}

func (d *DownloaderRef) UnmarshalJSON(b []byte) error {
	var s string
	if err := json.Unmarshal(b, &s); err == nil {
		d.ID = s
		d.Name = s
		return nil
	}
	type alias DownloaderRef
	var a alias
	if err := json.Unmarshal(b, &a); err != nil {
		return err
	}
	*d = DownloaderRef(a)
	return nil
}

// PeerAddressRef decodes either a plain IP string or Java PBH's {"ip","rawIp","port"} object.
type PeerAddressRef struct {
	IP   string `json:"ip"`
	Port uint16 `json:"port"`
}

func (p *PeerAddressRef) UnmarshalJSON(b []byte) error {
	var s string
	if err := json.Unmarshal(b, &s); err == nil {
		p.IP = s
		return nil
	}
	type alias PeerAddressRef
	var a alias
	if err := json.Unmarshal(b, &a); err != nil {
		return err
	}
	*p = PeerAddressRef(a)
	return nil
}

// Torrent represents an active BitTorrent task retrieved from a downloader.
type Torrent struct {
	ID            string  `json:"id"`
	Hash          string  `json:"hash"`
	Name          string  `json:"name"`
	Size          int64   `json:"size"`
	CompletedSize int64   `json:"completedSize"`
	Progress      float64 `json:"progress"`
	UploadSpeed   int64   `json:"rtUploadSpeed"`
	DownloadSpeed int64   `json:"rtDownloadSpeed"`
	Private       bool    `json:"privateTorrent"`
	SuperSeeding  bool    `json:"superSeeding"`
	HasMetadata   bool    `json:"hasMetadata"`
	State         string  `json:"state"`
}

// Peer represents a connected peer on a torrent.
type Peer struct {
	Address       netip.Addr `json:"address"`
	Port          uint16     `json:"port"`
	RawAddress    string     `json:"rawAddress"`
	PeerID        string     `json:"peerId"`
	ClientName    string     `json:"clientName"`
	DownloadSpeed int64      `json:"downloadSpeed"`
	Downloaded    int64      `json:"downloaded"`
	UploadSpeed   int64      `json:"uploadSpeed"`
	Uploaded      int64      `json:"uploaded"`
	Progress      float64    `json:"progress"`
	Flags         string     `json:"flags"`
	Handshaking   bool       `json:"handshaking"`
}

// ParsePeerAddr normalizes IPv4, IPv4-mapped IPv6, and IPv6 peer addresses.
// Non-IP addresses (e.g. I2P/Tor) return an invalid Addr and ok=false.
func ParsePeerAddr(raw string) (netip.Addr, bool) {
	s := strings.TrimSpace(raw)
	s = strings.TrimPrefix(s, "[")
	s = strings.TrimSuffix(s, "]")
	if s == "" {
		return netip.Addr{}, false
	}
	addr, err := netip.ParseAddr(s)
	if err != nil {
		return netip.Addr{}, false
	}
	return addr.Unmap(), true
}

// CheckResult is returned by rule modules during a DigestionSession.
type CheckResult struct {
	ModuleName     string         `json:"moduleName"`
	RuleName       string         `json:"ruleName"`
	Action         PeerAction     `json:"action"`
	Duration       time.Duration  `json:"duration"`
	Description    string         `json:"description"`
	StructuredData map[string]any `json:"structuredData,omitempty"`
}

// BanMetadata stores full context about an active or historical ban,
// JSON-compatible with both Java PBH v9.x and Go PBH.
type BanMetadata struct {
	Context            string         `json:"context"`
	Downloader         DownloaderRef  `json:"downloader"`
	BanAt              EpochMillis    `json:"banAt"`
	UnbanAt            EpochMillis    `json:"unbanAt"`
	BanForDisconnect   bool           `json:"banForDisconnect"`
	ExcludeFromDisplay bool           `json:"excludeFromDisplay"`
	Torrent            TorrentSummary `json:"torrent"`
	Peer               PeerSummary    `json:"peer"`
	RuleName           FlexText       `json:"rule"`
	Description        FlexText       `json:"description"`
	StructuredData     map[string]any `json:"structuredData,omitempty"`
}

type TorrentSummary struct {
	ID       string  `json:"id"`
	Hash     string  `json:"hash"`
	Name     string  `json:"name"`
	Size     int64   `json:"size"`
	Progress float64 `json:"progress"`
	Private  bool    `json:"privateTorrent"`
}

type PeerSummary struct {
	Address       PeerAddressRef `json:"address"`
	Port          uint16         `json:"port,omitempty"`
	PeerID        string         `json:"id"`
	ClientName    string         `json:"clientName"`
	Downloaded    int64          `json:"downloaded"`
	Uploaded      int64          `json:"uploaded"`
	DownloadSpeed int64          `json:"downloadSpeed"`
	UploadSpeed   int64          `json:"uploadSpeed"`
	Progress      float64        `json:"progress"`
	Flags         string         `json:"flags"`
}

func (p PeerSummary) EffectiveIP() string {
	return p.Address.IP
}

func (p PeerSummary) EffectivePort() uint16 {
	if p.Address.Port != 0 {
		return p.Address.Port
	}
	return p.Port
}

// DownloaderStats holds aggregate traffic and connection statistics.
type DownloaderStats struct {
	TotalUploaded   int64 `json:"totalUploaded"`
	TotalDownloaded int64 `json:"totalDownloaded"`
	UploadSpeed     int64 `json:"uploadSpeed"`
	DownloadSpeed   int64 `json:"downloadSpeed"`
	ActiveTorrents  int   `json:"activeTorrents"`
	ActivePeers     int   `json:"activePeers"`
}

// BanLogEntry represents a persisted row in the `history` table formatted identically to Java PBH's /api/bans/logs.
type BanLogEntry struct {
	BanAt              int64         `json:"banAt"`
	UnbanAt            int64         `json:"unbanAt"`
	IP                 string        `json:"peerIp"`
	Port               uint16        `json:"peerPort"`
	PeerID             string        `json:"peerId"`
	PeerClientName     string        `json:"peerClientName"`
	PeerUploaded       int64         `json:"peerUploaded"`
	PeerDownloaded     int64         `json:"peerDownloaded"`
	PeerProgress       float64       `json:"peerProgress"`
	DownloaderProgress float64       `json:"downloaderProgress,omitempty"`
	TorrentInfoHash    string        `json:"torrentInfoHash"`
	TorrentName        string        `json:"torrentName"`
	TorrentSize        int64         `json:"torrentSize"`
	ModuleName         string        `json:"module"`
	RuleName           string        `json:"rule"`
	Description        string        `json:"description"`
	Flags              string        `json:"flags,omitempty"`
	Downloader         DownloaderRef `json:"downloader"`
}

// IsHandshaking returns true when a peer has not yet completed the BitTorrent handshake (no peerId and no clientName).
func (p Peer) IsHandshaking() bool {
	return p.PeerID == "" && p.ClientName == ""
}
