# Plan 0018 design review findings

对象：`feat/plan-0018-s6-group-chat` 工作树中的 ADR-0018、ADR-0019、`design.md`、`meta.md`、`test-parity.md`、`.scratch/s6-group-chat/spec.md`（2026-12-03）。基线 `0e6abe7`。

方法：Standards / Spec 两轴 + 分析性文字论证审读（`de-ai-flavor` argument-review 模式）。每轴独立审阅同一对象包；本轮发现全部处置后再冻结。

## Round 1

### Standards（P1 4 / P2 5 / P3 2）

| # | 发现 | 处置 |
| --- | --- | --- |
| S1 | `meta.md` 声称已有 `design-review-findings.md`，文件不存在（plan-docs.md；review-quality.md） | 已修：本文件即记录；`meta.md` 改为引用本文件 |
| S2 | `server`/`store` 已超 8,000 行模块上限，S6 继续加行（AGENTS.md §5、Y3） | 部分处置：S6 的群代码全部放新文件（`GroupService.scala`、`GroupRepository.scala`），不扩大既有大类；既有超限登记为后续「拆分 store/server」计划，见 `impl.md` 已知缺口。基线超限是 S5 遗留，S6 内拆分两个模块的成本与风险大于收益（R6），不静默伪装成已拆 |
| S3 | 新 wire version 与成员状态机没有 Quint 模型处置（Y2） | 已修：`design.md` 增加「协议模型」节，明确 Q1–Q6 不变、不新增模型，由 Scala 属性/状态机测试覆盖 |
| S4 | `group_author_clock` 未进全局锁序，设计文档与 ADR 对事务边界说法冲突（D7） | 已修：锁序加入 `group_author_clock`（先于 `messages`）；统一为「独立短事务分配，再逐成员写消息」 |
| S5 | 基线表数写成 17，实际 25；ADR 写五张、设计写六张（D1/证据） | 已修：基线 25；新增七张表（含 `group_author_clock`、`group_watermarks`）三处一致 |
| S6 | 群消息 15× 加密没有性能门（Y4、R5） | 已修：`groupE2E` 硬门 <120s，RSS 增量中位 ≤400 MiB 观测上限；回执写 `tmp/checks/` |
| S7 | `name` 字段说明自相矛盾，`create` 名字无校验 | 已修：`name` 由 create/rename 使用；校验规则对两者统一 |
| S8 | live spec 仍保留旧设计（表名、行数、A2） | 已修：spec 的规模表、表名、A2、上限与设计对齐 |
| S9 | `messages` 三个新列的密封/AAD 未说明 | 已修：`design.md` 明确三列为明文路由元数据，正文密封与 AAD 不变 |
| S10 | 术语表未加群聊词条 | 已修：`GLOSSARY.md` 增加 7 条 |
| S11 | 「群删除」清理语义有未决问句 | 已修：明确「删除本群历史」触发清理；解散不删除 |

### Spec（P1 3 / P2 5 / P3 3）

| # | 发现 | 处置 |
| --- | --- | --- |
| P1-1 | 新成员可用 `resend-request` 重取加入前消息（REQ_20260918_V4CX98RRRNSPKJ12） | 已修：`group_watermarks` 记录加入时各作者基线；重发只允许 `seq > baseline`；负向测试 `resendFloor` |
| P1-2 | 256 条 op 上限会冻结 `leave/remove/dissolve`（REQ_MGYFJH、REQ_EWJ8QV） | 已修：上限只计 `create/add/set-role/rename`；终结类 op 始终处理；性质测试覆盖 |
| P1-3 | 群内拉黑产生永久缺口与重发循环（REQ_SKDZ5、REQ_NEQR8） | 已修：被拉黑作者不参与缺口统计、不生成重发请求；测试断言缺口为空且消息表不增长 |
| P2-1 | 加入后首条消息丢失不可检测（REQ_NEQR8 验收） | 已修：快照携带作者基线，`group_watermarks` 写入；缺口下限 `max(baseline+1, minSeen)` |
| P2-2 | 收件设备未按 `PeerDeviceList` 的主设备/吊销判定（REQ_78D42） | 已修：从签名设备列表取 Primary 且未吊销；列表缺失时退回联系人主设备；吊销设备零帧 |
| P2-3 | 折叠层拒绝对发起者不可见（REQ_EWJ8 验收） | 已修：追加后重新折叠、与预期比较；被忽略返回 `op-ignored` 并显示 |
| P2-4 | 性质测试只测纯 fold，无法覆盖传播（REQ_8WAFG） | 已修：`GroupPropertySpec` 建 N 个成员的独立日志，任意投递/合并顺序，快照幂等，静止后一致 |
| P2-5 | 「邀请 + 接受」在 op 模型里不可强制（owner 采纳项 3） | 已修：`add` op 携带 `inviteId` + 目标用户接受签名；折叠验证，缺证明的 add 被全体忽略 |
| P3-1 | ADR-0019 的「不设硬门」与设计冲突 | 已修：统一为 <120s 硬门 + RSS 观测上限 |
| P3-2 | Admin 移除权限不在六项建议内 | 已修：按规格最小收紧——Owner/Admin 都可移除非 Owner，只有任免角色限 Owner |
| P3-3 | 拉黑者消耗带宽没有入站速率上限 | 记录为已知缺口：S6 依赖全局有界队列，后续计划补速率上限 |

### Argument（P1 2 / P2 3 / P3 2）

| # | 发现 | 处置 |
| --- | --- | --- |
| A1 | ADR-0018 允许 Admin 移除 Admin，ADR-0019 与 design 的错误表/验收却要求拒绝，同一计划两套权限 | 已修：三处统一为「可移除非 Owner，任免角色限 Owner」 |
| A2 | 声称取代来源六项待确认，实际来源有八项；恢复策略一句「沿用一对一」与来源「不能假定一对一推广」冲突 | 已修：列八项；恢复策略给出推导——群没有群密钥，每个成员一条独立会话，恢复单位是成员棘轮与消息重试，不存在整体群通道 |
| P2-1 | 六张/七张表混用 | 已修：全部七张 |
| P2-2 | 「首次缺失不可区分」与 watermark 决策冲突 | 已修：改为「快照丢失使基线缺失时不可区分」 |
| P2-3 | 「不会被困在群里」把 Owner 排除在外 | 已修：明确 Owner 只能解散是对 REQ_MGYFJH 的有意收窄（owner 2026-12-03），不是来源推论 |
| P3-1 | 「随群删除清理」没有触发事件 | 已修：命名「删除本群历史」为触发事件，解散不触发 |
| P3-2 | 「有依据的数值」套到并发语义与加群流程 | 已修：规模上限给数值；并发语义与加群流程给结论 |

## 结论

Round 1 全部 P1 关闭；P2 全部关闭；P3 关闭或登记为已知缺口。设计冻结，进入实现。Round 2 仅在实现中发现与设计冲突时开启，最多 7 轮。

## Round 2（design-perf-gate 补充，2026-12-03）

对象：`design-perf-gate.md`（初稿未提交）与 ADR-0021（初稿），固定基线 `26a835e`。两轴并行（Standards / Spec + 论证审读），同一对象包。派发前冻结初稿；本轮只记录初稿发现与处置，修复后复审修复 diff 与未关闭项。

### Standards（P1 3 / P2 9 / P3 4）

| # | 发现（初稿位置） | 规则 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- |
| S1 | 文件称「不改变冻结设计」又称「冲突时以本补充为准」，取代关系写 none | AGENTS.md §9；plan-docs「One owner per artifact」；verification.md 性能门条款 | 已修：新增 ADR-0021 承载测量口径修订；补充改为「修订由 ADR-0021 承载，冲突以 ADR 为准」，删除优先权断言 | 0.25 人日 |
| S2 | 回执缺 `verdict`/`command`/输入哈希/`log`，按 verification.md 不算通过 | verification.md「receipt」条 | 已修：ADR-0021 §5 固定字段（command/head/dirty_files/java/host/host_role/verdict_eligible/verdict/log 等） | 0.25 人日 |
| S3 | `groupPerf` 进门、`groupE2e` 只手跑，等于第二张门禁清单；design 验收 10 要两份回执 | engineering.md「Gate entry」；impl.md S3 同类先例 | 已修：`check.sh` 只跑 `groupPerf`；`groupE2e` 明确为开发入口、不进 check.sh、不参与判定；ADR-0021 §6 修订 design 验收 10，`groupPerf` 回执含功能断言 | 0.1 人日 |
| S4 | 3 次中位、check.sh 单次、逐收件人最大值三套判定并存 | verification.md「median 与 p95」；R5 | 已修：ADR-0021 §3 单次运行即判决；3 次仅建立首份基线（min/median/max）；红门隔离重跑规则写死 | 0.05 人日 |
| S5 | m1-only 由「owner 确认」自行建立、无 ADR；正文又说「不引入机器分档」，自相矛盾 | TODO.md 平台项；verification.md 性能门条款 | 已修：ADR-0021 §1 记录判据主机、依据与更换程序；删除「不引入机器分档」的矛盾句；把 w7 与 z1 区分为两台机器 | 0.25 人日 |
| S6 | 缺 `## 状态与前序`、`## 测试规格等价`、`## 性能门` 与行数观测 | plan-docs 设计记录必备节 | 已修：补充按必备节重排，补行数观测（生产 0、测试约 300 行，估算） | 0.2 人日 |
| S7 | 工程师日 1.5–2.5 与分项 1.75–2.25 不自洽、未标估算、与 P4 的 2–3 冲突；持续门代价未量化 | D1；R6；AGENTS.md §9 证据纪律 | 已修：改为 2–3（估算，与 P4 一致）；补 check.sh 单次新增 4–6 分钟（估算） | 0.05 人日 |
| S8 | design 要「份数与字节数」，回执只有语义未定的 `sent_per_message` | design.md 性能门；R5 | 已修：ADR-0021 §4/§5 固定 `frames_per_message=15` 为断言，`ciphertext_bytes_p50` 记录 | 0.1 人日 |
| S9 | 轮询间隔、SQLite 读法、计数基线、超门是否立即判红未定 | R5；verification.md 可复算 | 已修：ADR-0021 §3 固定 25ms、只读复用连接、warmup 后逐收件人基线、120s 立即 FAIL | 0.05 人日 |
| S10 | 超时被判 FAIL，与仓库唯一的 INCOMPLETE 语义冲突 | verification.md「不完整回执」条；desktop-gate 的 INCOMPLETE | 已修：ADR-0021 §3 分开 FAIL（缺行/重复/非 200/unreachable）与 INCOMPLETE（300s 安全网/主机不可用） | 0.05 人日 |
| S11 | RSS 分母未定、中位数会吞掉单进程爆掉 | design.md RSS 观测上限 | 已修：ADR-0021 §4 分母=16 server 进程；中位 + 最大值 + 进程名 | 0.05 人日 |
| S12 | 非目标只写「不测」，未按 D6 写「不保证 X，行为是 Y」 | D6 | 已修：补充非目标节写成约束句（多作者未测量、行为按有界队列与重试退避） | 0.05 人日 |
| S13 | 新 harness 未解释为何不扩展现有入口 | D2 | 驳回：补充「性能门」节已写——`S6E2E` 的固定三人群契约与私有 trio 调度按 3 进程写死，扩成 16 进程会让每次功能门多跑 120 次握手；`S2E2E --perf` 是同拓扑的另一测量，不是换规模 | 0 |
| S14 | 回执相对根未定，可能落到 `server/tmp/checks` | .gitignore 只忽略仓根 `/tmp`；S1E2E 的 `receiptRoot` 先例 | 已修：ADR-0021 §5 写明按 `S1E2E.receiptRoot` 规则解析 | 0.02 人日 |
| S15 | `:3` 的「事后改口径与放宽不可区分」是认识论式强断言，且与「可经 owner 降级」矛盾 | R7；论证审读 | 已修：ADR-0021 开头改为可执行条款——事后变更按 verification.md 另立 ADR + 人签字，不得静默修改 | 0.02 人日 |
| S16 | 成本从 2–3 降到 1.5–2.5、「专用主机」静默换成本机 | 证据纪律 | 已修：成本与 P4 对齐；ADR-0021 §1 写 m1 负载门槛（1 分钟负载 <8 且无并发门禁，否则 INCOMPLETE） | 0.05 人日 |
| S17 | z1 主机事实在仓内无锚点，且与仓内唯一记录的 Linux 主机 w7 不一致 | 证据纪律 | 已修：ADR-0021 §1 写明 z1 与 w7 是两台不同机器，硬件以首份 `uname -a`/`lscpu` 回执为准 | 0.02 人日 |

### Spec（P1 1 / P2 10 / P3 6）

| # | 发现（初稿位置） | 来源/规则 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- |
| P1 | 验收「check.sh 全绿（m1）」在本批恒假：基线 `0e6abe7` 的 `ThroughputSpec` 与 `PERF#10K` 在 m1 已红 | design.md「1k/10k 必须复跑」；verification.md；impl.md 回执 | 已修：验收 4 改为「不新增红门：与基线同一红门集合，附回执；本批不修不放宽」 | 0.1 人日 |
| P2 | `group_received` 也写控制帧（`author_seq=0`），「+1,000 行」会被控制帧污染 | ADR-0019 §9 与实现不一致；`MessageRepository` 对所有入站群帧 `claimInbound` | 已修：ADR-0021 §3 按 `(group_id, author_pub, author_seq)` 去重计数、按作者过滤；ADR-0019 §9 与实现的差异登记为 `impl.md` 已知缺口，不在本批修复 | 0.05 人日 |
| P3 | 120 对握手不是代码要求的（`create` 只校验与邀请快照成员互为联系人） | spec 关键决定 1；`GroupService.mutualContactCheck` | 保留并记录：120 对贴合 design 的「两两互为联系人」边界；补充注明该拓扑强于 `create` 实际校验，不作为「拒绝非互联系人」的证据 | 0.1 人日 |
| P4 | 「32 在飞 = 每会话 ≤32 = 与 S1 batch 32 一致」不成立；在飞是进程级全局 32 | `AppLimits.MaxInFlight=32`、`MaxOutgoing=1,024` | 已修：ADR-0021 §2 改为全局 32 槽、记录 pending 峰值与 queue-full、不作 S1 等价比较 | 0.1 人日 |
| P5 | 计时终点只到收件人落盘，比 S1 门弱 | design.md「端到端」；S1E2E 同时等 Delivered | 已修：ADR-0021 §3 终点取「收件人 1,000 序号」与「A 15,000 份 Delivered」较晚者，两分量分别入回执 | 0.1 人日 |
| P6 | 「每条 POST 30s」在客户端 10s 硬限下不可实现 | `E2ESupport.requestBuilder` 固定 10s | 已修：ADR-0021 §3 写明 10s 单请求硬限、30s 为批级 orTimeout，并拆分失败类 | 0.1 人日 |
| P7 | RSS 分母、读取手段、JVM 参数缺失 | design.md RSS 观测；`ServiceProcess` 无 PID 访问器 | 已修：ADR-0021 §4 定分母/`ps -o rss=`/默认堆参数；实现清单补 `E2ESupport` 的 `pid`/`rssKb` | 0.5 人日 |
| P8 | 单次判定、3 次中位、隔离重跑三套规则；计时门无「落点」定义 | verification.md | 已修：ADR-0021 §3 单一路径 + 可算分类（最慢收件人相同且差 ≤10%） | 0.15 人日 |
| P9 | 回执无主机角色字段，z1 观测与 m1 判定同形 | TODO.md 机器分档；verification.md | 已修：ADR-0021 §5 加 `host_role` 与 `verdict_eligible`；P4 只接受 baseline+eligible 的回执 | 0.05 人日 |
| P10 | 功能断言不足以承担 `groupE2e` 职责（缺去重/聚合、memberCount） | design.md 去重与聚合；`GroupService.dedupe` | 已修：ADR-0021 §6 固定三条断言（收件人各一条、A 视图一行且 delivered、16 进程 memberCount=16） | 0.25 人日 |
| P11 | 文件用现在时称「关闭 P4」，但验收尚未发生 | review-quality「closure evidence」 | 已修：补充开头改为「定义关闭 P4 的口径；P4 在回执存在前保持未关闭」 | 0.02 人日 |
| P12 | 回执丢了 design 要求的密文字节数 | design.md 性能门 | 已修：ADR-0021 §4/§5 增加 `ciphertext_bytes_p50` | 0.05 人日 |
| P13 | 200 条 warmup 无依据；轮询间隔未写；15 个 drain 值求 p95 无信息量 | S1 先例；verification.md | 部分修：warmup 200 为 owner 批准的口径，保留并记录与 S1 的 1,000 不同（理由：约束 check.sh 总时长）；轮询 25ms 写死；drain 记 15 个值 + max/median | 0.1 人日 |
| P14 | 回执相对根可能落到 `server/tmp/checks` | build.mill cwd=moduleDir；.gitignore | 已修：ADR-0021 §5 沿用 `S1E2E.receiptRoot` | 0.02 人日 |
| P15 | 论证：强断言与「可经 owner 降级」矛盾 | R7 | 已修：见 S15 | 0.02 人日 |
| P16 | 论证：成本变更与专用主机替换未记 | 证据纪律 | 已修：见 S16 | 0.05 人日 |
| P17 | 论证：z1 事实无仓内锚点 | 证据纪律 | 已修：见 S17 | 0.02 人日 |

### 本轮复审

修复后只复审修复 diff 与未关闭项：Standards 关闭 S1–S12、S14–S17，S13 维持驳回；Spec 关闭 P1–P2、P4–P12、P14–P17，P3 以记录结案、P13 以「owner 批准口径 + 记录差异」结案。P1=0，停止评审，进入实现。
