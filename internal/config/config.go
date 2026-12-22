package config

import (
	"fmt"
	"os"
	"strconv"
	"path/filepath"
	"sort"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
)

const (
	CurrentConfigVersion  = 49
	CurrentProfileVersion = 44
)

type AutoSTUNConfig struct {
	Enabled    bool   `yaml:"enabled" json:"enabled"`
	STUNServer string `yaml:"stun-server,omitempty" json:"stunServer,omitempty"`
}

type BasicAuthConfig struct {
	User string `yaml:"user,omitempty" json:"user,omitempty"`
	Pass string `yaml:"pass,omitempty" json:"pass,omitempty"`
}

// MainConfig mirrors PeerBanHelper's config/config.yml (including Java's `client:` map).
type MainConfig struct {
	ConfigVersion    int                           `yaml:"config-version" json:"configVersion"`
	Language         string                        `yaml:"language" json:"language"`
	GUI              string                        `yaml:"gui" json:"gui"`
	PBHPlusKey       []string                      `yaml:"pbh-plus-key" json:"pbhPlusKey"`
	Server           ServerConfig                  `yaml:"server" json:"server"`
	Logger           LoggerConfig                  `yaml:"logger" json:"logger"`
	Lookup           LookupConfig                  `yaml:"lookup" json:"lookup"`
	Persist          PersistConfig                 `yaml:"persist" json:"persist"`
	IPDatabase       IPDatabaseConfig              `yaml:"ip-database" json:"ipDatabase"`
	Proxy            ProxyConfig                   `yaml:"proxy" json:"proxy"`
	Performance      PerformanceConfig             `yaml:"performance" json:"performance"`
	STUN             STUNConfig                    `yaml:"stun" json:"stun"`
	Database         DatabaseConfig                `yaml:"database" json:"database"`
	BTN              btn.Config                    `yaml:"btn" json:"btn"`
	Push             []push.ChannelConfig          `yaml:"push" json:"push"`
	AutoSTUN         AutoSTUNConfig                `yaml:"auto-stun" json:"autoStun"`
	BanlistRemapping BanlistRemappingConfig        `yaml:"banlist-remapping" json:"banlistRemapping"`
	Privacy          PrivacyConfig                 `yaml:"privacy" json:"privacy"`
	IPRemapping      IPRemappingConfig             `yaml:"ip-remapping" json:"ipRemapping"`
	Clients          map[string]DownloaderSettings `yaml:"client,omitempty" json:"client,omitempty"`
	Downloaders      []DownloaderSettings          `yaml:"downloaders,omitempty" json:"downloaders,omitempty"`
}

type LookupConfig struct {
	DNSReverseLookup bool `yaml:"dns-reverse-lookup" json:"dnsReverseLookup"`
}

type IPDatabaseConfig struct {
	AutoUpdate    bool   `yaml:"auto-update" json:"autoUpdate"`
	DatabaseCity  string `yaml:"database-city" json:"databaseCity"`
	DatabaseASN   string `yaml:"database-asn" json:"databaseAsn"`
	DatabaseGeoCN string `yaml:"database-geocn" json:"databaseGeocn"`
}

type ProxyConfig struct {
	Setting       int    `yaml:"setting" json:"setting"`
	Host          string `yaml:"host" json:"host"`
	Port          int    `yaml:"port" json:"port"`
	NonProxyHosts string `yaml:"non-proxy-hosts" json:"nonProxyHosts"`
}

type PerformanceConfig struct {
	WindowsEcoQosAPI bool `yaml:"windows-ecoqos-api" json:"windowsEcoqosApi"`
}

type STUNConfig struct {
	TCPServers    []string `yaml:"tcp-servers" json:"tcpServers"`
	UDPServers    []string `yaml:"udp-servers" json:"udpServers"`
	AvailableTest bool     `yaml:"available-test" json:"availableTest"`
}

type BanlistRemappingConfig struct {
	IPv4 BanlistRemappingRule `yaml:"ipv4" json:"ipv4"`
	IPv6 BanlistRemappingRule `yaml:"ipv6" json:"ipv6"`
}

type BanlistRemappingRule struct {
	Enabled      bool `yaml:"enabled" json:"enabled"`
	RemapRange   int  `yaml:"remap-range" json:"remapRange"`
}

type PrivacyConfig struct {
	Analytics bool `yaml:"analytics" json:"analytics"`
}

type IPRemappingConfig struct {
	Teredo bool           `yaml:"teredo" json:"teredo"`
	NAT64  NAT64RemapRule `yaml:"nat64" json:"nat64"`
}

type NAT64RemapRule struct {
	Enabled bool     `yaml:"enabled" json:"enabled"`
	Prefix  []string `yaml:"prefix" json:"prefix"`
}

// EffectiveDownloaders merges Java PBH's `client:` map and optional `downloaders:` slice.
func (c *MainConfig) EffectiveDownloaders() []DownloaderSettings {
	seen := make(map[string]struct{})
	var out []DownloaderSettings

	if len(c.Clients) > 0 {
		keys := make([]string, 0, len(c.Clients))
		for k := range c.Clients {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, id := range keys {
			dl := c.Clients[id]
			if dl.ID == "" {
				dl.ID = id
			}
			if dl.Name == "" {
				dl.Name = dl.ID
			}
			dl.NormalizeBasicAuth()
			seen[dl.ID] = struct{}{}
			out = append(out, dl)
		}
	}
	for _, dl := range c.Downloaders {
		if dl.ID == "" {
			dl.ID = dl.Name
		}
		if _, exists := seen[dl.ID]; exists {
			continue
		}
		dl.NormalizeBasicAuth()
		out = append(out, dl)
	}
	return out
}

type ServerConfig struct {
	HTTP          int    `yaml:"http" json:"http"`
	Address       string `yaml:"address" json:"address"`
	Prefix        string `yaml:"prefix" json:"prefix"`
	Token         string `yaml:"token" json:"token"`
	AllowCORS     bool   `yaml:"allow-cors" json:"allowCors"`
	EnableOpenAPI bool   `yaml:"enable-openapi" json:"enableOpenapi"`
}

type LoggerConfig struct {
	HideFinishLog bool `yaml:"hide-finish-log" json:"hideFinishLog"`
}

type PersistConfig struct {
	BanLogsKeepDays   int  `yaml:"ban-logs-keep-days" json:"banLogsKeepDays"`
	BanList           bool `yaml:"banlist" json:"banlist"`
	VacuumIntervalDay int  `yaml:"vacuum-interval-days" json:"vacuumIntervalDays"`
}

type SQLiteConfig struct {
	ReadPoolSize int `yaml:"read-pool-size" json:"readPoolSize"`
}

type DatabaseConfig struct {
	Type     string       `yaml:"type" json:"type"` // sqlite, postgresql, mysql
	Path     string       `yaml:"path,omitempty" json:"path,omitempty"`
	Host     string       `yaml:"host,omitempty" json:"host,omitempty"`
	Port     int          `yaml:"port,omitempty" json:"port,omitempty"`
	Database string       `yaml:"database,omitempty" json:"database,omitempty"`
	Username string       `yaml:"username,omitempty" json:"username,omitempty"`
	Password string       `yaml:"password,omitempty" json:"password,omitempty"`
	SQLite   SQLiteConfig `yaml:"sqlite,omitempty" json:"sqlite,omitempty"`
}

type DownloaderSettings struct {
	ID            string          `yaml:"id,omitempty" json:"id"`
	Name          string          `yaml:"name" json:"name"`
	Type          string          `yaml:"type" json:"type"` // qbittorrent, qbittorrentee, transmission, deluge, biglybt, bitcomet, aria2next
	Endpoint      string          `yaml:"endpoint" json:"endpoint"`
	Username      string          `yaml:"username,omitempty" json:"username,omitempty"`
	Password      string          `yaml:"password,omitempty" json:"password,omitempty"`
	RPCURL        string          `yaml:"rpc-url,omitempty" json:"rpcUrl,omitempty"`
	BasicAuth     BasicAuthConfig `yaml:"basic-auth,omitempty" json:"basicAuth,omitempty"`
	BasicAuthUser string          `yaml:"basic-auth-user,omitempty" json:"basicAuthUser,omitempty"`
	BasicAuthPass string          `yaml:"basic-auth-pass,omitempty" json:"basicAuthPass,omitempty"`
	VerifySSL     bool            `yaml:"verify-ssl" json:"verifySsl"`
	IncrementBan  bool            `yaml:"increment-ban" json:"incrementBan"`
	UseShadowBan  bool            `yaml:"use-shadow-ban,omitempty" json:"useShadowBan,omitempty"`
	IgnorePrivate bool            `yaml:"ignore-private" json:"ignorePrivate"`
	TimeoutMillis int             `yaml:"timeout-millis,omitempty" json:"timeoutMillis,omitempty"`
	Paused        bool            `yaml:"paused,omitempty" json:"paused,omitempty"`
}

func (d *DownloaderSettings) NormalizeBasicAuth() {
	if d.BasicAuthUser == "" && d.BasicAuth.User != "" {
		d.BasicAuthUser = d.BasicAuth.User
	}
	if d.BasicAuthPass == "" && d.BasicAuth.Pass != "" {
		d.BasicAuthPass = d.BasicAuth.Pass
	}
}

// ProfileConfig mirrors PeerBanHelper's config/profile.yml.
type ProfileConfig struct {
	ConfigVersion            int          `yaml:"config-version" json:"configVersion"`
	CheckIntervalMillis      int64        `yaml:"check-interval" json:"checkInterval"`
	BanDurationMillis        int64        `yaml:"ban-duration" json:"banDuration"`
	IgnorePeersFromAddresses []string     `yaml:"ignore-peers-from-addresses" json:"ignorePeersFromAddresses"`
	Module                   ModuleConfig `yaml:"module" json:"module"`
}

func (p *ProfileConfig) CheckInterval() time.Duration {
	if p.CheckIntervalMillis <= 0 {
		return 5 * time.Second
	}
	return time.Duration(p.CheckIntervalMillis) * time.Millisecond
}

func (p *ProfileConfig) GlobalBanDuration() time.Duration {
	if p.BanDurationMillis <= 0 {
		return 14 * 24 * time.Hour
	}
	return time.Duration(p.BanDurationMillis) * time.Millisecond
}

type ModuleConfig struct {
	PeerIDBlacklist             PeerIDBlacklistConfig             `yaml:"peer-id-blacklist" json:"peerIdBlacklist"`
	ClientNameBlacklist         ClientNameBlacklistConfig         `yaml:"client-name-blacklist" json:"clientNameBlacklist"`
	IPBlackList                 IPBlackListConfig                 `yaml:"ip-address-blocker" json:"ipAddressBlocker"`
	IPBlackRuleList             IPBlackRuleListConfig             `yaml:"ip-address-blocker-rules" json:"ipAddressBlockerRules"`
	ProgressCheatBlocker        ProgressCheatBlockerConfig        `yaml:"progress-cheat-blocker" json:"progressCheatBlocker"`
	MultiDialingBlocker         MultiDialingBlockerConfig         `yaml:"multi-dialing-blocker" json:"multiDialingBlocker"`
	AutoRangeBan                AutoRangeBanConfig                `yaml:"auto-range-ban" json:"autoRangeBan"`
	IdleConnectionDosProtection IdleConnectionDosProtectionConfig `yaml:"idle-connection-dos-protection" json:"idleConnectionDosProtection"`
	AntiVampire                 AntiVampireConfig                 `yaml:"anti-vampire" json:"antiVampire"`
	PTRBlacklist                PTRBlacklistConfig                `yaml:"ptr-blacklist" json:"ptrBlacklist"`
	ExpressionRule              ExpressionRuleConfig              `yaml:"expression-engine" json:"expressionRule"`
	PeerNameBlackRuleList       PeerNameBlackRuleListConfig       `yaml:"peer-name-black-rule-list" json:"peerNameBlackRuleList"`
	BTN                         BTNModuleConfig                   `yaml:"btn" json:"btn"`
	ActiveMonitoring            ActiveMonitoringConfig            `yaml:"active-monitoring" json:"activeMonitoring"`
	PeerAnalyseService          PeerAnalyseServiceConfig          `yaml:"peer-analyse-service" json:"peerAnalyseService"`
}

type PeerIDBlacklistConfig struct {
	Enabled      bool     `yaml:"enabled" json:"enabled"`
	BanDuration  string   `yaml:"ban-duration" json:"banDuration"`
	BannedPeerID []string `yaml:"banned-peer-id" json:"bannedPeerId"`
}

type ClientNameBlacklistConfig struct {
	Enabled          bool     `yaml:"enabled" json:"enabled"`
	BanDuration      string   `yaml:"ban-duration" json:"banDuration"`
	BannedClientName []string `yaml:"banned-client-name" json:"bannedClientName"`
}

type IPBlackListConfig struct {
	Enabled     bool     `yaml:"enabled" json:"enabled"`
	BanDuration string   `yaml:"ban-duration" json:"banDuration"`
	IPs         []string `yaml:"ips" json:"ips"`
	Ports       []uint16 `yaml:"ports" json:"ports"`
	ASNs        []string        `yaml:"asns" json:"asns"`
	Regions     []string        `yaml:"regions" json:"regions"`
	Cities      []string        `yaml:"cities" json:"cities"`
	NetType     map[string]bool `yaml:"net-type" json:"netType"`
}

type PeerNameBlackRuleListConfig struct {
	Enabled       bool                   `yaml:"enabled" json:"enabled"`
	BanDuration   string                 `yaml:"ban-duration" json:"banDuration"`
	CheckInterval int64                  `yaml:"check-interval" json:"checkInterval"`
	Rules         IPRuleSubscriptionList `yaml:"rules" json:"rules"`
}

type BTNModuleConfig struct {
	Enabled     bool   `yaml:"enabled" json:"enabled"`
	BanDuration string `yaml:"ban-duration" json:"banDuration"`
}

type ActiveMonitoringConfig struct {
	Enabled                   bool                        `yaml:"enabled" json:"enabled"`
	DataRetentionTimeMillis   int64                       `yaml:"data-retention-time,omitempty" json:"dataRetentionTime,omitempty"`
	DataCleanupIntervalMillis int64                       `yaml:"data-cleanup-interval,omitempty" json:"dataCleanupInterval,omitempty"`
	TrafficMonitoring         TrafficMonitoringConfig     `yaml:"traffic-monitoring,omitempty" json:"trafficMonitoring,omitempty"`
	TrafficSlidingCapping     TrafficSlidingCappingConfig `yaml:"traffic-sliding-capping,omitempty" json:"trafficSlidingCapping,omitempty"`
}

type TrafficMonitoringConfig struct {
	Daily int64 `yaml:"daily" json:"daily"`
}

type TrafficSlidingCappingConfig struct {
	Enabled                 bool  `yaml:"enabled" json:"enabled"`
	MaxAllowedUploadTraffic int64 `yaml:"max-allowed-upload-traffic" json:"maxAllowedUploadTraffic"`
	MaxSpeed                int64 `yaml:"max-speed" json:"maxSpeed"`
	MinSpeed                int64 `yaml:"min-speed" json:"minSpeed"`
}

type PeerAnalyseServiceConfig struct {
	SessionAnalyse PeerAnalyseSubConfig `yaml:"session-analyse" json:"sessionAnalyse"`
	SwarmTracking  PeerAnalyseSubConfig `yaml:"swarm-tracking" json:"swarmTracking"`
	PeerRecording  PeerAnalyseSubConfig `yaml:"peer-recording" json:"peerRecording"`
}

type PeerAnalyseSubConfig struct {
	Enabled               bool  `yaml:"enabled" json:"enabled"`
	DataFlushInterval     int64 `yaml:"data-flush-interval" json:"dataFlushInterval"`
	CleanupInterval       int64 `yaml:"cleanup-interval" json:"cleanupInterval"`
	DataRetentionTime     int64 `yaml:"data-retention-time" json:"dataRetentionTime"`
	DataCleanupInterval   int64 `yaml:"data-cleanup-interval" json:"dataCleanupInterval"`
}

type IPBlackRuleListConfig struct {
	Enabled       bool                   `yaml:"enabled" json:"enabled"`
	BanDuration   string                 `yaml:"ban-duration" json:"banDuration"`
	CheckInterval int64                  `yaml:"check-interval" json:"checkInterval"`
	Rules         IPRuleSubscriptionList `yaml:"rules" json:"rules"`
}

// IPRuleSubscriptionList unmarshals both Java PBH's YAML map (`id: {enabled, name, url}`)
// and Go/JSON slice formats (`[{id, enabled, name, url}]`).
type IPRuleSubscriptionList []IPRuleSubscriptionItem

func (l *IPRuleSubscriptionList) UnmarshalYAML(value *yaml.Node) error {
	if value.Kind == yaml.SequenceNode {
		var items []IPRuleSubscriptionItem
		if err := value.Decode(&items); err != nil {
			return err
		}
		*l = items
		return nil
	}
	if value.Kind == yaml.MappingNode {
		items := make([]IPRuleSubscriptionItem, 0, len(value.Content)/2)
		for i := 0; i+1 < len(value.Content); i += 2 {
			var item IPRuleSubscriptionItem
			if err := value.Content[i+1].Decode(&item); err != nil {
				return err
			}
			if item.ID == "" {
				item.ID = value.Content[i].Value
			}
			items = append(items, item)
		}
		*l = items
		return nil
	}
	return nil
}

type IPRuleSubscriptionItem struct {
	ID      string `yaml:"id" json:"id"`
	Name    string `yaml:"name" json:"name"`
	URL     string `yaml:"url" json:"url"`
	Enabled bool   `yaml:"enabled" json:"enabled"`
}

type ProgressCheatBlockerConfig struct {
	Enabled                 bool    `yaml:"enabled" json:"enabled"`
	BanDuration             string  `yaml:"ban-duration" json:"banDuration"`
	MinimumSize             int64   `yaml:"minimum-size" json:"minimumSize"`
	MaximumDifference       float64 `yaml:"maximum-difference" json:"maximumDifference"`
	RewindMaximumDifference float64 `yaml:"rewind-maximum-difference" json:"rewindMaximumDifference"`
	BlockExcessiveClients   bool    `yaml:"block-excessive-clients" json:"blockExcessiveClients"`
	ExcessiveThreshold      float64 `yaml:"excessive-threshold" json:"excessiveThreshold"`
	MaxWaitDurationMillis   int64   `yaml:"max-wait-duration" json:"maxWaitDuration"`
	FastPCBTestPercentage   float64 `yaml:"fast-pcb-test-percentage" json:"fastPcbTestPercentage"`
	IPV4PrefixLength        int     `yaml:"ipv4-prefix-length" json:"ipv4PrefixLength"`
	IPV6PrefixLength         int     `yaml:"ipv6-prefix-length" json:"ipv6PrefixLength"`
	BanDelayWindowMillis     int64   `yaml:"ban-delay-window" json:"banDelayWindow"`
	EnablePersist            bool    `yaml:"enable-persist" json:"enablePersist"`
	PersistDurationMillis    int64   `yaml:"persist-duration" json:"persistDuration"`
	FastPCBTestBlockDuration                 int64   `yaml:"fast-pcb-test-block-duration" json:"fastPcbTestBlockDuration"`
	BlockAbnormalColdStartClient             bool    `yaml:"block-abnormal-cold-start-client" json:"blockAbnormalColdStartClient"`
	BlockAbnormalColdStartClientThreshold    float64 `yaml:"block-abnormal-cold-start-client-threshold" json:"blockAbnormalColdStartClientThreshold"`
	BlockAbnormalColdStartClientMinSize      int64   `yaml:"block-abnormal-cold-start-client-min-torrent-size" json:"blockAbnormalColdStartClientMinTorrentSize"`
}

type MultiDialingBlockerConfig struct {
	Enabled            bool   `yaml:"enabled" json:"enabled"`
	BanDuration        string `yaml:"ban-duration" json:"banDuration"`
	SubnetMaskLength   int    `yaml:"subnet-mask-length" json:"subnetMaskLength"`
	SubnetMaskV6Length int    `yaml:"subnet-mask-v6-length" json:"subnetMaskV6Length"`
	TolerateNumIPs     int    `yaml:"tolerate-num-ips" json:"tolerateNumIps"`
	TolerateNumIPv4    int    `yaml:"tolerate-num-ipv4" json:"tolerateNumIpv4"`
	TolerateNumIPv6    int    `yaml:"tolerate-num-ipv6" json:"tolerateNumIpv6"`
	CacheLifespanSec   int    `yaml:"cache-lifespan" json:"cacheLifespan"`
	KeepHunting        bool   `yaml:"keep-hunting" json:"keepHunting"`
	KeepHuntingTimeSec int64  `yaml:"keep-hunting-time" json:"keepHuntingTime"`
}

type AutoRangeBanConfig struct {
	Enabled     bool   `yaml:"enabled" json:"enabled"`
	BanDuration string `yaml:"ban-duration" json:"banDuration"`
	IPV4Prefix  int    `yaml:"ipv4" json:"ipv4"`
	IPV6Prefix  int    `yaml:"ipv6" json:"ipv6"`
	Threshold   int    `yaml:"threshold" json:"threshold"`
}

type IdleConnectionDosProtectionConfig struct {
	Enabled                   bool    `yaml:"enabled" json:"enabled"`
	BanDuration               string  `yaml:"ban-duration" json:"banDuration"`
	MaxAllowedIdleTimeMillis  int64   `yaml:"max-allowed-idle-time" json:"maxAllowedIdleTime"`
	IdleSpeedThreshold        int64   `yaml:"idle-speed-threshold" json:"idleSpeedThreshold"`
	MinStatusChangePercentage float64 `yaml:"min-status-change-percentage" json:"minStatusChangePercentage"`
	ResetOnStatusChange       bool    `yaml:"reset-on-status-change" json:"resetOnStatusChange"`
	ProtectMode               int     `yaml:"protect-mode" json:"protectMode"`
	MinStatusChangeSpeedBytes int64   `yaml:"min-status-change-speed,omitempty" json:"minStatusChangeSpeed,omitempty"`
}

type AntiVampirePresetToggle struct {
	Enabled bool `yaml:"enabled" json:"enabled"`
}

type AntiVampirePresetsConfig struct {
	Xunlei AntiVampirePresetToggle `yaml:"xunlei" json:"xunlei"`
}

type AntiVampireConfig struct {
	Enabled     bool                     `yaml:"enabled" json:"enabled"`
	BanDuration string                   `yaml:"ban-duration" json:"banDuration"`
	Presets     AntiVampirePresetsConfig `yaml:"presets" json:"presets"`
}

type PTRBlacklistConfig struct {
	Enabled     bool     `yaml:"enabled" json:"enabled"`
	BanDuration string   `yaml:"ban-duration" json:"banDuration"`
	PTRRules    []string `yaml:"ptr-rules" json:"ptrRules"`
}

type ExpressionRuleConfig struct {
	Enabled     bool               `yaml:"enabled" json:"enabled"`
	BanDuration string             `yaml:"ban-duration" json:"banDuration"`
	Scripts     []ExpressionScript `yaml:"scripts" json:"scripts"`
}

type ExpressionScript struct {
	Name    string `yaml:"name" json:"name"`
	Enabled bool   `yaml:"enabled" json:"enabled"`
	Source  string `yaml:"source" json:"source"`
}

func DefaultMainConfig() *MainConfig {
	return &MainConfig{
		ConfigVersion: CurrentConfigVersion,
		Language:      "default",
		GUI:           "auto",
		Server: ServerConfig{
			HTTP:    9898,
			Address: "0.0.0.0",
			Prefix:  "http://127.0.0.1:9898",
		},
		Persist: PersistConfig{
			BanLogsKeepDays:   180,
			BanList:           true,
			VacuumIntervalDay: 60,
		},
		Database: DatabaseConfig{
			Type: "sqlite",
		},
		AutoSTUN: AutoSTUNConfig{
			Enabled:    false,
			STUNServer: "stun.l.google.com:19302",
		},
	}
}

func DefaultProfileConfig() *ProfileConfig {
	return &ProfileConfig{
		ConfigVersion:       CurrentProfileVersion,
		CheckIntervalMillis: 5000,
		BanDurationMillis:   1209600000,
		IgnorePeersFromAddresses: []string{
			"10.0.0.0/8",
			"172.16.0.0/12",
			"192.168.0.0/16",
			"fc00::/7",
			"100.64.0.0/10",
			"169.254.0.0/16",
			"127.0.0.0/8",
			"fe80::/10",
		},
		Module: ModuleConfig{
			PeerIDBlacklist: PeerIDBlacklistConfig{
				Enabled:     true,
				BanDuration: "259200000",
				BannedPeerID: []string{
					`{"method":"STARTS_WITH","content":"-hp"}`,
					`{"method":"STARTS_WITH","content":"-xm"}`,
					`{"method":"STARTS_WITH","content":"-dt"}`,
					`{"method":"CONTAINS","content":"-rn0.0.0"}`,
					`{"method":"STARTS_WITH","content":"-sd"}`,
					`{"method":"STARTS_WITH","content":"-xf"}`,
					`{"method":"STARTS_WITH","content":"-qd"}`,
					`{"method":"STARTS_WITH","content":"-bn"}`,
					`{"method":"STARTS_WITH","content":"-dl"}`,
					`{"method":"STARTS_WITH","content":"-ts"}`,
					`{"method":"STARTS_WITH","content":"-fg"}`,
					`{"method":"STARTS_WITH","content":"-tt"}`,
					`{"method":"STARTS_WITH","content":"-nx"}`,
					`{"method":"CONTAINS","content":"cacao"}`,
					`{"method":"EQUALS","content":"Unknown"}`,
					`{"method":"EQUALS","content":"未知"}`,
				},
			},
			ClientNameBlacklist: ClientNameBlacklistConfig{
				Enabled:     true,
				BanDuration: "259200000",
				BannedClientName: []string{
					`{"method":"STARTS_WITH","content":"hp/torrent"}`,
					`{"method":"STARTS_WITH","content":"dt/torrent"}`,
					`{"method":"STARTS_WITH","content":"xm/torrent"}`,
					`{"method":"STARTS_WITH","content":"xfplay"}`,
					`{"method":"CONTAINS","content":"flashget"}`,
					`{"method":"CONTAINS","content":"qqdownload"}`,
					`{"method":"STARTS_WITH","content":"pcdn-filler"}`,
				},
			},
			IPBlackList: IPBlackListConfig{
				Enabled:     true,
				BanDuration: "default",
			},
			IPBlackRuleList: IPBlackRuleListConfig{
				Enabled:       true,
				BanDuration:   "default",
				CheckInterval: 14400000,
			},
			ProgressCheatBlocker: ProgressCheatBlockerConfig{
				Enabled:                 true,
				BanDuration:             "2592000000",
				MinimumSize:             50_000_000,
				MaximumDifference:       0.1,
				RewindMaximumDifference: 0.07,
				BlockExcessiveClients:   true,
				ExcessiveThreshold:      1.5,
				FastPCBTestPercentage:   0.1,
				IPV4PrefixLength:        32,
				IPV6PrefixLength:        56,
			},
			MultiDialingBlocker: MultiDialingBlockerConfig{
				Enabled:            true,
				BanDuration:        "default",
				SubnetMaskLength:   24,
				SubnetMaskV6Length: 56,
				TolerateNumIPs:     3,
				TolerateNumIPv4:    2,
				TolerateNumIPv6:    5,
				CacheLifespanSec:   86400,
				KeepHunting:        false,
				KeepHuntingTimeSec: 2592000,
			},
			AutoRangeBan: AutoRangeBanConfig{
				Enabled:     true,
				BanDuration: "default",
				IPV4Prefix:  30,
				IPV6Prefix:  48,
				Threshold:   3,
			},
			IdleConnectionDosProtection: IdleConnectionDosProtectionConfig{
				Enabled:                   false,
				BanDuration:               "900000",
				MaxAllowedIdleTimeMillis:  300000,
				IdleSpeedThreshold:        64,
				MinStatusChangePercentage: 0.001,
				ResetOnStatusChange:       true,
				ProtectMode:               0,
			},
			AntiVampire: AntiVampireConfig{
				Enabled:     true,
				BanDuration: "14400000",
				Presets: AntiVampirePresetsConfig{
					Xunlei: AntiVampirePresetToggle{Enabled: true},
				},
			},
			PTRBlacklist: PTRBlacklistConfig{
				Enabled:     false,
				BanDuration: "default",
			},
			ExpressionRule: ExpressionRuleConfig{
				Enabled:     true,
				BanDuration: "default",
			},
		},
	}
}

func ParseDurationOrDefault(raw string, fallback time.Duration) time.Duration {
	if raw == "" || raw == "default" {
		return fallback
	}
	if ms, err := strconv.ParseInt(raw, 10, 64); err == nil && ms > 0 {
		return time.Duration(ms) * time.Millisecond
	}
	if d, err := time.ParseDuration(raw); err == nil && d > 0 {
		return d
	}
	return fallback
}

// resolveConfigPath matches Java PBH's <data>/config/<filename> layout first,
// falling back to <data>/<filename> if present, and creating under <data>/config/.
func resolveConfigPath(dataDir, filename string) string {
	javaPath := filepath.Join(dataDir, "config", filename)
	if _, err := os.Stat(javaPath); err == nil {
		return javaPath
	}
	rootPath := filepath.Join(dataDir, filename)
	if _, err := os.Stat(rootPath); err == nil {
		return rootPath
	}
	return javaPath
}

func releaseDefaultFile(path string, raw []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, raw, 0o644)
}

func LoadOrCreateMain(dataDir string) (*MainConfig, error) {
	path := resolveConfigPath(dataDir, "config.yml")
	cfg := DefaultMainConfig()
	data, err := os.ReadFile(path)
	if os.IsNotExist(err) {
		if err := releaseDefaultFile(path, DefaultConfigYAML); err != nil {
			return nil, err
		}
		data = DefaultConfigYAML
	} else if err != nil {
		return nil, fmt.Errorf("read config.yml: %w", err)
	}
	if err := yaml.Unmarshal(data, cfg); err != nil {
		return nil, fmt.Errorf("parse config.yml: %w", err)
	}
	return cfg, nil
}

func LoadOrCreateProfile(dataDir string) (*ProfileConfig, error) {
	path := resolveConfigPath(dataDir, "profile.yml")
	cfg := DefaultProfileConfig()
	data, err := os.ReadFile(path)
	if os.IsNotExist(err) {
		if err := releaseDefaultFile(path, DefaultProfileYAML); err != nil {
			return nil, err
		}
		data = DefaultProfileYAML
	} else if err != nil {
		return nil, fmt.Errorf("read profile.yml: %w", err)
	}
	if err := yaml.Unmarshal(data, cfg); err != nil {
		return nil, fmt.Errorf("parse profile.yml: %w", err)
	}
	return cfg, nil
}

func SaveYAML(path string, v any) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	out, err := yaml.Marshal(v)
	if err != nil {
		return err
	}
	return os.WriteFile(path, out, 0o644)
}

// SaveMainConfig marshals and writes MainConfig to disk atomically.
func SaveMainConfig(path string, cfg *MainConfig) error {
	if path == "" || cfg == nil {
		return nil
	}
	b, err := yaml.Marshal(cfg)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, b, 0o600)
}

// SaveProfileConfig marshals and writes ProfileConfig to disk atomically.
func SaveProfileConfig(path string, cfg *ProfileConfig) error {
	if path == "" || cfg == nil {
		return nil
	}
	b, err := yaml.Marshal(cfg)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, b, 0o600)
}
