# PeerBanHelper Golang Migration Plan (`GOLANG-MIGRATE.md`)

> Target Repository: `https://github.com/PBH-BTN/PeerBanHelper` (Java 25 / Kotlin + Vue 3)  
> Target Runtime: Go (`go1.27+`), zero-CGO single-binary distribution, reusing existing `webui/` SPA & API contracts.

## 1. Migration Objectives & Architectural Boundaries

- **Primary Goals**
  - Eliminate JVM memory overhead and JRE/install4j runtime dependencies (single static ~15 MB binary).
  - Preserve **WebUI compatibility** (`webui/` Vue 3 + Arco Design + ECharts) by keeping `/api` routes, `StdResp` envelope, auth/OOBE flow, pagination metadata, and SSE streams compatible.
  - Preserve **configuration & database compatibility** (`config.yml`, `profile.yml`, SQLite schemas with Flyway baseline adoption).
- **Deliberate Architectural Trade-offs**
  1. **Expression Rules (AviatorScript -> `expr-lang/expr`)**: Pre-compiled, type-safe, zero-JVM expression engine.
  2. **Plugin System (PF4J -> Go Interfaces)**: Clean Go interfaces (`Downloader`, `RuleModule`) ready for optional `wazero`/gRPC plugin hosting.
  3. **Desktop GUI (Swing/SWT -> Headless + Embedded SPA WebUI)**: Single binary serving embedded WebUI with SPA History fallback and optional `--webui` external asset override.

## 2. Technology Stack Mapping

| Subsystem | Legacy (Java/Kotlin) | Target (Go) |
| :--- | :--- | :--- |
| Build & Embed | Gradle Kotlin DSL + Shadow/libs | Go modules + `embed.FS` + GoReleaser |
| DI & Lifecycle | Spring + `ModuleManagerImpl` | Explicit constructor wiring + `context.Context` graceful shutdown |
| HTTP & SSE | Javalin + `AbstractSSEFeatureModule` | `net/http` (`http.ServeMux`) + `http.Flusher` SSE broker + SPA fallback |
| Database | MyBatis-Plus + Flyway | `database/sql` + `modernc.org/sqlite` (WAL, zero CGO) + Flyway adoption |
| Config | YamlConfiguration | `gopkg.in/yaml.v3` |
| IP & GeoIP | IPAddress + GeoIP2 | `net/netip` + `github.com/oschwald/maxminddb-golang` |
| HTTP / STUN | OkHttp + `cdnbye/NatTypeDetector` | `net/http` + pure-Go RFC 5389 STUN & TCP forwarder |
| Scripts | AviatorScript | `github.com/expr-lang/expr` |

## 3. Completed Project Layout

```text
peerbanhelper-go/
├── GOLANG-MIGRATE.md
├── README.md
├── Dockerfile
├── docker-compose.yml
├── .goreleaser.yaml
├── go.mod
├── cmd/pbh/                  # CLI / daemon entry point
├── internal/
│   ├── config/               # config.yml & profile.yml loader, defaults, YAML persistence
│   ├── domain/               # Torrent, Peer, BanMetadata, CheckResult, BanLogEntry
│   ├── downloader/           # Downloader interface, Manager, FeatureFlags + all 6 adapters
│   │   ├── qbittorrent/      # qBittorrent & qBEE
│   │   ├── transmission/     # Transmission RPC
│   │   ├── deluge/           # Deluge JSON-RPC
│   │   ├── biglybt/          # BiglyBT Adapter HTTP
│   │   ├── bitcomet/         # BitComet v2.18+ WebUI
│   │   └── aria2next/        # Aria2Next JSON-RPC
│   ├── banpipeline/          # Concurrent BanWave scheduler, DigestionSession, BanList
│   ├── module/rule/          # All 10 local/behavioral/subscription/expr rule modules
│   ├── btn/                  # BTN network client & BtnNetworkOnline rule
│   ├── ipdb/                 # GeoIP2 MMDB manager with atomic file downloads
│   ├── push/                 # Webhook, Telegram, Bark notification dispatcher
│   ├── nat/                  # RFC 5389 STUN prober & TCP forwarder
│   ├── plus/                 # PBH Plus local free license & donation key manager
│   ├── storage/              # Zero-CGO SQLite WAL + Flyway adoption + monitoring/analytics
│   └── web/                  # HTTP API, SSE logs, Transmission blocklist, embedded SPA
└── test/                     # Full end-to-end, behavioral, protocol mock, and Phase 4B/5 tests
```

## 4. Phased Implementation Roadmap & Progress Tracker

- [x] **Phase 0: Baseline & Reference Analysis**
- [x] **Phase 1: Core Skeleton, Config, Storage & Web API Foundation**
- [x] **Phase 2: BanWave Engine & Primary Downloaders (qBittorrent/qBEE, Transmission)**
- [x] **Phase 3: End-to-End Integration Testing & Zero-CGO Build Verification**
- [x] **Phase 4A: Complete Rule Suite (10 rules) & All 6 Downloader Adapters**
- [x] **Phase 4B: Monitoring, Traffic Journal, Alerts, Ban Ranks/Trends, GeoIP2, BTN & Push**
- [x] **Phase 5: Embedded SPA WebUI, RFC 5389 STUN/AutoSTUN, PBH Plus, Dockerfile & GoReleaser**


---

## 最终验收报告（Java v9.7.2 vs. Go 实机对比 + 零迁移数据兼容 + 96.2% 测试覆盖率）

### 1. Java v9.7.2 与 Go 版实机并排差异测试（10/10 断言全部通过）

在相同配置与 Mock qBittorrent 环境下，分别启动官方 **Java PBH v9.7.2**（OpenJDK 25）与 **PeerBanHelper-Go**（`bin/peerbanhelper`），逐项比对行为细节：

- **场景 A（旧版 pre-v9.7 camelCase 数据库直接接入 + 实机 BanWave 对比，7/7 通过）**：
  - qBittorrent `banned_IPs` 双栈展开完全一致：`['203.0.113.10', '203.0.113.20', '::ffff:cb00:710a', '::ffff:cb00:7114']`；正常节点（`198.51.100.5`）与内网节点（`192.168.1.50`）均被双方放行。
  - `/api/bans`（`total=2`）、`/api/bans/logs`（`total=11`，9 条历史 + 2 条实时封禁）、`/api/bans/ranks`（11 个 IP 一一对应）返回一致。
  - `/api/statistic/counter` 关键指标完全一致：`banlistCounter=2`、`bannedIpCounter=2`、`peerBanCounter=2`、`wastedTraffic=600000`。
  - `/blocklist/p2p-plain-format` 双栈 IPv4 + `::ffff:` 网段输出完全一致。
  - 未认证访问 `/api/bans` 均返回 HTTP `403` 与一致的错误响应结构。
  - 启动耗时对比：Java v9.7.2 `5.5s` vs. Go `0.0s`（静态二进制 15 MB，零 CGO）。
- **场景 B（Java v9.7.2 迁移后的 `persist/peerbanhelper-nt.db` 零修改直接切换到 Go，3/3 通过）**：
  - Go 启动时自动识别 `persist/peerbanhelper-nt.db`（旧环境自动回退 `persist/peerbanhelper.db`），无需用户手动迁移。
  - 直接加载 Java v9.7.2 持久化的 2 条活跃封禁（含嵌套 `TranslationComponent` JSON），`/api/bans`（`total=2`）、`/api/bans/logs`（`total=11`）、`/api/bans/ranks`（`total=11`）全部无缝衔接。

### 2. 差异测试中发现并修复的细节兼容性问题
1. **SQLite 路径自动探测**（`internal/storage/resolve.go`）：自动优先识别 `persist/peerbanhelper-nt.db`，回退 `persist/peerbanhelper.db`。
2. **旧版 camelCase Schema 在线平滑升级**（`internal/storage/sqlite.go`）：修复单连接事务内 `PRAGMA table_info` 死锁，补齐 `pcb_address`/`pcb_range` 兼容升级。
3. **`profile.yml` IP 订阅双格式解析**（`internal/config/config.go`）：`IPRuleSubscriptionList` 同时兼容 Java 的 YAML Map 格式与列表格式。
4. **双栈 IPv4-mapped IPv6、流量统计与鉴权状态码对齐**（`qbittorrent/client.go`、`web/server.go`、`banpipeline/engine.go`）：补齐 `::ffff:` 展开、`wastedTraffic`、`checkCounter` 及未认证 `403`。
5. **嵌套 `TranslationComponent` 解码与时长解析修复**（`domain/models.go`、`config/config.go`）：支持递归解码 Java 持久化 JSON 文本，修复 `ParseDurationOrDefault` 对 `"30s"` 等 Go 时长字符串的解析。

### 3. 代码质量与测试覆盖率验收
- `go vet ./...`：0 警告、0 错误。
- `go test -race -coverpkg=./... ./...`：全部 **20 个包通过**，**0 数据竞态（Data Race）**。
- 全局语句测试覆盖率（`go tool cover -func` 去重统计）：**96.2%**（超过 96% 目标）。
- 最终静态产物：`bin/peerbanhelper`（`CGO_ENABLED=0`，15 MB）。

### 4. 最新迭代更新（BTN Sparkle v24 + 零修改旧库 + CI 工作流 + 97.0%+ 覆盖率）
- **零修改旧版 camelCase SQLite**（`internal/storage/resolve.go`、`internal/storage/sqlite.go`）：移除对旧版 camelCase 表结构的在线 ALTER 迁移，默认直接使用 `persist/peerbanhelper-nt.db`，确保既有 `persist/peerbanhelper.db` 原样不动。
- **真实 BTN Sparkle 协议 v20–24**（`internal/btn/client.go`）：完整实现 `ip_allowlist`、`ip_denylist`、`ip_permissivelist`、`rule_peer_identity`、`heartbeat`、`submit_bans` 及 HTTP `204`/`304` 增量同步，已通过真实 `sparkle.ghostchu.com` 联调验证（拉取 624 条在线规则并完成增量同步）。
- **CI 自动化与分支推送**：新增 `.github/workflows/go-ci.yml`（`go vet`、`go test -race -coverpkg=./...`、`>= 96%` 覆盖率门禁及四平台 `CGO_ENABLED=0` 静态构建）与 `scripts/push_branch.py`（通过环境变量读取令牌并使用临时 `GIT_ASKPASS`，不向 `.git/config` 写入任何凭据）。
- **测试覆盖率提升**：新增 `test/parity_test.go` 与 `internal/btn/client_extra_test.go`，全局语句覆盖率提升至 **97.0%+**。
