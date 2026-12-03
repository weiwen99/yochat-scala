# 16 人群体性能门的测量口径与判据主机

**状态**: accepted (2026-12-03，owner 当次批准)。本 ADR 固定 Plan 0018 的 16 人群体性能门的测量口径、判据主机与回执契约。它不改任何阈值：16 人、1,000 条、<120s、单条 15 份密文、RSS 增量中位 ≤400 MiB 观测上限继续按 `design.md` 与 ADR-0019 §10 执行。它修订两项遗留：`groupE2e` 由门改为开发入口（功能断言并入 `groupPerf` 的回执）；`design.md` 验收 10 的「两份回执」由一份含功能断言的 `groupPerf` 回执满足。

**前序**: ADR-0004（性能门与测试等价）、ADR-0018/0019（群成员与群消息）、ADR-0020（修订模式）、`docs/plans/2026/12/0018-s6-group-chat/design.md`「性能门」、`docs/agents/verification.md`。

## 背景

Plan 0018 的实现评审留下唯一未关闭项 P4：design 与 ADR-0019 定义了 16 人群、1,000 条消息、<120s 的硬门，但没有可执行的 harness 与实测回执。实现阶段给出的原因是：需要 16 个进程、120 次两两握手与一个测量驱动，且必须有一台固定判据主机，否则数字不可比。

口径必须在首次实测之前固定。首次回执之后修改口径、阈值或判定规则，按 `verification.md` 的性能门条款另立 ADR 并由人签字，签字记录进回执与 `impl.md`；不得静默修改。

## 决策

### 1. 判据主机：m1 唯一，z1 仅观测

- **m1**（Mac Studio，Apple M4 Max，16 核，128 GiB，macOS）是唯一 `host_role=baseline` 的判据主机；门的 PASS/FAIL 只由 m1 的回执判定。baseline 由回执里的 `host` 与 `YOCHAT_BASELINE_HOST`（默认 `m1.local`）相等判定，不由命令行自评。
- **z1**（fleet 中的公司 NixOS 主机，2×Xeon Silver 4114，20C/40T，251 GiB）只做 Linux 交叉观测：显式 `--observe` 运行（`server.groupObserve`）；记录数值但不判 120s 阈值，回执 `host_role=observation`、`verdict_eligible=false`、`verdict=OBSERVED`。非 baseline 主机不带 `--observe` 运行 → `INCOMPLETE/host_role`（exit 3），不静默跳过判定。z1 与仓内已记录的 w7 是两台不同机器；其硬件以首份 `uname -a`/`lscpu` 回执为准。
- 本门是**新门**，没有既有阈值被改变，因此建立 m1-only 不触发「换阈值需 ADR」的分档程序（`TODO.md` 平台项针对的是给既有硬门加机器分档）。此后若要更换判据主机或给门加机器分档，必须另立 ADR 并由人签字，判据包含分档依据、复算方式与一次隔离重跑。
- m1 是开发工作站。正式回执要求：运行前 `uptime` 1 分钟负载 <8，且本批无并发门禁运行；否则该次运行记 `verdict=INCOMPLETE` 并重跑。数值写入回执，不用于事后挑好的那次。m1 的 `ulimit -n` 默认 soft 256，官方运行前设为 8192（16 个 JVM 的 HTTP 与 SQLite 连接会超默认值）。

### 2. 拓扑与负载

- 1 个 relay + 16 个真实 `ServiceProcess`（A–P）+ 1 个 driver JVM，全部在判据机的 loopback 上；每个进程独立临时目录与 SQLite。relay 跑在 driver JVM 内（`RelayHandle`），回执记 `relay=in-process`；RSS 分母仍只含 16 个 server 进程。
- 120 对两两互为联系人：15 轮、每轮 8 对互不相交的握手；轮内并行、轮间串行。该拓扑比 `create` 实际校验的「与邀请快照中的成员互为联系人」更强，保留它是为了贴合 design 关键决定 1 的「群成员两两互为联系人」边界，不作为实现会拒绝非互联系人建群的证据。
- A 建群并邀请其余 15 人，15 人依次接受；16 个进程都看到 `memberCount=16` 后才开始。
- 单一作者 A；正文 128 字节。每条群消息对 15 名收件人各产生 1 份密文（15 个 `MessageKind.Data` 帧）。
- warmup 200 条，排空后测量 1,000 条；32 个群 POST 并发在飞。A 的进程级在飞上限是 `AppLimits.MaxInFlight=32`（跨全部会话共享），待发上限 `MaxOutgoing=1,024`。回执记录 `pending_outgoing` 峰值与 `queue-full` 计数，不声称「每会话 32」，也不与 S1 单会话 batch 32 作等价比较。

### 3. 计时与判定

- 计时起点：第一条 measured POST 发出。终点取两个完成条件中较晚者：① 15 名收件人各自的 `group_received` 中，作者 A 的 measured 序号区间全部出现（按 `(group_id, author_pub, author_seq)` 去重计数，不数控制帧的 `author_seq=0`）；② A 的 15,000 份 outbound 副本全部 `state=Delivered`。两个分量分别写入回执。
- 轮询：25ms 间隔，直读 SQLite；每名收件人与 A 各开一个只读连接（`busy_timeout=5s`），复用，不按查询开连接。warmup 排空后逐收件人拍计数基线。
- 超门：达到 120s 仍未完成即判 FAIL 并停止发送，不空等安全网。单请求 10s 是测试 `Http` 客户端的硬限（`E2ESupport.requestBuilder`）；30s 是每批 `orTimeout`。两者与「收件人缺行」在回执与失败文案中分别记录。
- 判决规则：**单次运行即判决**。首个回执另跑 3 次独立运行，记录 min/median/max，median 作为基线数字；3 次只用于建立基线，不参与单次判定。红门隔离重跑一次：两次最慢收件人相同且 `duration_ms` 相差 ≤10% → 判本提交缺陷；否则记负载型 flake，保留两份回执，P4 不因此关闭。
- 失败分类：缺行、作者序号重复（A 侧序号区间不完整或重复）、任一 POST 非 200、`unreachable` 非空、`sent≠15`、单请求超时、批级超时 → FAIL，回执记 `failure_class`。warmup/观测排空 300s 超时、poller 存储错误、握手 setup 超时、判据机前置条件不满足、非 baseline 且未 `--observe` → `verdict=INCOMPLETE`（不当作反例，也不当作通过）。所有结局都写回执；失败回执先写已观测到的部分量（逐收件人进度、pending 峰值），并在 `.log` 附 16 份进程日志尾部。

### 4. RSS 与密文体积

- RSS 分母 = 16 个 server 进程，不含 driver 与 relay JVM；启动参数不注入 `-X`（沿用 `ServiceProcess` 默认），JDK 版本与堆参数来源写入回执。读取用 `ps -o rss= -p <pid>`（macOS/Linux 通用），在 warmup 排空后与 measured 排空后各读一次。
- 回执记逐进程增量、中位数与最大值；中位数 >400 MiB 时写入 `impl.md`（观测，不判红），最大值只记录并标注进程名。
- 密文体积：对任一 measured `authorSeq`，统计 A 的 15 份副本的 `LENGTH(wire)` 之和（p50）与帧数；帧数必须为 15，这是断言，不是记录。

### 5. 回执契约

`tmp/checks/<epoch>/group-perf.json`（目录根按 `S1E2E.receiptRoot` 的规则解析，cwd 为 `server/` 时回到仓根），字段：

`command`、`kind`（functional|perf）、`head`、`dirty_files`、`java`、`scala`、`host`、`host_role`、`verdict_eligible`、`verdict`（PASS|FAIL|INCOMPLETE|OBSERVED）、`failure_class`、`log`、`body_bytes`、`members`、`handshakes`、`messages`、`warmup`、`in_flight`、`author_seq_from`、`author_seq_to`、`duration_ms`、`receivers_ms`（15 个值 + 名称顺序）、`receivers_max_ms`、`receivers_median_ms`、`ack_ms`（A 的 Delivered 分量）、`rss_delta_mb`（逐进程 + median/max）、`frames_per_message`、`ciphertext_bytes_p50`、`pending_outgoing_peak`（DB 行数，采样间隔 200ms）、`queue_full`。另写同名 `.log`，开头记录 `uptime`、1 分钟负载、`ulimit -n`、主机型号与 JDK；失败时也写，并附 16 份进程日志尾部。

功能回执（`group-e2e`）`kind=functional`、`verdict_eligible=false`，并记 `functional_body_bytes` 与 `functional_delivered`（该 `authorSeq` 的 15 份副本全部 Delivered 的计数，等 ACK 且有 30s 期限）。

### 6. 门禁入口

- `server.groupPerf` 是唯一进入 `check.sh` 的群体性能门；它包含全部功能断言：16 人建群、每位收件人恰一条且正文一致、A 的群视图对同一 `authorSeq` 只一行且状态为 `delivered`、16 个进程 `memberCount=16`、每条 POST `sent=15` 且 `unreachable=[]`。
- `server.groupE2e` 是开发入口（同拓扑、只跑功能断言、写功能回执），不进 `check.sh`，不参与判定。这是对 `design.md` 验收 10「两份回执」的修订：一份 `groupPerf` 回执已含功能结果。
- check.sh 每次新增约 4–6 分钟（16 JVM 启动 + 120 次握手 + 2×1,000 条扇出；估算）。开发期按 `verification.md` 的 Check scope 只在可集成批次跑全量。

## 后果

- P4 只能在 `host_role=baseline`、`verdict_eligible=true`、`verdict=PASS` 的回执存在后关闭；设计文档不关闭它。
- z1 的回执结构相同但 `verdict_eligible=false`，贴进 `impl.md` 时必须标为观测。
- 多作者并发、16 人以上、跨主机扇出不在本门内：v1 不保证 16 人同时发言的完成时间；多作者下按既有有界队列与重试退避运行，超时表现为重试与 `unreachable`。
- 本 ADR 不改变任何产品代码，不改变 S1–S5 的行为契约。
