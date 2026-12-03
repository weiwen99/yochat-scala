# Plan 0018 design supplement: 16-member group performance gate

Status: frozen 2026-12-03 before the first measured run. This supplement defines the measurement protocol that closes implementation-review finding P4; P4 itself stays open until the receipts in `## 验收` exist. The protocol is fixed by ADR-0021; this file records how it lands in code and tests, and does not restate it.

## 规模与交付边界

| 维度 | 需求给的 | 本补充产出 | 倍率 |
| --- | --- | --- | --- |
| 需求条数 | 1（design「性能门」：16 人、1,000 条 <120s，RSS 观测） | 1 个门 + 1 个开发入口 | 1× |
| 表数 | 0 | 0 | n/a |
| 组件数 | 0 | 1 个测试 harness（`GroupScaleE2E`）+ 2 个 Mill 目标 | n/a（基线 0） |
| 配置项 | 0 | 0（常量在 harness 内，不进产品配置） | n/a |
| 工程师日 | 未给 | 2–3（估算；与 `impl.md` P4 一致，复用 m1 不建专用主机故取低端） | — |
| 发布波次 | 1 | 1（无产品代码变更） | 1× |

行数观测：生产 0 行；测试新增 726 行（`GroupScaleE2E`）+ 37 行（`E2ESupport` 的 `pid`/`rssKb` 与共享 `handshake`），实测；初稿估算 300 行，差约 2.5×，估算不精确已记录。持续代价：`check.sh` 单次新增约 4–6 分钟（估算：16 JVM 启动 + 120 次握手 + 2×1,000 条扇出），开发期按 `verification.md` 的 Check scope 只在可集成批次跑全量。

不新增表、组件或配置：门只驱动既有 `server` 与 `store`。harness 属测试代码，不受生产文件 2,000 行上限约束。

## 状态与前序

- Status: frozen 2026-12-03；修订 `design.md`「性能门」（234–242）与 ADR-0019 §10 的测量口径，阈值不变；修订 `design.md` 验收 10 的「两份回执」为一份含功能断言的 `groupPerf` 回执。修订由 ADR-0021 承载，冲突时以 ADR-0021 为准。
- 前序：ADR-0004（性能门与测试等价）、ADR-0018/0019/0020、`design.md`、`impl.md` P4（未关闭）。
- 与 ADR-0020 相同的修订模式：冻结文本不改写，新 ADR 承载修订并留指针。

## 背景与缺口

`design.md` 与 ADR-0019 §10 已定义 16 人群、1,000 条、<120s 硬门、单条 15 份密文、RSS 增量中位 ≤400 MiB 观测上限。`impl.md` P4 记录：没有 `groupPerf` harness，也没有 16 人实测回执。现有 `server.s6e2e` 只有 3 个进程；它的固定契约是三人群的功能路径，不含 16 进程的调度与测量驱动。

## 目标

在 m1 上产出可复算的 16 人、1,000 条硬门回执，关闭 P4；让 z1 的 Linux 观测有同结构的回执但不参与判定。

## 非目标与已知约束

- 不在 z1 上判定；本门不引入机器分档，判据主机由 ADR-0021 固定为 m1。
- 本门只覆盖单作者 A 对 15 名收件人的扇出。v1 不保证 16 人同时发言的完成时间；多作者并发未测量，行为是按既有有界队列（`MaxInFlight=32`、`MaxOutgoing=1,024`）与重试退避，超时表现为重试与 `unreachable`。
- 不测 16 人以上、跨主机群扇出、256 条 op 上限后的群聊性能。
- RSS 只是观测，不作为硬门；JVM 堆参数沿用 `ServiceProcess` 默认并在回执记录。

## 性能门

指标、方法、阈值、判据主机、回执契约以 ADR-0021 为准。实现落点：

- `server/test/src/yochat/server/e2e/GroupScaleE2E.scala`：
  - 拓扑：1 relay + 16 `ServiceProcess` + driver；15 轮 × 8 对不相交握手（120 对两两联系人）；
  - 建群：A 邀请 15 人、依次接受，16 个进程都看到 `memberCount=16`；
  - 功能断言：每个收件人恰一条、正文一致；A 的群视图对同一 `authorSeq` 只一行且状态 `delivered`；每条 POST `sent=15`、`unreachable=[]`；
  - 负载：warmup 200 排空后测量 1,000，32 个群 POST 并发；
  - 计时：起点为第一条 measured POST；终点取「15 名收件人按作者序号覆盖 1,000 个 measured 序号」与「A 的 15,000 份副本全部 Delivered」二者较晚者；25ms 轮询，只读连接复用；
  - 超 120s 立即 FAIL 并停止发送；整体 300s 安全网 → INCOMPLETE；
  - RSS：16 个 server 进程（不含 driver/relay），`ps -o rss=`，中位数与最大值；
  - 帧数与体积：任一 measured `authorSeq` 的 15 份副本，`LENGTH(wire)` 合计 p50。
- `build.mill`：`server.groupE2e`（功能，开发入口）、`server.groupPerf`（`--perf`）与 `server.groupObserve`（`--perf --observe`，非基准主机观测）。`server.groupPerf` 包含全部功能断言；`check.sh` 只跑它。
- `check.sh`：在 `server.s6e2e` 之后加入 `./mill server.groupPerf`。非基准主机（`host` 不等于 `YOCHAT_BASELINE_HOST`，默认 `m1.local`）必须显式 `--observe`（`server.groupObserve`）；不带该标志运行 → `INCOMPLETE/host_role`，不静默跳过判定。

为什么新建文件而不扩展现有 harness：`S6E2E` 的固定契约是三人群功能路径，其 trio 生命周期与握手调度都是私有的、按 3 进程写死；16 进程集群需要另一套调度（15 轮完全图握手、16 路成员等待），塞进 `S6E2E` 会让每次功能门都多跑一遍 120 次握手，改变已冻结契约的运行时长。`S2E2E --perf` 的先例是同一拓扑的另一种测量，不是换规模，故不适用。

## 测试规格等价

不新增 T1 映射，不改 S1–S5 的行为契约。`test-parity.md` 的「未覆盖」节更新两处：16 人满员投递由 `GroupScaleE2E` 的 `groupE2e`/`groupPerf` 覆盖；`groupPerf` 未实现改为已实现并给回执路径。S6 的 8 条需求仍由既有映射承担，本门只补规模与性能证据。

## 替代的旧文档

本补充细化 `design.md`「性能门」与 ADR-0019 §10 的测量口径，修订 `design.md` 验收 10 的「两份回执」；修订由 ADR-0021 承载，阈值不变。不取代其它文档。

## 验收

1. `./mill server.groupPerf` 在 m1 上以 `host_role=baseline` PASS：`members=16 messages=1000 duration_ms<120000 frames_per_message=15 unreachable=0`，回执写入 `tmp/checks/<epoch>/group-perf.json`。
2. 首个回执另跑 3 次独立运行，记录 min/median/max；`impl.md` P4 在验收 1 与 4 同时满足后翻为已关闭，附回执路径与 3 次统计。
3. `./mill server.groupE2e` 在 m1 上 PASS（功能断言，开发入口，不进 check.sh）。
4. `./check.sh` 在本批改动后：不新增红门。基线 `0e6abe7` 与本提交在同一主机上的既有机器绑定红门（`ThroughputSpec`、`PERF#10K`）保持同一集合，附回执；本批不修、不放宽、不静默改口径。
5. `test-parity.md` 的「未覆盖」条目按上述更新。
