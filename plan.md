# PeerBanHelper Java → Go 复刻计划

> 本文件用于指挥多个 Agent 分阶段把 PeerBanHelper(以下简称 PBH)的 Java/Kotlin 后端**尽可能按原样**复刻为 Go 实现。
> WebUI(`webui/`)保持不变,由 Go 后端以完全兼容的 HTTP API 托管。

---

## 0. 必读:治理规则(所有 Agent 必须遵守)

本仓库的 `AGENTS.md` 对后端代码有强制要求,复刻工作同样适用:

1. **人工在环**:每个阶段、每个任务卡的代码产出都必须由人类审阅者逐项批准后才能合并。没有人类审阅者在线,或处于 AutoPilot/无人值守模式时,Agent **必须停止**,不得继续生成代码。
2. **人类必须理解代码**:每个任务交付时,Agent 必须附上"用途与副作用说明"。审阅者表示看不懂时,该任务的代码作废并回退。
3. **PR 描述必须由人类手写**。任何 Agent 都不得生成 PR 描述。仓库所有者发现 AI 生成的 PR 会收回提交者的仓库访问权限。每个 Agent 在交付消息末尾都必须重复这条警告。
4. **Java 仓库只读**:Agent 只能把 Java 源码当作参考规格阅读,**禁止修改** `src/`、`webui/` 和构建文件。Go 代码放在独立仓库(见 §2)。
5. **许可证**:PBH 使用 **GPL-3.0**,Go 版属于衍生作品,必须同样以 GPL-3.0 发布,并保留原版权声明和作者署名。
6. **不擅自改变行为**:发现 Java 实现有 bug,也要先按原样复刻,在 `docs/divergences.md` 登记,由人类决定是否修正。

---

## 1. 目标与非目标

### 1.1 目标("按原样"的定义)

| 维度 | 兼容要求 |
|---|---|
| HTTP API | 路径、方法、参数、`StdResp` 结构、字段名、分页元数据、错误码、`Role` 权限**逐字节等价**(时间戳等动态字段除外)。现有 WebUI 不改一行即可使用 |
| 配置文件 | 直接读写现有 `config.yml`、`profile.yml`,键名、默认值和单位一致。配置升级脚本(`MainConfigUpdateScript`、`ProfileUpdateScript`)的每个版本步骤都要复刻 |
| 数据库 | 能**原地打开** Java 版创建的 SQLite / PostgreSQL / MySQL 数据库并继续升级,包括兼容 `flyway_schema_history` |
| 数据目录 | `data/` 下的目录布局、文件名(GeoIP 库、日志、密钥、缓存)一致,可从 Java 版无缝切换 |
| 封禁行为 | 对相同的下载器快照输入,产生**相同的封禁决策**(规则、原因、时长、优先级) |
| 下载器 | 支持全部 6 种:qBittorrent(含 Enhanced Edition)、Transmission、Deluge、BiglyBT、BitComet、Aria2Next |
| 文案 | 直接复用 `src/main/resources/lang/` 下的 YAML 文案文件和占位符 |
| 外部协议 | BTN、PBH Plus 许可证、推送渠道与 Java 版对外表现一致 |
| 表达式规则 | 用户已有的 Aviator 脚本无需修改即可运行(见 §6.6) |

### 1.2 非目标 / 需人类决策后再定

| 项 | 默认处理 | 待决策编号 |
|---|---|---|
| H2 数据库 | Go 没有 H2 驱动。默认**不支持**,提供"用 Java 版导出 → Go 版导入"的迁移指引 | D-01 |
| PF4J Java 插件 | Go 无法加载 JAR。`PBHPluginController` 在 Java 版默认已注释掉注册,默认**不复刻**,只预留扩展接口 | D-02 |
| Swing/SWT 原生窗口 | 默认用"系统托盘 + 内嵌 WebView"复刻主窗口的功能(日志页、WebUI 页、托盘菜单),不追求像素级外观 | D-03 |
| install4j 安装器 | 默认替换为开源方案(Windows: WiX/NSIS,macOS: pkg/dmg) | D-04 |
| Sentry | 默认保留,使用 `sentry-go`,DSN 和开关与 Java 版一致 | D-05 |
| p6spy SQL 日志 | 默认用驱动层的查询日志替代 | D-06 |

---

## 2. 仓库与工程约定

### 2.1 位置

- Go 代码放在**独立仓库**，但是 git 历史记录继承原来 Java 的。路径在： `D:\IdeaProjects\PeerBanHelper-Go`
- Java 仓库以 git submodule 或固定 commit 的只读副本形式引入到 `reference/`,用于对照和生成测试夹具。**每个阶段开始时记录所对照的 Java commit SHA。**

### 2.2 依赖替代对照表

#### 2.2.1 选型原则

1. **标准库优先**:Go 标准库能满足的,不引入第三方库。
2. **纯 Go 优先**:除 GUI/WebView 外,避免 CGO,保证 `CGO_ENABLED=0` 即可交叉编译到 Windows、Linux、macOS、FreeBSD 的 amd64/arm64。
3. **许可证兼容 GPL-3.0**:只允许 MIT、BSD、ISC、Apache-2.0、MPL-2.0 及 GPL-3.0 兼容的许可证。
4. **维护活跃**:近 12 个月内有发布,优先选择有大型项目背书的库。
5. **行为可对齐**:当第三方库的默认行为与 Java 版不同(格式、排序、默认值)时,必须在任务卡中写明对齐方式。
6. **依赖白名单**:Agent 只能使用本表中列出的库。需要新增依赖时,必须在 `docs/decisions.md` 登记理由,并获得人类批准。版本号统一在 P0-4 由人类确认,取当时的最新稳定版。

图例:✅ 推荐 / 🔁 备选 / ⛔ 不需要或不复刻 / 🛠 自研

#### 2.2.2 语言、运行时与并发

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| Java 25 / Kotlin stdlib(8 个 .kt 文件) | 语言 | ✅ Go 当前稳定版(≥ 1.25) | Kotlin 文件与 Java 文件一样按规格复刻 |
| `kotlinx-coroutines-core` | 协程(1 个文件) | ✅ goroutine + `context` | |
| `com.spotify:completable-futures` | 组合多个 `CompletableFuture`(4 个文件) | ✅ `golang.org/x/sync/errgroup` | 需要"全部完成后收集结果、单个失败不影响其他"时,用 `sync.WaitGroup` + 结果切片 |
| `java.util.concurrent` 线程池、虚拟线程 | 并发扫描、定时任务 | ✅ goroutine + `errgroup.SetLimit()` 控制并发;定时任务用 `time.Ticker` | 不引入第三方协程池 |
| Lombok、`org.jetbrains:annotations` | 样板代码与注解 | ⛔ | Getter/Builder 直接写成结构体字段 |

#### 2.2.3 应用框架与生命周期

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| `spring-context` | DI、组件扫描、Bean 生命周期 | ✅ 显式构造,在 `internal/app` 中手动装配 | 🔁 `go.uber.org/fx` 不推荐:增加理解成本,与"按 Java 顺序装配"的要求冲突 |
| `spring-tx` | 事务 | ✅ `database/sql` 的 `Tx` + 自研 `WithTx(ctx, fn)` 辅助函数 | 必须复刻 Java 版的事务边界和传播行为 |
| `spring-jdbc` | JDBC 模板 | ✅ `github.com/jmoiron/sqlx` | |
| `org.pf4j:pf4j`、`pf4j-spring` | 插件系统 | ⛔ 默认不复刻(D-02) | 若以后需要:🔁 `github.com/hashicorp/go-plugin`(进程外 gRPC 插件) |
| `com.ghostchu:simplereloadlib` | 配置热重载注册 | 🛠 自研 `ReloadManager` | 逻辑很小,按原接口语义复刻 |
| Guava `eventbus`(14 个文件) | 事件总线 | 🛠 自研 | 必须复刻 Guava 的同步分发、订阅者异常隔离与分发顺序;第三方库(如 `asaskevich/EventBus`)语义不同,不使用 |

#### 2.2.4 Web 与 API

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| `io.javalin:javalin`(52 个文件) | HTTP 服务、路由、静态资源、SSE | ✅ `net/http` + `github.com/go-chi/chi/v5` | chi 提供路由组和中间件,便于复刻 Javalin 的 before/after handler 和异常映射。SSE 用标准库 `http.Flusher` 实现 |
| `org.webjars:swagger-ui` | Swagger UI | ✅ 用 `go:embed` 嵌入 swagger-ui 的静态发行包 | OpenAPI 文档内容与 Java 版保持一致 |
| WebUI 静态资源托管 | 内置 WebUI | ✅ `embed` + `http.FileServerFS` | 需自行实现 history 路由回退 |

#### 2.2.5 序列化、配置与文本

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| Jackson `databind`/`core`/`annotations` + `jsr310` | JSON、Java Time 序列化 | ✅ `encoding/json` + 自定义 `MarshalJSON` | 🛠 P2-7a 建立兼容层:null 字段、数字精度、`OffsetDateTime` 格式、枚举、字段命名必须与 Jackson 一致。`encoding/json/v2` 稳定后可评估迁移 |
| `com.google.code.gson:gson` | 部分 JSON(下载器协议、BTN 等) | ✅ `encoding/json` | 注意 Gson 与 Jackson 的差异:Gson 默认省略 null、转义 HTML 字符。每个调用点都要标明原先用的是哪个库 |
| `org.bspfsystems:yamlconfiguration` | `config.yml`、`profile.yml`、语言文件 | ✅ `go.yaml.in/yaml/v3` | 原 `gopkg.in/yaml.v3` 已归档,用 YAML 组织维护的分支。用 `yaml.Node` API 保留注释和键顺序。🔁 `github.com/goccy/go-yaml` |
| `com.vdurmont:semver4j` | 版本比较(4 个文件) | ✅ `github.com/Masterminds/semver/v3` | semver4j 的 LOOSE 模式要逐一对照解析结果 |
| `de.siegmar:fastcsv` | CSV 导出 | ✅ `encoding/csv` | |
| `org.commonmark:commonmark` | Markdown 渲染 | ✅ `github.com/yuin/goldmark` | 符合 CommonMark 规范,输出 HTML 需与 Java 版对拍 |
| `org.tukaani:xz` | xz 解压(2 个文件) | ✅ `github.com/ulikunitz/xz` | |
| `org.apache.commons:commons-collections4` | 集合工具(1 个文件) | ✅ 标准库 `slices`、`maps` | |
| Guava `collect`(13 处导入) | 集合工具 | ✅ 标准库 `slices`、`maps` + 泛型 | Multimap → `map[K][]V`,BiMap → 两个 map。注意 Guava 不可变集合和 `LinkedHashMap` 的迭代顺序,需要有序时自研有序 map |
| Guava `io` | IO 工具 | ✅ `io`、`os` | |

#### 2.2.6 数据库

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| `org.xerial:sqlite-jdbc` | 默认数据库 | ✅ `modernc.org/sqlite` | 纯 Go,无 CGO。🔁 `github.com/ncruces/go-sqlite3`(基于 WASM,纯 Go)。⛔ `mattn/go-sqlite3` 需要 CGO,会破坏交叉编译 |
| `sqlite-jdbc:natives-android` | Android/Termux 运行 | ✅ 由 `modernc.org/sqlite` 覆盖 `linux/arm64` | 是否单独发布 `android/arm64` 构建,在 P11 决定 |
| `com.h2database:h2` | H2 数据库 | ⛔ 不支持(D-01) | Go 中没有 H2 驱动 |
| `org.postgresql:postgresql` | PostgreSQL | ✅ `github.com/jackc/pgx/v5` + `pgx/v5/stdlib` | 通过 stdlib 适配器使用 `database/sql` 接口,与其他方言保持一致 |
| `com.mysql:mysql-connector-j` | MySQL | ✅ `github.com/go-sql-driver/mysql` | 必须开启 `parseTime=true`,并显式设置时区,与 Java 版一致 |
| `com.github.chris2018998:beecp` | 连接池 | ✅ `database/sql` 内置连接池 | 池大小、超时等参数从 Java 配置映射 |
| `mybatis-plus-core`/`extension`/`annotation`/`spring`、`mybatis-spring` | ORM、自动 CRUD、分页 | ✅ `sqlx` + 从 mapper XML 逐条移植的 SQL,按方言放在 `.sql` 文件中,用 `embed` 嵌入 | MyBatis 动态 SQL(`<if>`、`<where>`、`<foreach>`)用 ✅ `github.com/Masterminds/squirrel` 构造。⛔ 不使用 GORM:它生成的 SQL 与原版不一致,难以对拍 |
| `mybatis-plus-jsqlparser` | 分页插件的 SQL 解析 | 🛠 自研分页辅助函数 | 按方言生成 `LIMIT/OFFSET` 和 `COUNT` 查询,与 MyBatis-Plus 的分页结果对拍 |
| `org.flywaydb:flyway-core`、`flyway-mysql`、`flyway-database-postgresql` | 数据库迁移 | 🛠 自研 Flyway 兼容迁移器(P3-2) | ⛔ `goose`、`golang-migrate`、`atlas` 都不能读写 `flyway_schema_history`,也不兼容 Flyway 的校验和算法 |
| `p6spy:p6spy` | SQL 调试日志 | 🛠 包装 `driver.Driver` 打印 SQL(D-06) | PostgreSQL 也可用 pgx 的 `QueryTracer` |
| `io.sentry:sentry-jdbc` | SQL 性能追踪 | 🛠 在同一个驱动包装层里创建 Sentry span | |

#### 2.2.7 网络与协议

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| `com.squareup.okhttp3:okhttp` | 下载器 API、BTN、订阅、推送 | ✅ `net/http` + 自定义 `RoundTripper` | qBittorrent 等的 Cookie 会话用 `net/http/cookiejar`。超时、代理、User-Agent、TLS 校验选项与 Java 版一致 |
| `okhttp3:logging-interceptor` | HTTP 调试日志 | 🛠 日志 `RoundTripper` | |
| `java.net.http.HttpClient`(1 个文件) | HTTP 请求 | ✅ `net/http` | |
| `io.netty:netty-transport` + `native-epoll`/`io_uring`/`kqueue` | STUN 客户端、TCP 转发器(9 个文件) | ✅ 标准库 `net` | Go 运行时的网络轮询器已使用 epoll/kqueue/IOCP,不需要区分传输实现。⛔ io_uring 不复刻 |
| `com.github.seancfoley:ipaddress`(42 个文件) | IP、网段解析、匹配、范围运算 | ✅ `net/netip` + `go4.org/netipx` | 大规模 IP 规则匹配用 ✅ `github.com/gaissmai/bart`(前缀路由表)。IPv4-mapped IPv6 的规范化必须与 Java 版对拍 |
| Guava `net`(8 个文件) | `InetAddresses`、`HostAndPort` | ✅ `net/netip`、`net.SplitHostPort` | |
| `com.maxmind.geoip2:geoip2` | GeoIP 查询 | ✅ `github.com/oschwald/geoip2-golang/v2` | 底层是 `maxminddb-golang/v2`,原生使用 `netip.Addr` |
| `dnsjava:dnsjava` | DNS / PTR 查询(1 个文件) | ✅ 标准库 `net.Resolver` | 需要指定 DNS 服务器或自定义报文时:🔁 `github.com/miekg/dns` |
| `org.bitlet.weupnp`(仓库内源码) | UPnP 端口映射 | ✅ `github.com/huin/goupnp` | |
| `com.cdnbye.core.nat`(仓库内源码) | STUN、NAT 类型检测 | ✅ `github.com/pion/stun/v3` + 🛠 移植 NAT 类型检测逻辑 | |
| `cordelia`(仓库内源码) | Transmission RPC 客户端 | 🛠 按原代码移植 | 🔁 参考 `github.com/hekmon/transmissionrpc`,但字段映射以原代码为准 |
| `raccoonfink.deluge`(仓库内源码) | Deluge 客户端 | 🛠 按原代码移植 | |
| `org.eclipse.angus:angus-mail` | SMTP 推送 | ✅ `github.com/wneessen/go-mail` | |
| Telegram、Bark 等推送 | 推送渠道 | ✅ `net/http` 直接调用 | 不引入各渠道的 SDK |

#### 2.2.8 缓存、哈希与加密

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| Guava `cache`(12 个文件,22 处导入) | 带过期和容量限制的缓存 | ✅ `github.com/maypok86/otter/v2` | 语义接近 Guava/Caffeine,支持 `expireAfterAccess`/`expireAfterWrite`、最大容量和移除回调。🔁 `github.com/hashicorp/golang-lru/v2/expirable` |
| Guava `hash`(8 个文件) | 哈希 | ✅ `crypto/sha256`、`crypto/md5`、`hash/crc32` 等;Murmur3 用 ✅ `github.com/twmb/murmur3` | ⚠️ 如果哈希值被持久化或发送给 BTN,必须逐字节复刻 Guava 的算法变体(如 `murmur3_128` 的输出字节序),并用 Java 版生成的样本验证 |
| `javax.crypto`(5 个文件) | BitComet 登录加密、许可证等 | ✅ 标准库 `crypto/*` | 必须严格对齐填充方式、模式、IV、密钥派生 |
| Bouncy Castle(1 个文件,传递依赖) | 加密算法 | ✅ 标准库 `crypto/*`;缺失的算法用 `golang.org/x/crypto` | Spec 阶段先确认具体算法 |

#### 2.2.9 日志、监控与系统信息

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| `ch.qos.logback:logback-classic` | 日志 | ✅ `log/slog` + 自定义 Handler | 输出格式与 logback 配置一致 |
| 日志文件滚动(logback) | 按大小/日期滚动 | ✅ `gopkg.in/natefinch/lumberjack.v2` | 按日期滚动需在其外层补充 |
| `org.slf4j:jcl-over-slf4j` | 日志桥接 | ⛔ | |
| `io.sentry:sentry`、`sentry-logback`(56 个文件) | 错误上报、性能追踪 | ✅ `github.com/getsentry/sentry-go` + 其 `slog` 集成 | 由于调用点很多,先在 P2 建立统一的封装接口,再由各模块调用 |
| `com.github.oshi:oshi-common`、`oshi-core-ffm` | 系统、硬件信息 | ✅ `github.com/shirou/gopsutil/v4` | 字段逐一对照 `PBHGeneralController` 等接口的输出 |
| `gradle-git-properties` 插件 | 构建信息 | ✅ `runtime/debug.ReadBuildInfo()` + `-ldflags "-X ..."` | |

#### 2.2.10 脚本引擎

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| `com.googlecode.aviator:aviator` | 用户自定义表达式规则 | 🛠 自研 Aviator 兼容解释器(§6.6) | ⛔ `expr-lang/expr`、CEL、`goja` 语法与语义都不同,用户脚本无法原样运行,不能作为替代。可参考 `expr-lang/expr` 的解析器结构 |

#### 2.2.11 桌面与平台

| Java 依赖 | 项目中的用途 | Go 替代 | 备注 |
|---|---|---|---|
| Swing + `com.formdev:flatlaf`、`flatlaf-extras`(7 个文件) | 主窗口、托盘 | ✅ 托盘:`fyne.io/systray`;窗口:`github.com/webview/webview_go`(D-03) | 🔁 Wails v3(稳定后)。WebView 需要 CGO,GUI 版本按平台单独构建 |
| SWT Browser(1 个文件) | 窗口内嵌 WebUI | ✅ 同上 `webview_go` | Windows 使用 WebView2,macOS 使用 WKWebView,Linux 使用 WebKitGTK |
| `hu.benzor.systemthemedetector`(仓库内源码) | 系统深浅色检测 | 🛠 自研:Windows 读注册表(`golang.org/x/sys/windows/registry`),macOS 读 `AppleInterfaceStyle`,Linux 通过 `github.com/godbus/dbus/v5` 查询 XDG Desktop Portal | |
| JNI + `platform-natives/`(EcoQoS、内存工作集、AMSI) | Windows 专有能力 | ✅ `golang.org/x/sys/windows`(`NewLazySystemDLL` 调用系统 API) | 不再需要额外的原生库 |
| POSIX 平台实现 | Linux、macOS、FreeBSD | ✅ `golang.org/x/sys/unix` | |
| `com.install4j:install4j-runtime` | 安装器运行时 | ⛔ | 见 D-04 |

#### 2.2.12 测试

| Java 依赖 | Go 替代 | 备注 |
|---|---|---|
| JUnit 5 | ✅ 标准库 `testing` + `github.com/google/go-cmp` | 🔁 `github.com/stretchr/testify` 可用于断言 |
| Mockito、mockito-kotlin | ✅ 基于接口的手写 fake | 接口较多时用 🔁 `go.uber.org/mock`(mockgen) |
| `test/fakeqb.py` 等假下载器 | ✅ `net/http/httptest` | 回放 P1-6 录制的报文 |
| 黄金文件 | 🛠 自研比较工具,或 🔁 `github.com/sebdah/goldie/v2` | 动态字段打码后比较 |
| 数据库集成测试 | ✅ `github.com/testcontainers/testcontainers-go` | 用于 PostgreSQL、MySQL 的升级矩阵测试 |

#### 2.2.13 构建与发布

| Java 工具 | Go 替代 | 备注 |
|---|---|---|
| Gradle + Gradle Wrapper | ✅ `go build` + `Makefile` 或 🔁 Taskfile | |
| 多平台发行物 | ✅ GoReleaser | 统一生成各平台二进制、校验和与 Docker 镜像 |
| Debian 包(`pkg/deb/`) | ✅ nfpm(GoReleaser 内置) | 维护脚本和 systemd 单元从原 `pkg/deb/` 移植 |
| FreeBSD 包(`pkg/pkg/`) | 🛠 保留原 manifest,用 `pkg create` 打包 | nfpm 不支持 FreeBSD pkg |
| install4j 安装器 | ✅ Windows:WiX Toolset;macOS:`pkgbuild` / `create-dmg`(D-04) | |
| Synology SPK(`pkg/synopkg/`) | 🛠 沿用原打包脚本,替换为 Go 二进制 | |

### 2.3 目录结构与 Java 包映射

```
cmd/peerbanhelper/            ← MainJumpLoader / Main
internal/
  app/                        ← PeerBanHelper(生命周期、模块注册顺序、重载、关闭)
  config/                     ← config/、AppConfig、PBHConfigUpdater 及升级脚本
  i18n/                       ← text/(Lang、TranslationComponent)
  event/                      ← event/ + Guava EventBus 替代
  exchange/                   ← exchange/ExchangeMap
  module/                     ← module/ 抽象、ModuleManagerImpl、FeatureModule
  bittorrent/                 ← bittorrent/{torrent,peer,tracker}
  wrapper/                    ← wrapper/
  downloader/                 ← downloader/ 抽象、DownloaderManagerImpl、FeatureFlag
    qbittorrent/ qbittorrentee/ transmission/ deluge/ biglybt/ bitcomet/ aria2next/
  banpipeline/                ← banpipeline/(DigestionSession、organ/)
  banlist/                    ← BanList
  rule/                       ← module/impl/rule/ 各规则 + util/rule/
  monitor/                    ← ActiveMonitoring、SessionAnalyse、PeerRecording、SwarmTracking
  metric/ alert/              ← metric/、alert/
  script/aviator/             ← Aviator 兼容解释器 + util/scriptengine/
  database/
    driver/ migrate/ legacy/ store/   ← databasent/(driver、migration、service、mapper)
  web/
    server/                   ← JavalinWebContainer、EarlyStartupHandler、认证、Role、StdResp
    api/                      ← module/impl/webapi/ 各控制器与 DTO
  btn/                        ← btn/
  push/                       ← util/push/
  ipdb/ dns/ httputil/        ← util/ipdb、util/dns、HTTPUtil
  traversal/ portmapper/      ← util/traversal、util/portmapper
  pbhplus/                    ← pbhplus/
  platform/                   ← platform/(windows、posix)
  gui/                        ← gui/
  backgroundtask/             ← util/backgroundtask/
assets/                       ← lang、config 模板、scripts、迁移 SQL(从 Java 仓库同步,不手改)
webui/                        ← 构建产物,go:embed 嵌入
test/parity/                  ← 对拍测试框架与黄金文件
docs/                         ← spec、divergences.md、decisions.md
```

---

## 3. Agent 角色

| 角色 | 职责 | 写权限 |
|---|---|---|
| **Coordinator(协调者)** | 维护本计划和任务看板,拆分任务卡,分派任务,把交付物提交给人类审阅,跟踪决策项 | `docs/`、看板 |
| **Spec Extractor(规格提取)** | 阅读 Java 源码,输出该模块的行为规格(输入、输出、状态、边界条件、错误路径),并生成黄金测试数据 | `docs/spec/`、`test/parity/golden/` |
| **Porter(移植者)** | 按规格编写 Go 实现和单元测试。一个任务卡对应一个 Porter | 指定的 `internal/` 子目录 |
| **Parity Tester(对拍测试)** | 维护对拍框架,把同一输入同时喂给 Java 版和 Go 版,比较输出 | `test/parity/` |
| **Reviewer(代码审查)** | 对照 Java 源码和规格审查 Porter 的产出,检查遗漏的分支、并发问题、资源泄漏。审查通过后才交给人类 | 只读,只写审查意见 |

**协作规则**

- Porter 不得同时修改其他 Porter 负责的目录。跨模块接口变更必须先由 Coordinator 更新 `docs/interfaces.md` 并获得人类批准。
- 每个任务卡必须经过 **Spec → Port → Review → Parity → 人类批准** 五步,任何一步失败都退回上一步。
- Agent 无法确定 Java 行为时,必须标注 `UNCERTAIN` 并提问,**禁止猜测**。

---

## 4. 任务卡模板

每个任务都按以下格式创建在 `docs/tasks/<ID>.md`:

```markdown
# <ID> <标题>
- 阶段:Phase N
- 难度分级:T1 / T2 / T3(见 §16)
- 依赖:<任务 ID 列表>
- 对照 Java 源码:<文件路径列表 + commit SHA>
- 产出目录:internal/...
- 负责角色:Porter / Reviewer

## 规格摘要
(由 Spec Extractor 填写:公开接口、状态、配置键、错误路径、并发语义)

## 验收标准(Definition of Done)
- [ ] 公开行为与规格一致,所有 UNCERTAIN 已由人类答复
- [ ] 单元测试覆盖规格中列出的所有分支
- [ ] 对拍测试通过(如适用)
- [ ] `go vet`、`staticcheck`、`go test -race` 通过
- [ ] 无新增未登记的行为差异
- [ ] 附"用途与副作用说明"
- [ ] 人类审阅者批准

## 用途与副作用说明
(由 Porter 填写,供人类审阅)

> ⚠️ 如需提交 PR,PR 描述必须由人类手写。AI 生成的 PR 会导致提交者的仓库访问权限被收回。
```

---

## 5. 阶段总览

```mermaid
flowchart TD
    P0["Phase 0 准备与决策"] --> P1["Phase 1 规格提取与对拍框架"]
    P1 --> P2["Phase 2 基础设施"]
    P2 --> P3["Phase 3 数据层"]
    P2 --> P4["Phase 4 领域模型与下载器"]
    P2 --> P6A["Phase 6.6 Aviator 解释器"]
    P3 --> P5["Phase 5 封禁流水线"]
    P4 --> P5
    P5 --> P6["Phase 6 规则模块"]
    P6A --> P6
    P3 --> P7["Phase 7 监控与数据模块"]
    P5 --> P7
    P6 --> P8["Phase 8 Web API"]
    P7 --> P8
    P2 --> P9["Phase 9 周边服务"]
    P9 --> P8
    P8 --> P10["Phase 10 桌面与平台"]
    P8 --> P11["Phase 11 打包与分发"]
    P10 --> P12["Phase 12 全量对拍与发布"]
    P11 --> P12
```

**并行通道**:Phase 2 完成后,以下三条线可以并行推进:

- A:数据层(Phase 3)→ 监控模块(Phase 7)
- B:下载器(Phase 4)→ 封禁流水线(Phase 5)→ 规则(Phase 6)
- C:Aviator 解释器(Phase 6.6)+ 周边服务(Phase 9)

每个阶段结束都设一个**人类门禁(Gate)**,未通过不得进入依赖它的阶段。

---

## Phase 0:准备与决策

| ID | 任务 | 产出 |
|---|---|---|
| P0-1 | 建立 Go 仓库、`go.mod`、LICENSE(GPL-3.0)、版权声明、README | 仓库骨架 |
| P0-2 | 引入 Java 仓库作为 `reference/`,记录基准 commit SHA | `docs/reference.md` |
| P0-3 | CI:`go build`(Windows/Linux/macOS/FreeBSD × amd64/arm64)、`go test -race`、`staticcheck`、`govulncheck` | CI 配置 |
| P0-4 | 编写 `docs/decisions.md`,列出 §1.2 和 §2.2 的全部决策项,交给人类拍板 | 决策记录 |
| P0-5 | 资源同步脚本:把 `lang/`、`config.yml`、`profile.yml`、`scripts/`、`db/migration`、`db/repeat` 从 `reference/` 复制到 `assets/`,并校验哈希 | `tools/sync-assets` |

**Gate 0**:人类确认技术选型和 D-01 至 D-07。

---

## Phase 1:规格提取与对拍框架

这是整个复刻最关键的阶段。Java 版只有约 19 个测试文件,必须先建立行为基准。

| ID | 任务 | 说明 |
|---|---|---|
| P1-1 | **API 契约清单** | 遍历 22 个控制器(`BlockListController`、`PBHAlertController`、`PBHAuthenticateController`、`PBHAutoStunController`、`PBHBanController`、`PBHBtnController`、`PBHChartController`、`PBHDownloaderController`、`PBHEasterEggController`、`PBHGeneralController`、`PBHLabController`、`PBHLogsController`、`PBHMetadataController`、`PBHMetricsController`、`PBHOOBEController`、`PBHPeerController`、`PBHPluginController`、`PBHPlusController`、`PBHPushController`、`PBHTorrentController`、`PBHUtilitiesController`、`RuleSubController`)。每条路由记录:方法、路径、`Role`、请求参数/Body、响应 DTO、分页、异常映射。交叉核对 `webui/src/service/` 与 `webui/src/api/model/` |
| P1-2 | **API 黄金数据** | 用固定数据集启动 Java 版,录制每条路由的请求/响应对,保存为黄金文件(动态字段打码) |
| P1-3 | **配置规格** | 列出 `config.yml`、`profile.yml` 的全部键、类型、默认值、单位、读取位置、是否支持热重载;梳理每个配置升级版本做了什么 |
| P1-4 | **数据库规格** | 每种方言的最终表结构快照(由 Java 版新建库导出)、全部 mapper SQL 清单(42 份 XML)、15 个实体的字段映射与 TypeHandler(IP、JSON、日期时间)的序列化格式 |
| P1-5 | **旧数据夹具** | 收集 `test/test-db/` 中的旧 SQLite 数据,以及各历史版本 Java 版创建的数据库,作为升级测试输入 |
| P1-6 | **下载器协议录制** | 对每种下载器,录制 Java 版与真实客户端(或 `test/fakeqb.py`)之间的 HTTP/RPC 交互,包括登录、获取任务、获取 Peer、封禁、解封、错误响应 |
| P1-7 | **封禁决策夹具** | 构造典型和边界的 Peer 快照序列,记录 Java 版每轮的封禁结果,作为规则对拍输入 |
| P1-8 | **对拍框架** | 搭建 `test/parity/`:可启动 Java JAR 和 Go 二进制、注入同一套假下载器和数据,比较 API 响应、数据库最终状态、下发到下载器的封禁列表 |
| P1-9 | **Aviator 语义规格** | 收集 `src/main/resources/scripts/` 和 `src/test/resources/testdata/scripts/`,整理 PBH 实际使用的 Aviator 语法子集、内置函数和注入变量,以及 `ScriptEngineManager` 的返回值转换规则 |
| P1-10 | **事件与模块顺序** | 记录 `PeerBanHelper.registerModules()` 的注册顺序、模块依赖、每个模块订阅和发布的事件 |

**Gate 1**:人类确认规格文档完整,对拍框架能跑通 Java 版自身(Java 对 Java 结果一致)。

---

## Phase 2:基础设施

| ID | 任务 | 对照 Java |
|---|---|---|
| P2-1 | 启动入口、命令行参数、`ExternalSwitch`(系统属性/环境变量)、数据目录解析 | `MainJumpLoader`、`Main`、`ExternalSwitch` |
| P2-2 | 配置加载、保存(保留注释)、配置升级脚本、热重载管理器 | `config/`、`PBHConfigUpdater`、`MainConfigUpdateScript`、`ProfileUpdateScript`、`simplereloadlib` 用法 |
| P2-3 | 国际化:加载 `lang/` YAML、回退链、占位符格式化、按请求头切换语言 | `text/` |
| P2-4 | 日志:格式、文件滚动、WebUI 日志环形缓冲(供 SSE 使用) | logback 配置、`logger/` |
| P2-5 | 事件总线:同步/异步分发、订阅顺序、异常隔离 | Guava EventBus 用法、`event/` |
| P2-6 | 模块管理器:`FeatureModule` 接口、启用/停用、按配置开关、注册顺序 | `module/`、`ModuleManagerImpl` |
| P2-7 | `ExchangeMap` 与公共工具(JSON、时间、HTTP 客户端) | `exchange/`、`util/json`、`HTTPUtil` |
| P2-8 | 后台任务管理器 | `util/backgroundtask/` |
| P2-9 | HTTP 服务骨架:路由注册、`StdResp`、`Role` 鉴权、令牌、异常映射、CORS、启动等待(`EarlyStartupHandler`)、静态资源托管与 base path | `web/JavalinWebContainer`、`WebContainerConfig` |
| P2-10 | 应用装配与关闭流程:按 Java 顺序构造对象,优雅关闭 | `PeerBanHelper` |

**Gate 2**:Go 版能读取 Java 版的配置启动,WebUI 能打开并显示"未初始化/登录"界面。

---

## Phase 3:数据层

| ID | 任务 | 说明 |
|---|---|---|
| P3-1 | 数据源与驱动配置 | 复刻 `DatabaseDriverConfig`、`DatabaseType`,支持 SQLite / PostgreSQL / MySQL。H2 按 D-01 处理 |
| P3-2 | **Flyway 兼容迁移器** | 读写 `flyway_schema_history`,复刻 Flyway 的版本排序、CRC32 校验和计算、`repeat` 脚本处理和基线逻辑。直接执行 `assets/` 中的原始 SQL,**不得改写已发布的迁移** |
| P3-3 | 旧 SQLite 升级 | 复刻 `DatabaseMigrationCoordinator`、`SQLiteSchemaUpgrader`、按表 migrator 和完成标记 |
| P3-4 | TypeHandler 等价实现 | IP 地址、JSON、日期时间在各方言中的存储格式必须与 Java 版逐字节一致 |
| P3-5 | 15 张表的 Store 层 | `AlertEntity`、`BanListEntity`、`HistoryEntity`、`MetadataEntity`、`PCBAddressEntity`、`PCBRangeEntity`、`PeerConnectionMetricsEntity`、`PeerConnectionMetricsTrackEntity`、`PeerRecordEntity`、`RuleSubInfoEntity`、`RuleSubLogEntity`、`TorrentEntity`、`TrafficJournalEntity`、`TrackedSwarmEntity`,以及 `AbstractCanDirtyEntity` 的脏标记语义。SQL 从 mapper XML 逐条移植,MyBatis-Plus 自动生成的 CRUD 和分页要显式写出等价 SQL |
| P3-6 | Service 层 | 复刻 `databasent/service/` 各服务的事务边界与批量写入策略 |

**验收**:
- Go 版新建的数据库,表结构与 Java 版新建的完全一致(每种方言)。
- Java 版各历史版本的数据库,能被 Go 版升级到最新,结果与 Java 版升级结果一致。
- Go 版升级后的数据库,**能被同版本 Java 版正常打开**(双向兼容,便于回滚)。

**Gate 3**:人类审核迁移器和升级测试结果。这一关直接关系到用户数据安全。

---

## Phase 4:领域模型与下载器

| ID | 任务 | 说明 |
|---|---|---|
| P4-1 | BitTorrent 领域模型 | `bittorrent/{torrent,peer,tracker}`、`wrapper/`。区分地址/端口的输入值、规范化值与持久化表示,覆盖 IPv4、IPv6、IPv4-mapped、缺失端口 |
| P4-2 | 下载器抽象 | `Downloader` 接口、`AbstractDownloader`、`DownloaderFeatureFlag`、运行状态、`DownloaderManagerImpl`(按 type 创建、历史类型别名如 `raccoonfink/deluge`) |
| P4-3 | qBittorrent | `AbstractQbittorrent` + 标准版 |
| P4-4 | qBittorrent Enhanced Edition | `impl/enhanced/` |
| P4-5 | Transmission | 复刻 `cordelia` RPC 客户端:会话 ID 更新、字段映射、blocklist 更新 |
| P4-6 | Deluge | 复刻 `raccoonfink.deluge.DelugeServer` 及扩展方法 |
| P4-7 | Aria2Next | JSON-RPC、`bean/` 模型、BT 封禁扩展能力 |
| P4-8 | BitComet | `BCEndpoint`、`crypto/` 登录加密、设备登录状态、IP 过滤 |
| P4-9 | BiglyBT | Connector 数据、双向消息、元数据回调、批量封禁/解封/替换 |
| P4-10 | 下载器发现 | `downloaderDiscovery.scan`(OOBE 与仪表盘使用) |

**顺序建议**:P4-1 → P4-2 → P4-3 → P4-5(先打通两个最常用的),其余可并行。

**验收**:每个下载器都通过 P1-6 录制的协议回放测试,请求报文与 Java 版一致。

---

## Phase 5:封禁流水线

| ID | 任务 | 对照 Java |
|---|---|---|
| P5-1 | `BanList`:当前封禁状态、到期、持久化(`BanListService`) | `BanList` |
| P5-2 | `DigestionSession` 与各 organ:提供下载器 → 登录 → 抓取任务 → 抓取 Peer → 更新快照 → 运行监控 → 运行规则 → 按优先级归并结果 | `banpipeline/` |
| P5-3 | `DownloaderServerImpl`:BanWave 调度、定时解封、下发封禁、部分下载器失败的处理、恢复后的状态同步 | `DownloaderServerImpl` |
| P5-4 | 规则结果契约:`CheckResult`、`PeerAction`(`NO_ACTION`、`BAN_FOR_DISCONNECT`、`BAN`、`SKIP`)、`AbstractRuleFeatureModule` | `module/` |
| P5-5 | 封禁事件与统计钩子 | `event/banwave/`、`metric/` |

**关键语义**:阶段超时、会话结束、重复 Peer、规则优先级、goroutine 并发与 Java 线程池/虚拟线程的对应关系。Reviewer 必须重点检查数据竞争(`go test -race`)。

**Gate 5**:在 P1-7 的夹具上,Go 版与 Java 版的封禁决策序列完全一致。

---

## Phase 6:规则模块

| ID | 规则 | 备注 |
|---|---|---|
| P6-1 | `IPBlackList` | IP / 网段匹配,复刻 `util/rule/` 匹配器 |
| P6-2 | `PeerIdBlacklist` | |
| P6-3 | `ClientNameBlacklist` | |
| P6-4 | `PeerNameBlackRuleList` | |
| P6-5 | `IPBlackRuleList` + 规则订阅 | 订阅下载、解析、刷新失败时保留旧规则、`RuleSubInfoService`、`RuleSubLogService` |
| P6-6 | **`ExpressionRule` + Aviator 兼容解释器** | 见下文 |
| P6-7 | `ProgressCheatBlocker` | 含 `PCBAddressService`、`PCBRangeService` 的持久状态 |
| P6-8 | `MultiDialingBlocker` | |
| P6-9 | `AutoRangeBan` | |
| P6-10 | `IdleConnectionDosProtection` | |
| P6-11 | `AntiVampire` | |
| P6-12 | `PTRBlacklist` | 按 Java 默认注册表确认是否启用 |
| P6-13 | `BtnNetworkOnline` | 依赖 Phase 9 的 BTN |

每条规则的验收:配置单位、边界值、采样/重置窗口与 Java 一致,并通过该规则的对拍夹具。

### 6.6 Aviator 兼容解释器(独立子项目)

"按原样复刻"要求用户的 Aviator 脚本不经修改即可运行,因此需要在 Go 中实现 Aviator 的兼容子集:

1. **词法/语法**:基于 P1-9 整理的语法子集。可参考 `webui/src/views/custom-script/aviatorscript/grammar/` 已有的前端语法定义。
2. **类型系统与运算**:长整型、`BigDecimal`(Java 版设置了 `MathContext.DECIMAL32`)、字符串、正则字面量、nil 语义、隐式类型提升。
3. **内置函数**:只实现 PBH 脚本实际用到的,外加常用的 `string.*`、`math.*`、`seq.*`。
4. **注入变量**:与 `ExpressionRule` 传入的上下文对象完全一致(Peer、Torrent、下载器等对象的属性访问)。
5. **返回值转换**:复刻 `ScriptEngineManager` 的规则。
6. **编译缓存**:对应 Java 的 `setCachedExpressionByDefault(true)`。
7. **验收**:所有发行脚本和测试夹具在 Go 与 Java 中的执行结果一致。另外用模糊测试生成随机表达式进行差分测试。

---

## Phase 7:监控与数据模块

| ID | 模块 | 关键点 |
|---|---|---|
| P7-1 | `ActiveMonitoringModule` + `TrafficJournalService` | 下载器计数器重置、累计值与增量的区分、日期切换、历史保留 |
| P7-2 | `SessionAnalyseServiceModule` | `PeerConnectionMetricsService`、`PeerConnectionMetricsTrackService` 的采样窗口和时间桶 |
| P7-3 | `PeerRecordingServiceModule` | `PeerRecordService`、`TorrentService` |
| P7-4 | `SwarmTrackingModule` | `TrackedSwarmService` |
| P7-5 | 封禁统计 | `BasicMetrics` 的内存实现与持久实现、`HistoryService` |
| P7-6 | 告警 | `AlertManagerImpl`、`AlertService`、清理策略 |

---

## Phase 8:Web API

| ID | 任务 | 说明 |
|---|---|---|
| P8-1 | 认证与 OOBE | `PBHAuthenticateController`、`PBHOOBEController`、`PBHMetadataController`,覆盖未初始化、已初始化、令牌失效三种流程 |
| P8-2 | 下载器与仪表盘 | `PBHDownloaderController`、`PBHMetricsController` |
| P8-3 | 封禁与排行 | `PBHBanController`、`BlockListController` |
| P8-4 | 历史数据 | `PBHTorrentController`、`PBHPeerController` |
| P8-5 | 图表 | `PBHChartController`(时间范围、时区、单位、缺失数据) |
| P8-6 | 规则与订阅 | `RuleSubController` 等规则相关路由 |
| P8-7 | 设置与推送 | `PBHGeneralController`、`PBHPushController` |
| P8-8 | 日志与后台任务 | `PBHLogsController`(SSE)、`PBHBackgroundTaskController`:连接关闭、重连、切换端点 |
| P8-9 | 实验室与 AutoSTUN | `PBHLabController`、`PBHAutoStunController` |
| P8-10 | 其他 | `PBHAlertController`、`PBHBtnController`、`PBHPlusController`、`PBHUtilitiesController`、`PBHEasterEggController`。`PBHPluginController` 按 D-02 处理 |
| P8-11 | WebUI 托管 | `go:embed` 嵌入 `webui/dist`,复刻 history 路由回退、相对资源路径、base path、Swagger UI |

**验收**:P1-2 的 API 黄金数据全部通过。现有 WebUI 在 Go 后端上完成全部页面的人工冒烟测试(按 `webui/src/views/` 的页面清单逐一勾选)。

**Gate 8**:人类在浏览器中完成 WebUI 全功能走查。

---

## Phase 9:周边服务

| ID | 服务 | 说明 |
|---|---|---|
| P9-1 | BTN | `BtnNetwork`、9 个能力(`HeartBeat`、`IPAllowList`、`IPDenyList`、`IPermissiveList`、`IpQuery`、`Reconfigure`、`Rules`、`SubmitBans`、`SubmitSwarm`)、能力协商、重试、旧版 DTO、请求签名与头部。用录制的报文对拍 |
| P9-2 | 推送 | 9 个渠道:Bark、Gotify、Ntfy、PushDeer、PushPlus、ServerChan、SMTP、Telegram、Webhook,以及 `PushManagerImpl` |
| P9-3 | IPDB / GeoIP | `IPDBManager`、`IPDB` 下载源与备用源、临时文件清理、`geocn/` 地区查询 |
| P9-4 | DNS 与 PTR | `util/dns/` |
| P9-5 | PBH Plus | `LicenseManager`、`LicenseParser`、`LocalKeyManager`、`backend/`、`validator/`。签名算法与密钥格式必须完全兼容,用 Java 版生成的真实许可证做测试 |
| P9-6 | AutoSTUN 与转发 | `util/traversal/btstun`、`stun/`、`forwarder/`,复刻 `com.cdnbye.core.nat` 的逻辑 |
| P9-7 | UPnP | `util/portmapper/`,复刻 `org.bitlet.weupnp` 的行为 |
| P9-8 | Sentry | 按 D-05 |

---

## Phase 10:桌面与平台

| ID | 任务 | 说明 |
|---|---|---|
| P10-1 | 平台抽象 | `platform/` 的 POSIX 与 Windows 实现 |
| P10-2 | Windows 专有能力 | EcoQoS、内存工作集修剪、AMSI 恶意软件扫描,用 `golang.org/x/sys/windows` 直接调用,替代 `platform-natives/` 中的 JNI |
| P10-3 | GUI 管理器 | `PBHGuiManager`:console 模式与桌面模式的切换,无界面运行 |
| P10-4 | 主窗口与托盘 | 按 D-03:托盘菜单(`TrayMenu`)、窗口标题(`WindowTitle`)、菜单栏(`WindowMenuBar`)、日志页、WebUI 页(`WebUITab`)。功能项与 Java 版一一对应 |
| P10-5 | 系统主题检测 | 替代 `hu.benzor.systemthemedetector` |

---

## Phase 11:打包与分发

目标是**发行物布局和 Java 版一致**,让现有用户原地替换升级。

| ID | 产物 | 对照 |
|---|---|---|
| P11-1 | Docker 镜像 | `Dockerfile`、`Dockerfile-Release`、`docker-compose.yml`:端口、`/app/data` 挂载、停止信号保持不变 |
| P11-2 | Debian 包 | `pkg/deb/`:安装路径、systemd 单元、维护脚本、升级时保留的文件 |
| P11-3 | FreeBSD 包 | `pkg/pkg/`:rc.d 服务 |
| P11-4 | 便携包 | `pkg/portable/`:GUI、托盘、控制台启动脚本 |
| P11-5 | 图形安装器 | 按 D-04 |
| P11-6 | Synology SPK | `pkg/synopkg/`:安装向导、服务生命周期、权限、持久化路径 |
| P11-7 | 从 Java 版迁移的说明与自检工具 | 检查数据目录、数据库版本、配置版本,提示 H2 等不支持的情况 |

---

## Phase 12:全量对拍与发布

| ID | 任务 |
|---|---|
| P12-1 | 端到端对拍:Java 版和 Go 版同时运行,连接同一组假下载器,持续 72 小时以上,对比封禁决策、数据库内容和 API 输出 |
| P12-2 | 数据升级矩阵:{历史版本} × {SQLite, PostgreSQL, MySQL} 全部通过,并验证可回滚到 Java 版 |
| P12-3 | 性能与资源基准:常驻内存、CPU、扫描周期耗时,记录在 `docs/benchmark.md` |
| P12-4 | 长稳测试:7 天以上无内存泄漏、goroutine 泄漏和文件句柄泄漏 |
| P12-5 | 差异清单定稿:`docs/divergences.md` 中每一项都要有人类的处理结论 |
| P12-6 | 公测(Beta)→ 正式发布,由人类负责发布说明 |

**Gate 12(最终)**:人类签字确认可以发布。

---

## 13. 风险登记

| 风险 | 影响 | 缓解措施 |
|---|---|---|
| Java 版测试覆盖低,行为基准不足 | 复刻出的行为有细微偏差,导致误封或漏封 | Phase 1 先建立黄金数据和对拍框架,未建立基准的模块不得开工 |
| Aviator 语义复杂 | 用户脚本行为不一致 | 独立子项目 + 差分模糊测试,执行结果不一致视为阻塞 bug |
| Flyway 校验和与历史表兼容 | 用户数据库损坏或无法升级 | Gate 3 严格审核,升级前自动备份数据库 |
| Jackson/Gson 序列化细节(null、数字、时间格式) | WebUI 显示异常 | API 黄金文件逐字节比较 |
| Java 并发模型与 Go 的差异 | 竞态、死锁 | 所有测试都开 `-race`,Reviewer 专项检查 |
| 复刻期间 Java 版持续演进 | 规格过时 | 每个阶段开始时同步基准 commit,用 `git diff` 生成待追平清单 |
| 原生依赖(SQLite、WebView)影响交叉编译 | 某些平台无法构建 | 优先纯 Go 库,GUI 部分按平台单独构建 |
| 无人值守的 Agent 违反治理规则 | 违反 `AGENTS.md`,产生不可控代码 | 每个任务卡都设人类门禁,无人在线即停 |

---

## 14. 待人类决策清单

| 编号 | 问题 | 默认建议 |
|---|---|---|
| D-01 | H2 是否支持 | 不支持,提供迁移指引 |
| D-02 | PF4J 插件如何处理 | 不复刻,预留 go-plugin(gRPC)扩展点 |
| D-03 | 桌面 GUI 方案 | 托盘 + WebView |
| D-04 | 安装器方案 | WiX/NSIS + macOS pkg |
| D-05 | 是否保留 Sentry | 保留 |
| D-06 | SQL 调试日志方案 | 驱动层日志 |
| D-07 | Go 仓库名与托管位置 | 待定 |
| D-08 | 是否追求 Go 版与 Java 版数据库双向兼容(可回滚) | 是 |
| D-09 | 发现 Java bug 时是否在 Go 版修复 | 先按原样复刻,登记后由人类决定 |

---

## 15. Coordinator 启动指令

1. 阅读本文件和仓库根目录的 `AGENTS.md`,确认人类审阅者在线。若不在线,停止。
2. 执行 Phase 0,把 §14 的决策清单交给人类,等待答复。
3. 每个阶段开始前,在 `docs/tasks/` 按 §4 模板生成任务卡,标注依赖和并行通道。
4. 按"Spec → Port → Review → Parity → 人类批准"的流程逐卡推进。在门禁处暂停并汇报。
5. 每条交付消息末尾附上:

> ⚠️ 如需提交 PR,PR 描述必须由人类手写。仓库所有者发现 AI/Agent 生成的 PR 会收回提交者的仓库访问权限。

---

## 16. 任务难度分级与模型分配

目的:把机械、边界清晰的任务交给廉价模型(如 DeepSeek 等),把需要跨模块理解、协议逆向、并发与数据安全判断的任务留给强模型,在质量可控的前提下降低成本。

### 16.1 分级标准

| 等级 | 适用模型 | 判定标准(满足全部) | 典型任务 |
|---|---|---|---|
| **T1 简单** | 廉价模型(DeepSeek 等) | ① 输入输出完全由规格或黄金文件确定;② 单文件或单目录,不涉及跨模块接口;③ 无并发、无持久化状态、无安全敏感逻辑;④ 有现成测试或可直接由黄金文件验证 | DTO 结构体、SQL 逐条移植、推送渠道、单个简单控制器、配置键结构体、资源同步脚本 |
| **T2 中等** | 中档模型 | 满足以下任一:① 需要阅读多个 Java 类才能确定行为;② 有状态或少量并发;③ 涉及外部协议但已有录制报文可对拍;④ 规则有边界条件和时间窗口 | 大多数下载器、行为规则、监控模块、SSE、配置升级脚本 |
| **T3 困难** | 强模型 + 人类重点审核 | 满足以下任一:① 全局架构或跨模块接口;② 用户数据安全(迁移、升级);③ 复杂语义复刻(解释器、序列化兼容);④ 核心并发调度;⑤ 安全与许可证;⑥ 需要逆向或无录制数据的协议 | 迁移器、Aviator 解释器、封禁流水线、对拍框架、规格提取、应用装配、PBH Plus |

**补充规则**

- **规格提取(Spec)一律由 T3 模型完成**,即使对应的 Port 任务是 T1。廉价模型只在规格清晰时才可靠。
- **审查按"高一级"原则**:T1 产出由 T2 或 T3 模型审查,T2 产出由 T3 模型审查,T3 产出必须由人类重点审查。
- **任务卡粒度**:分给 T1 的任务卡要拆到 "一个文件或一个控制器" 级别,并在卡中直接附上对应的 Java 源码片段、目标 Go 接口签名和黄金文件路径,不要求廉价模型自己去仓库里找上下文。
- **升级机制**:T1 任务连续 2 次未通过审查或对拍,自动升级为 T2;T2 连续 2 次失败升级为 T3。在任务卡中记录升级原因,用于校准后续分级。
- **降级机制**:T2/T3 任务若能拆出纯机械部分(如 DTO、SQL、常量表),应拆成独立的 T1 子卡。
- **数据外发**:交给第三方 API 的上下文中不得包含真实用户数据、真实许可证、私钥、令牌或抓包中的凭据。夹具需先脱敏。

### 16.2 任务分级总表

| ID | 任务 | 等级 | 说明 |
|---|---|---|---|
| P0-1 | 仓库骨架、LICENSE | T1 | |
| P0-2 | 引入 reference、记录 SHA | T1 | |
| P0-3 | CI 配置 | T2 | 多平台矩阵 |
| P0-4 | 决策记录 | T3 | 需要整体判断 |
| P0-5 | 资源同步脚本 | T1 | |
| P1-1 | API 契约清单 | T3 | 需跨控制器、前端服务和 DTO 交叉核对 |
| P1-2 | API 黄金数据录制 | T2 | 按清单执行录制;脚本编写可拆 T1 子卡 |
| P1-3 | 配置规格 | T2 | 读取点分散 |
| P1-4 | 数据库规格 | T3 | TypeHandler 序列化格式是兼容关键 |
| P1-5 | 旧数据夹具收集 | T1 | |
| P1-6 | 下载器协议录制 | T2 | |
| P1-7 | 封禁决策夹具 | T3 | 需要设计覆盖边界的输入 |
| P1-8 | 对拍框架 | T3 | |
| P1-9 | Aviator 语义规格 | T3 | |
| P1-10 | 事件与模块顺序 | T2 | |
| P2-1 | 启动入口、`ExternalSwitch` | T2 | |
| P2-2 | 配置加载 / 保存 / 热重载 | T2 | 保留注释的 YAML 读写较繁琐 |
| P2-2a | 配置升级脚本(每个版本一张卡) | T1 | 逐版本机械翻译,黄金文件验证 |
| P2-3 | 国际化 | T1 | |
| P2-4 | 日志 | T2 | 格式与滚动策略要对齐 |
| P2-5 | 事件总线 | T2 | 有并发语义 |
| P2-6 | 模块管理器 | T3 | 全局生命周期 |
| P2-7 | ExchangeMap 与公共工具 | T1 | JSON 序列化兼容细节除外 |
| P2-7a | JSON 序列化兼容层(Jackson/Gson 行为) | T3 | null、数字、时间格式全局影响 API |
| P2-8 | 后台任务管理器 | T2 | |
| P2-9 | HTTP 服务骨架、鉴权、`StdResp` | T3 | 所有控制器的基础 |
| P2-10 | 应用装配与关闭 | T3 | |
| P3-1 | 数据源与驱动配置 | T2 | |
| P3-2 | Flyway 兼容迁移器 | T3 | 用户数据安全 |
| P3-3 | 旧 SQLite 升级 | T3 | 用户数据安全 |
| P3-4 | TypeHandler 等价实现 | T3 | |
| P3-5 | 实体结构体(每表一张卡) | T1 | 字段映射机械翻译 |
| P3-5a | Mapper SQL 移植(每个 XML 一张卡) | T1 | 逐条移植,按方言分文件,用 SQL 结果对拍 |
| P3-5b | MyBatis-Plus 自动 CRUD / 分页的等价 SQL | T2 | 要理解框架隐式行为 |
| P3-6 | Service 层 | T2 | 事务边界 |
| P4-1 | BitTorrent 领域模型 | T2 | 地址规范化有坑 |
| P4-2 | 下载器抽象与管理器 | T3 | 跨模块接口 |
| P4-3 | qBittorrent | T2 | |
| P4-4 | qBittorrent EE | T2 | 在 P4-3 基础上增量 |
| P4-5 | Transmission | T2 | |
| P4-6 | Deluge | T2 | |
| P4-7 | Aria2Next | T2 | |
| P4-8 | BitComet | T3 | 登录加密 |
| P4-9 | BiglyBT | T3 | 自定义双向消息协议 |
| P4-x | 各下载器的响应 DTO(每个下载器一张卡) | T1 | 从 P4-3~P4-9 拆出 |
| P4-10 | 下载器发现 | T2 | |
| P5-1 | BanList | T2 | |
| P5-2 | DigestionSession 与 organ | T3 | |
| P5-3 | DownloaderServerImpl | T3 | 核心调度与并发 |
| P5-4 | 规则结果契约 | T2 | |
| P5-5 | 封禁事件与统计钩子 | T2 | |
| P6-1 | IPBlackList | T2 | 匹配器 |
| P6-2 | PeerIdBlacklist | T1 | |
| P6-3 | ClientNameBlacklist | T1 | |
| P6-4 | PeerNameBlackRuleList | T1 | |
| P6-5 | IPBlackRuleList + 订阅 | T2 | |
| P6-6 | ExpressionRule 接入 | T2 | 解释器本体见 6.6 |
| P6-6.x | Aviator 解释器:词法、语法、类型系统、求值 | T3 | |
| P6-6.y | Aviator 内置函数(每组一张卡) | T1 | 签名与语义由规格给出 |
| P6-7 | ProgressCheatBlocker | T3 | 状态复杂、持久化 |
| P6-8 | MultiDialingBlocker | T2 | |
| P6-9 | AutoRangeBan | T2 | |
| P6-10 | IdleConnectionDosProtection | T2 | |
| P6-11 | AntiVampire | T2 | |
| P6-12 | PTRBlacklist | T1 | |
| P6-13 | BtnNetworkOnline | T2 | |
| P7-1 | ActiveMonitoring | T2 | 计数器重置语义 |
| P7-2 | SessionAnalyse | T2 | |
| P7-3 | PeerRecording | T2 | |
| P7-4 | SwarmTracking | T2 | |
| P7-5 | 封禁统计 | T2 | |
| P7-6 | 告警 | T1 | |
| P8-1 | 认证与 OOBE | T3 | 安全相关 |
| P8-2 ~ P8-7 | 业务控制器(每个控制器一张卡) | T1 | 依赖 P2-9 骨架和 P1-2 黄金文件,纯参数解析与调用 Service |
| P8-x | 控制器 DTO(每个 DTO 一张卡或成组) | T1 | |
| P8-8 | 日志 SSE 与后台任务流 | T2 | |
| P8-9 | 实验室与 AutoSTUN 控制器 | T1 | |
| P8-10 | 其他控制器 | T1 | `PBHPlusController` 除外,归 T2 |
| P8-11 | WebUI 托管 | T2 | base path 与路由回退 |
| P9-1 | BTN | T3 | 签名、能力协商、旧版 DTO |
| P9-1a | BTN 各能力的 DTO | T1 | |
| P9-2 | 推送渠道(每个渠道一张卡) | T1 | |
| P9-2a | PushManagerImpl | T1 | |
| P9-3 | IPDB / GeoIP | T2 | 下载失败回退 |
| P9-4 | DNS 与 PTR | T1 | |
| P9-5 | PBH Plus 许可证 | T3 | 安全与签名兼容 |
| P9-6 | AutoSTUN 与转发 | T3 | 网络穿透、连接生命周期 |
| P9-7 | UPnP | T2 | |
| P9-8 | Sentry | T1 | |
| P10-1 | 平台抽象 | T2 | |
| P10-2 | Windows 专有能力 | T3 | 系统 API 调用、AMSI |
| P10-3 | GUI 管理器 | T2 | |
| P10-4 | 主窗口与托盘 | T2 | |
| P10-5 | 系统主题检测 | T1 | |
| P11-1 | Docker | T1 | |
| P11-2 | Debian 包 | T2 | 维护脚本与升级保留 |
| P11-3 | FreeBSD 包 | T2 | |
| P11-4 | 便携包 | T1 | |
| P11-5 | 图形安装器 | T2 | |
| P11-6 | Synology SPK | T2 | |
| P11-7 | 迁移自检工具 | T2 | |
| P12-1 | 端到端对拍 | T3 | |
| P12-2 | 数据升级矩阵 | T2 | 执行为主,失败分析升级为 T3 |
| P12-3 | 性能基准 | T2 | |
| P12-4 | 长稳测试 | T2 | 泄漏定位升级为 T3 |
| P12-5 | 差异清单定稿 | T3 | |
| P12-6 | 发布 | — | 由人类负责 |

### 16.3 工作量分布(粗估)

按任务卡数量估算,拆分子卡后大致比例为:**T1 约 45%,T2 约 35%,T3 约 20%**。T1 卡集中在 DTO、实体、SQL 移植、业务控制器、推送渠道、配置升级脚本和 Aviator 内置函数,这些都依赖 T3 先完成的规格和骨架。

```mermaid
flowchart LR
    S["T3 规格提取 + 骨架接口"] --> T1["T1 廉价模型批量实现"]
    T1 --> R["T2/T3 审查 + 对拍"]
    R -->|通过| H["人类批准"]
    R -->|连续 2 次失败| UP["升级等级重做"]
    UP --> R
```

**调度建议**:先让 T3 模型完成 P1(规格)、P2-9(HTTP 骨架)、P2-7a(JSON 兼容层)、P3-4(TypeHandler),再批量放出 T1 卡。这几项是 T1 任务能够"照着填"的前提,提前做好能显著提高廉价模型的一次通过率。
