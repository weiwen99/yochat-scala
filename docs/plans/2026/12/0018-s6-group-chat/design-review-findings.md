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
