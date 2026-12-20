# SQLite 分文件并发写入与升级计划

## 文件边界

| SQLiteDatabaseFile | persist 中的文件 | 业务表 | 目录 |
|---|---|---|---|
| MAIN | `peerbanhelper-nt.db` | 种子、封禁、`traffic_journal_v3` 及其余主库表 | `main/` |
| PROGRESS_CHEAT_BLOCKER | `peerbanhelper-pcb.db` | `pcb_address`、`pcb_range` | `pcb/` |
| PEER_RECORDING | `peerbanhelper-peer.db` | `peer_records` | `peer/` |
| SESSION_ANALYSE | `peerbanhelper-session.db` | `peer_connection_metrics`、`peer_connection_metrics_track` | `session/` |

每个文件保留一个公平排队的 BeeCP 连接池，最大活跃连接数为 1。同库串行，不同文件可以各自提交。运行期使用 WAL 和 NORMAL 同步。增加文件会增加连接、页缓存和 WAL 占用。吞吐收益取决于实际的并行写入量。

## 选库与事务

- 仅 SQLite 使用 `SQLiteDatabaseManager`。共用一个 MyBatis-Plus 工厂和 Spring 事务管理器。Mapper 的 BaseMapper 泛型确定实体，`@SplitDatabase` 指定目标。未标注实体使用主库。拦截器在取连接前按 namespace 选择文件，覆盖通用 CRUD 和 XML。
- Spring 创建事务时已可能获取连接，因此批量操作在进入回调前通过 `pcbTransactionTemplate`、`peerTransactionTemplate`、`sessionTransactionTemplate` 选择目标。默认模板指向主库。跨文件嵌套模板或 Mapper 调用会抛错并标记回滚。原生 JDBC 直接使用当前连接，跨库 SQL 应单独审核。
- Peer 刷盘先在主库取得种子 ID，再在 Peer 分库批量写入。写入失败可能留下没有 Peer 的种子，提交成功后才清除该批次的脏标志。会话跟踪也先取得种子 ID，再操作会话数据。旧 ORMLite 导入按目标表选事务模板。
- 非 SQLite 保持原有单库、单事务管理器和脚本位置，Peer 批次的种子写入与记录写入仍在同一事务内。

## JOIN 和跨文件写入

历史记录与种子同属主库。种子列表按 Peer 数排序依赖 `TorrentServiceImpl.search` 的相关子查询，因此主库在创建物理连接时只读 ATTACH Peer 文件为 `peer`。主库不再保留同名表，现有 SQL 可以直接解析 `peer_records`。普通分库连接各自写入，不相互挂载。

需要在同一次提交中修改多个文件时，注入 `CrossDatabaseTransactionManager`，在最外层调用 `execute` 并一次声明所有参与文件。以下示例将已准备好的种子和 Peer 记录一起写入，假定调用方已经核对了关联 ID。

```java
crossTransactions.execute(Set.of(SQLiteDatabaseFile.MAIN, SQLiteDatabaseFile.PEER_RECORDING),
        connection -> {
            torrentMapper.upsert(torrent);
            return peerRecordMapper.upsert(record);
        });
```

- SQLite 按枚举顺序借出各参与库的单连接名额，再打开一条专用连接，以可写方式挂载声明的分库。未声明 MAIN 时使用临时内存主库。原生 SQLite SQL 可使用 `main`、`pcb`、`peer`、`session` 限定表名。其他数据库沿用本地事务，跨引擎代码优先使用 Mapper。
- 回调内的 Spring Mapper、JdbcTemplate 和传入的 JDBC 连接共用同一事务。可调用已声明库的默认传播方式事务模板。不要自行提交、关闭连接或切换线程。SQL 异常或运行时异常应向外抛出以触发回滚。访问未声明库的 Mapper 会标记回滚。
- 不要在普通 SQLite 事务或另一个跨库事务中调用该入口。跨库回调不支持 `REQUIRES_NEW` 或直接从数据源另取连接。持有名额期间，其他访问参与文件的业务会等待，因此应缩短事务，避免在回调里进行网络请求或等待使用相同文件的后台任务。

[SQLite ATTACH 文档](https://www.sqlite.org/lang_attach.html) 说明 WAL 下主机崩溃可能导致跨文件提交只完成一部分。必须原子提交的数据应留在同一文件。跨库读不保证多个文件代表同一业务时刻。

## Flyway 与存量升级

[Flyway SQLite 支持说明](https://documentation.red-gate.com/flyway/reference/database-driver-reference/sqlite) 未提供多 schema 管理。每个文件用独立物理连接执行 Flyway，单独维护 `flyway_schema_history`。升级连接不挂载业务附库。

- `db/migration/sqlite/{main,pcb,peer,session}/` 分别存放各库版本脚本。只扫描具体子目录。主库 V1_1 至 V1_7 保留原文件名和内容。各分库从 V1 开始。
- `db/migration/sqlite/transfer/` 存放跨库搬迁脚本，由管理器依次执行 T001、T002、T003。
- 所有版本迁移完成后逐库运行 `db/repeat/sqlite/{main,pcb,peer,session}/` 的重复脚本。失败时阻止业务启动，SQLite 不自动 repair。
- `dbnt.flyway.validateOnMigrate` 默认开启。临时设置 JVM 参数 `-Ddbnt.flyway.validateOnMigrate=false` 只关闭 Flyway 迁移前校验，不跳过分库配对、搬迁回执和数据完整性检查，也不修复历史校验和。
- MySQL 和 H2 仍使用 `mysql/`，PostgreSQL 使用 `postgres/`。共享字段变更需要同步维护这些单库迁移。

### 将原主库数据迁入独立分库

1. 升级前关闭其他使用相同目录的实例，特别是尚未使用文件锁的旧版。预留备份、目标库、WAL 和校验临时空间。管理器持有 `peerbanhelper-nt.lock` 直至关闭。已有单文件库在首次升级前使用 SQLite backup API 生成 `persist/pre-split-*.db.bak`。备份保留原始数据，需按数据库同等保护。
2. 主库先升级到 V1_8，创建配对 ID 和各文件独立的状态记录。源表先完成 V1_3 唯一键调整、V1_4 可空字段调整和 V1_5 列改名。新装也走同一流程，源表为空。
3. 将目标标记为创建中，分库 Flyway 先到 V1。通过专用连接只读挂载源库，在目标事务中按列复制数据及自增序列，保留原 ID、NULL 和种子关联。核对行数、双向差集、索引、序列及完整性。完成记录和脚本 SHA-256 与数据同时提交。
4. 重新打开目标库并复核。主库在自己的事务中删除本批源表、更新完成标志。升级期间使用 FULL 同步。主库空闲页可复用，不自动 VACUUM。每个文件完成后继续下一组，最后逐库升级到最新版本。
5. 旧 ORMLite 的 `peerbanhelper.db` 仍由 `DatabaseMigrationCoordinator` 单独导入，保留原来的 `migration_completed.marker`。

### 迁移脚本需要 JOIN 或搬表时

同库 JOIN 和重建表继续由 Flyway 执行。后续跨文件回填应在管理器中新增有序步骤，先限制各自的 Flyway target，保留来源旧列。举例来说，A 到 V5 保留旧字段，B 到 V3 新增可空列。B 只读挂载 A，JOIN 后只更新 B，在同一事务写入回执。核验未匹配行和重复关联后，才允许 B 的 V4 收紧约束、A 的 V6 移除旧字段。现有 T001 至 T003 只处理整表搬迁。

### 恢复与降级

- 复制未提交时从空目标重试。已提交但未切换时重新校验，仅续跑切换。已切换的文件检查配对和回执，不再与历史行数比较。
- 启动时若确认已完成拆分的 PCB、Peer 记录或会话分析文件缺失，记录警告并在临时目录用 Flyway 重建对应空库，写入配对信息后移入原路径。遗留的 WAL、SHM 和回滚日志保留在对应的 `*.db.rebuild-*` 目录。其他分库和主库数据不受影响。重建无法找回丢失的历史记录，需要恢复历史时请先还原成套备份。
- 主库缺失但仍有分库、文件无法访问、配对错误或校验失败时停止。运行中不热替换已打开的数据库文件。
- 日常备份须停写，关闭进程并确认 WAL 已合并，成套保存四个数据库。降级应在独立目录恢复升级前备份为 `peerbanhelper-nt.db`，切换后的新增记录不会自动回流。

## 验证

使用 JDK 25 运行 `./gradlew test --tests "*SQLiteDatabaseManagerTest"`。测试覆盖旧版本直升、备份、五表搬迁、序列、跨库查询、独立提交、误跨库回滚、切换中断、错配及分库丢失。性能评估仍需在相同数据和负载下比较取连接等待时间、刷盘耗时、BanWave 耗时、锁超时和磁盘占用。
