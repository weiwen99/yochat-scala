# Plan 0017 design review findings

append-only。对象、版本与覆盖范围每轮记录；关闭不了的发现标为未关闭并升级。

## Round 1（2026-12-03）

对象（路径 + sha256）：
- `.scratch/s5-file-transfer/spec.md` `8320d3fc…40`（137 行）
- `docs/adr/0016-s5-platform-and-transport-boundary.md` `cfcd0bec…56`（54 行）
- `docs/adr/0017-file-transfer-protocol-and-storage.md` `b1d18a70…04`（100 行）
- `docs/plans/2026/12/0017-s5-file-transfer/design.md` `cda9cb81…93`（251 行）
- 基线 HEAD `9edca14`。

三轴并行：Standards（6 P1 / 15 P2 / 12 P3）、Spec（7 P1 / 13 P2 / 8 P3）、Argument review（3 P1 / 6 P2 / 6 P3）。下表按主题合并重复项，保留原编号。

| # | 级别 | 原句与位置 | 规则 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- | --- |
| R1-01 | P1 | design:128「`hello` / `hello-ack`…任一不满足回 `unauthorized`」；ADR-0017:34 | ADR-0003:51 无匹配/未授权不回应用层响应 | 未建立关系的设备也能拿到回帧与可区分错误，扩大可达面 | fix：ADR-0017 §2 第 2 步改为回帧前校验、静默丢弃；design §3 同步；负向用例「非联系人无回帧」 | 0.5 人日 |
| R1-02 | P1 | design:176–177、ADR-0017:84 的锁序从 `sessions` 开始 | D7；ADR-0007:169、ADR-0012:128 | 漏 `invitations`/`contacts` 与授权读表，声称「只碰 file_*」不成立 | fix：design §8 与 ADR-0017 §5 改用完整锁序；授权读表在写事务外；删除「只碰 file_*」的绝对说法 | 0.5 人日 |
| R1-03 | P1 | design:57「A2 可以共享与取回」；ADR-0017:99；spec:99 | ADR-0010/0011 伴随设备只读 | 让 A2 发业务数据面，越过既有 ADR，且未记录例外 | fix：S5 文件面只在主力设备；A2 只显示卡片；spec、design、ADR 同步 | 0.5 人日（省去 2–3 人日） |
| R1-04 | P1 | ADR-0017:76 `content_id`/`chunk_root`/`temp_path` 明文；`sealed_meta` 无 AAD | ADR-0007:136、:120 | 离线读库可拿到内容指纹；密封列可被换行 | fix：`content_tag = HMAC(contentId)` 明文索引，原始哈希/大小/路径进 `sealed_meta`；逐列写 AAD 域；design §8、ADR-0017 §5 | 1 人日 |
| R1-05 | P1 | ADR-0017:21–23「新增两种中继载荷」无复用论证 | D2 | 看不出为什么不能复用会话棘轮/配对握手 | fix：ADR-0017 §2 增「为什么不复用」四段（序号/窗口、无会话、rekey、配对形状） | 0.5 人日 |
| R1-06 | P1 | design:170 只有全局 32 MiB/s | REQ_DCB0NBAAA0AD554V 每请求方上行/内存 | 一个联系人仍可压满上行 | fix：每请求方 8 MiB/s、4 MiB 在途；负向用例「单请求方被压到上限，另一请求方仍可取」；ADR-0017 §6、design §7 | 1 人日 |
| R1-07 | P1 | design:136「必须等于发送时记录的块哈希」；accept 无逐块哈希 | REQ_7ASSB68RBP1REDMT | 接收方拿不到逐块参考值，只能整文件失败；多源坏块无法归因 | fix：`chunkRoot` 改为 Merkle 根；`chunk` 帧带 `leafHash` + proof；接收方逐块验证；ADR §2/§4、design §4 | 1.5 人日 |
| R1-08 | P1 | design:123 `open` 只有 sendId/shareId+path | REQ_WF02KZAEBDF6Z7XP | 镜像没有 sendId/shareId，无法被请求 | fix：`open` 增加 `(contentId, sourceDevicePub, lease)`；ADR §2/§4、design §6 | 1 人日 |
| R1-09 | P1 | design:161 镜像只看本机同意 | REQ_E2E85RRHP5Q0YK7Z、REQ_SQ2PCMRK0KXMYHDB | 撤销/过期/分组变更后镜像仍可取 | fix：源签发 ≤5 分钟租约，镜像凭租约提供；租约时延写已知约束；ADR §4 | 1.5 人日 |
| R1-10 | P1 | design:62/171 删除「网络地址」字段 | REQ_MDFC477C3YZ025YP | 产品承诺少一项且无签字；「不伪造 IP」是自设靶子 | fix：spec 已知约束 12 + 待拍板 5；design 验收 8；删「不伪造 IP」 | 0.2 人日 |
| R1-11 | P1 | design:155 共享变化后重新计算 contentId 继续提供 | REQ_P5MF7948P6D5ZFDD（含共享） | 旧内容标识下的数据不一致 | fix：共享是活引用；旧 contentId 回 `changed`，新版本用新 contentId 开新下载；传输中变化块校验失败；design §5、验收 2 | 0.5 人日 |
| R1-12 | P1 | design:148 `list(shareId…)` 无「有哪些共享」协议 | REQ_EZN5NZFG4287AF2T、REQ_ZMQ37JWBGTS1557S | 浏览无法起步；离线设备条目无来源 | fix：增 `shares` 控制操作；离线只显示设备级「暂不可用」；REQ5 因 A2 裁剪标部分 | 1 人日 |
| R1-13 | P2 | ADR-0017:9「五种」；design:40「七种」 | 证据纪律 | 现有 8 种载荷；旧中继静默丢弃未知 kind | fix：改 8 种；已知约束 10 与 ADR-0016 §3 写旧中继丢弃 | 0.2 人日 |
| R1-14 | P2 | ADR-0016/0017 标 accepted，design 仍 draft | Y6；AGENTS §7 | 审后改已接受 ADR 造成 append-only churn | fix：两份 ADR 改 proposed；冻结时同批改 accepted | 0.1 人日 |
| R1-15 | P2 | design:224–227 性能门双阈值、未写 harness | R5；engineering.md:88 | 59s 同时 PASS/FAIL；RSS 口径不明 | fix：单阈值、固定 64 MiB、warmup 后 3 次中位、写 `files.bench`；spec 与 design 一致 | 0.5 人日 |
| R1-16 | P2 | design:22 新模块无 build/gate 接线 | engineering.md:11、Y3 | 新模块无 format/fix/purity 门 | fix：S5-A 第 0 张工单；`check.sh` 加 `files.*`；engineering.md 模块布局一行 | 0.5 人日 |
| R1-17 | P2 | design:137 确定性 nonce 未标偏离 | ADR-0006:52；D8 | 与「每 key 一次 + 随机 nonce」相反，读者无法判断是否有意 | fix：ADR-0017 §2 明确偏离与安全依赖；design §3 同步 | 0.2 人日 |
| R1-18 | P2 | design 无 Quint 说明 | Y2；AGENTS:67 | 最大协议新增无模型层结论 | fix：design「协议模型」段：Q1–Q6 不变，不新增模型，理由与替代测试 | 0.25 人日 |
| R1-19 | P2 | design:132 未拒绝全零共享密钥 | ADR-0006:49 | 低阶点可派生双方已知密钥 | fix：ADR-0017 §2、design §3 加全零拒绝 + 单测 | 0.1 人日 |
| R1-20 | P2 | design:153 返回 `mtime`；ADR:60 返回 `contentId`；两处字段集冲突 | REQ_X6GEB41KB2VVNW2Z | 元数据外泄与实现分歧 | fix：`list-result` 只回 name/isDir/size/cursor；跳过项进诊断；ADR 与 design 一致 | 0.1 人日 |
| R1-21 | P2 | ADR-0017:76 `send_id BLOB PK` | D9；单写者 | 对端选择的 id 可覆盖他行 | fix：PK `(direction, peer_device_pub, send_id)`；冲突拒绝 | 0.25 人日 |
| R1-22 | P2 | design:168 无 `started_at` 前导索引 | engineering.md:75 | 纯时间范围聚合/删除全表扫描 | fix：`transfer_records(started_at)` + EXPLAIN 断言 | 0.1 人日 |
| R1-23 | P2 | ADR-0017:81 `mirror_consents` 一行两义 | 单行单事实 | 源侧「谁是镜像」与镜像侧「谁可以取」撞键 | fix：拆 `mirror_registrations` 与 `mirror_consents`；表数 +7 | 0.3 人日 |
| R1-24 | P2 | ADR-0017:78–81 多数表无 PK；`transfer_progress` 以 content 为键 | D7；Y3 | 两源并发写同一进度 | fix：全部声明 PK；`transfer_progress.download_id` PK；多源共享一个 bitmap | 0.25 人日 |
| R1-25 | P2 | ADR-0017:41「设备吊销后立即失效」 | ADR-0011:93；D6 | 吊销是签名快照，收到前不生效 | fix：改为「收到新的签名设备列表后生效」+ 已知约束 | 0.1 人日 |
| R1-26 | P2 | design:110 生命周期帧无密钥/签名；仅本机删除语义未定 | D8；ADR-0015:19 | 可伪造延期；仅本机删除会公开撤销 | fix：源设备签名 + `revision` 单调；传播删除才撤销；重试 3 次；错过帧下次 open 纠正 | 0.5 人日 |
| R1-27 | P2 | ADR:15 文件块在 quote 之前；design:99 在 quote 之后 | 单一字节序 | 两处实现互不可读 | fix：统一为 order → quote → file → binding；`fileFlags` bit0 | 0.1 人日 |
| R1-28 | P2 | ADR:32 `yochat-file-v1`；design:132 两个 info | D8 | 密钥标签不同即握手失败 | fix：统一 `yochat-file-control-v1` / `-chunk-v1` | 0.1 人日 |
| R1-29 | P2 | design:155 需要发送时 mtime；`file_sends` 无该列 | 表结构可行性 | `changed` 检测无处安放 | fix：`sealed_meta` 含 `sourceMtime`/`sourceSize` | 0.2 人日 |
| R1-30 | P2 | ADR:34 六个 reject 原因；design:186–196 九个错误码 | 单一错误枚举 | `changed`/`integrity` 同现象两码；`outside-root` 不在 ADR | fix：统一 10 个码；块不符 `integrity`；源变化 `changed`；错误表绑定需求 | 0.2 人日 |
| R1-31 | P2 | design:202 副本开关无磁盘占用说明 | REQ_CEMPWSR9M6FEV0NM 验收 | UI 验收缺一句 | fix：design §10 与验收 1 增加 | 0.1 人日 |
| R1-32 | P2 | design:153 越界符号链接只记诊断 | REQ_ERJ5K0EGCWBKVRFY 验收 | 共享方看不到明确提示 | fix：共享设置页汇总跳过项；诊断只含 shareId + 原因码 | 0.3 人日 |
| R1-33 | P2 | design:167 每次 `open` 记一行 | REQ_W3D5CMFZVPY859BV 验收 | 多源/续传把一次下载计多次；成功归属错 | fix：`download_id` 由请求方生成；成功以 `complete` 为准；汇总按 `download_id` 去重；验收 7 | 1 人日 |
| R1-34 | P2 | design:138「sanitized name」未定义；前缀判断未定 | D9；REQ_X6GEB / REQ_ERJ5 | 对端文件名可越出下载目录；字符串前缀误判 | fix：净化规则、分量级 `Path.startsWith`、异常不回显路径；测试 `a\b`/超长/控制字符 | 0.8 人日 |
| R1-35 | P2 | ADR:18「A2 才能显示文件卡片」；`companion_messages` 无描述符列 | ADR-0010 | A2 无处存描述符 | fix：同步写 A2 的 `file_sends`（只显示，不取回）；`CompanionView` 关联 | 0.4 人日 |
| R1-36 | P2 | design:240「速度高于单源」无测量 | REQ_WF02 验收；R5 | relay-only 下不结构性成立 | fix：功能门「块来自 ≥2 源且一致」；速度只观测；spec 待拍板 8 | 0.25 人日 |
| R1-37 | P2 | ADR-0016:23/40「不是永久否决」 | Argument review：无主的反驳 | 回答一个没人提出的「永久」主张 | fix：删除框架，只留重开条件 | 0 |
| R1-38 | P2 | ADR-0016:19「纯 JVM 路线…」 | Argument review：范围放大 | 路线 B 也是纯 JVM 且不需要 C 的组件 | fix：限定为路线 C；补 B 为何不进 S5；按条件选路 | 0.1 人日 |
| R1-39 | P2 | ADR-0016:29「按调研的顺序」 | Argument review：无源顺序 | 调研 §9 是条件建议，不是固定顺序 | fix：改为条件选路；E 补 A-first gate | 0.1 人日 |
| R1-40 | P2 | ADR-0017:9 列 14 条却写 15 条 | 证据纪律 | 漏「浏览目录树」 | fix：补入 | 0 |
| R1-41 | P3 | ADR-0016:35「ADR-0014 明确把目标平台列为…」 | 误归属 | 目标平台清单在可行性研究 §8 | fix：改归属 | 0 |
| R1-42 | P3 | design:210「旧实现的 15 条文件传输测试」 | 证据纪律 | 15 是需求数，不是测试数 | fix：改「数量未核」；S5 另建 test-parity | 0 |
| R1-43 | P3 | design:53 七项排除都归 ADR-0016 | 误归属 | ADR-0016 只覆盖手机端/直连 | fix：拆分来源 | 0 |
| R1-44 | P3 | design:146「用户 home 根本身？」 | 文档冻结 | 未决问号 | fix：允许 home 根 + 警告，删问号 | 0 |
| R1-45 | P3 | spec:6 转述 ADR-0014 少了「或明确不做」 | 强度保持 | 把许可选项写成唯一 ADR | fix：补全 | 0 |
| R1-46 | P3 | spec:56「测试计 `*/src`」 | 口径 | 测试实际在 `*/test` | fix：改口径 | 0 |
| R1-47 | P3 | design:110 延长上限 30 天未记录 | D5/Y1 | 需求无上限 | fix：spec 待拍板 3 写明 | 0 |
| R1-48 | P3 | design:239 共享验收缺「不产生消息/副本」 | REQ_07ZTR 验收 | 缺断言 | fix：验收 4 补 | 0 |
| R1-49 | P3 | design:169 记录不自动过期未答增长 | spec 待确认项 | 增长可接受性未答 | fix：已知约束 14 + 待拍板 9 | 0 |
| R1-50 | P3 | design:161 同意粒度取「请求方 + 内容」 | REQ_WF02「或」 | 选择更严格但未记录 | fix：design §6 写明；不改需求强度 | 0 |
| R1-51 | P3 | design:155 源变化只靠 stat | REQ_P5MF 待确认项 | 同尺寸同秒改写可漏检 | fix：写明 `stat` 先判、块哈希兜底；漏检条件写已知约束 | 0.2 人日 |
| R1-52 | P3 | ADR-0017:59 `root_path` vs 表列 `sealed_root` | 命名一致 | 两个列名 | fix：统一 `sealed_meta` | 0 |
| R1-53 | P3 | design:60 目录上限 100,000 vs 门 10,000 | R5 | 门只覆盖 10% | fix：上限降为 10,000，与门同量级 | 0 |
| R1-54 | P3 | design:22 传输状态机未说纯度 | AGENTS:53；D2 | 可能被读成第二套运行时 | fix：design §1 写 `step/event` 形状与持久状态位置 | 0.2 人日 |
| R1-55 | P3 | design:170「上行 32 MiB/s（可配常量）」与 config +2 冲突 | D1 | 配置计数不一致 | fix：全部上限为常量，config 只留两个默认有效期 | 0 |

**Round 1 裁决摘要**：R1-01…R1-36 全部 fix；R1-37…R1-40 全部 fix；R1-41…R1-55 全部 fix 或按上表处理。无 reject。对象在修订后进入 Round 2 复审。

## Round 2（2026-12-03）

对象：修订后的四份文档（见下轮 hash）与上表关闭项。复审范围只含修订 diff 与 R1 关闭证据，不全文重审。

（结果见下节）

## Round 2 结果（2026-12-03）

对象（修订后，路径 + sha256）：
- `.scratch/s5-file-transfer/spec.md` `85394f7a…74`（156 行）
- `docs/adr/0016-…boundary.md` `5293ce04…d0`（55 行）
- `docs/adr/0017-…storage.md` `b600e1b1…07`（123 行）
- `design.md` `ee681e8f…04`（265 行）

复审范围：R1-01…R1-55 的关闭证据与修订引入的新矛盾，不全文重审。

**总览**：R1-01…R1-55 中 43 项关闭、12 项部分关闭、0 项未关闭。新发现 1 P1、9 P2、5 P3。

### 新发现与处置

| # | 级别 | 原句与位置 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- |
| N-01 | P1 | ADR-0017:92 `file_sends` AAD 含 `message_id` | 违反 ADR-0007:135「messages.id 不进 AAD」；A2 没有 `messages.id`，无法写行 | fix：AAD 改为 `send_id | direction | peer_device_pub | conversation_id`；两个密封列各一域；A2 的 `message_id` 填 `source_id`；ADR §1/§5、design §2 | 0.3 人日 |
| N-02 | P2 | 两个密封列共用一个 AAD 域；AAD 未绑 `peer_device_pub` | 换列/换行仍可解密 | fix：`file-send-meta/v1` 与 `file-send-leaves/v1` 分开；AAD 补齐 PK 全分量 | 0.2 人日 |
| N-03 | P2 | `store.fileIndexKey` 未定义 | 实现各自派生；`content_tag` 的相等泄露无承接 | fix：ADR §5 写 `HKDF-SHA256(databaseKey, info="yochat-store/file-index/v1")`；已知约束 15 写相等泄露 | 0.2 人日 |
| N-04 | P2 | 生命周期帧在「握手明文/握手后密封」之间无位置；`revision` 无列 | 撤销/延期无载体；重放保护落不了地 | fix：ADR §2 定义为免会话自签名 `FileControl` 子类型；`file_sends.revision` 列；design §2 | 0.3 人日 |
| N-05 | P2 | 共享 `open` 无 `contentId`，`changed` 分支不可达 | 文本写了提供方判定但协议没有字段 | fix：`open` 增加可选 `expectedContentId`；ADR §2/§3、design §5 | 0.2 人日 |
| N-06 | P2 | `accept.mirrors` 同时说「列镜像」与「不透露谁下载过」；未按联系人过滤 | 验收 5 的非联系人握手会被静默丢弃，多源不可达 | fix：登记即「可被发现」的同意；未登记不透露；镜像必须是请求方联系人；已知约束 18；验收 5 改为 A/B/C 互为联系人 | 0.5 人日 |
| N-07 | P2 | 「完整锁序」仍缺 5 张表；`conversations` 位置与 ADR-0012 相反 | 实现漂移；「完整」不可兑现 | fix：采用 ADR-0012:118–125 的 messages 组次序；`devices`、`device_sync`、`blocked_peers`、`peer_device_lists`、`companion_deletions` 标为写事务外；ADR §5、design §8 | 0.2 人日 |
| N-08 | P2 | 「必须等于存储的叶子」只对 sendId 成立 | 共享/镜像没有叶子落点 | fix：叶子来源分三路（发送 `sealed_chunk_hashes`、共享/镜像 `open` 时现算并内存保持） | 0.1 人日 |
| N-09 | P2 | 错误码实际 9 个，关闭证据写 10 个；ADR 只出现 4 个 | 单一枚举不成立；hello/open 阶段混在一行 | fix：统一 9 个码；ADR §2 写完整枚举与阶段；design §9 加规则列 | 0.2 人日 |
| N-10 | P2 | `file_share_grants.scope_id` 可空，PK 不是键 | 同一共享可写多条 `all` 行 | fix：`scope_id NOT NULL`；`all` 用 32 字节零值；ADR §5 | 0.15 人日 |
| N-11 | P3 | Merkle 证明无顺序位；「16 个哈希」与 32,768 叶子不符 | 两种实现互不可验 | fix：ADR §2/design §4 写证明顺序与奇数提升；改为 15 | 0.15 人日 |
| N-12 | P3 | design 仍写 `toRealPath(sealed_root)` | 列名不存在 | fix：改为解密 `sealed_meta` 取绝对根路径 | 0 |
| N-13 | P3 | ADR-0016 无 A2 句 | 读 ADR-0016 会以为 S5 完全不动手机 | fix：ADR-0016 §2 增「A2 只显示卡片，不构成移动端文件传输」 | 0.1 人日 |
| N-14 | P3 | 「两轴评审」与实际三轴不一致 | 冻结门漏 Argument 轴 | fix：三份文档统一为「三轴（Standards / Spec / Argument）」 | 0 |
| N-15 | P3 | 关闭证据 4 处超过文本现状（R1-12/21/33/51） | 下轮读者会以为无需再动 | fix：本轮追加修正：R1-12、R1-21、R1-33、R1-51 改记「部分关闭」；正文补 `shares`/冲突行为/六项汇总/`stat` 先判与漏检约束 | 0.3 人日 |

### R1 关闭度修正（append-only）

- R1-12：部分关闭 → 本轮已在 spec 标 `REQ EZN` 部分、加替代验收 9；关闭。
- R1-21：部分关闭 → ADR §5 增入站冲突行为（同键同描述符幂等，不一致拒绝 `integrity`）；关闭。
- R1-33：部分关闭 → 验收 7 改为六项数字；`transfer_records` 口径写明；`download_id` 客户端可抬高计数记已知约束 19；关闭。
- R1-51：部分关闭 → design 已知约束 17 写 `stat` 先判与同尺寸同秒漏检；关闭。

### 待 Round 3

修订后的文档进入 Round 3，只复审 N-01…N-15 的关闭证据与新矛盾。P1=0 且连续两轮新增发现数下降时冻结。

## Round 3 结果（2026-12-03）

对象（修订后，路径 + sha256）：
- `.scratch/s5-file-transfer/spec.md` `ec9dc13b…58`
- `docs/adr/0016-…boundary.md` `e13dea90…95`
- `docs/adr/0017-…storage.md` `a1b18ccb…51`
- `design.md` `f02507e0…94`

复审范围：N-01…N-15 的关闭证据与最新修订引入的新矛盾。

**总览**：N-01…N-15 中 13 关闭、1 部分（N-08）、1 未关闭（N-14）。新发现 1 P1、2 P2、4 P3。

| # | 级别 | 问题 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- |
| NF-01 | P1 | 镜像没有 `contentId → 本地最终路径` 的持久落点，七张表无法应答镜像 `open` | fix：新增第八张表 `mirror_contents`（镜像设备写，密封 `contentId/本地路径/显示名/size/chunkRoot`）；`mirror_registrations` 仍只记「谁是镜像」；表数改 +8；锁序加 `mirror_contents`；ADR §5、design §6 | 0.5 人日 |
| NF-02 | P2 | ADR-0016 仍写「两轴评审」 | fix：改「三轴（Standards / Spec / Argument）」 | 0 |
| NF-03 | P2 | 生命周期帧免会话明文，但 spec/design 的加密口径未同步 | fix：spec 已知约束 9、design 已知约束、design §3 增「除免会话生命周期帧外」并列出可见字段 | 0.1 人日 |
| NF-04 | P3 | 握手图的 `open` 缺 `expectedContentId` | fix：图中改为 `shareId+path+expectedContentId?`；`accept` 补 `displayName`/`sourceDevicePub` | 0 |
| NF-05 | P3 | 镜像同意记 `contentId` 而非 `content_tag` | fix：design §6、ADR §4 改为 `content_tag` | 0 |
| NF-06 | P3 | `sealed_chunk_hashes` 未声明可空，A2 写行会失败 | fix：ADR §5 注明只由发送设备 outbound 行填写，其余 NULL | 0 |
| NF-07 | P3 | design 状态行仍写「待第 2 轮复审」 | fix：改为「第 3 轮三轴评审后修订，待冻结」 | 0 |

**R1/N 关闭度**：N-08 因 `mirror_contents` 落地而关闭；N-14 因 ADR-0016 改三轴而关闭。

### Round 4

修订后的四份文档进入 Round 4，只复审 NF-01…NF-07 与新矛盾。目标：P1=0，新增发现数连续下降，然后冻结。

## Round 4 结果（2026-12-03，冻结）

对象：修订后的四份文档；复审 NF-01…NF-07 的残余与新矛盾。

- **NF-01**：关闭。`mirror_contents` 以 `(content_tag, mirror_device_pub, source_device_pub)` 为 PK，AAD 绑全分量；镜像设备写入；表数在 spec/design/ADR 统一为 +8；ADR 与 design 的锁序都含 `mirror_contents`；design §1 改「八张表」。
- **NF-02…NF-07**：全部关闭。三轴口径统一；生命周期帧明文范围在 spec/design/ADR 三处一致（含 `sourceDevicePub`、时间戳、签名）；握手图 `open` 含 `expectedContentId`、`accept` 含 `displayName`/`sourceDevicePub`；镜像同意键为 `content_tag`；`sealed_chunk_hashes` 声明为可空；状态行更新。
- **新发现**：P1=0；P2 两条为 NF-01 残句（ADR 锁序缺 `mirror_contents`、design §1 仍写「七张表」），已在本轮修复；P3 为 `content_tag` 本机语义与 `mirror_contents.status` 转移，已在 ADR §5 补一句。

**结论**：P1=0，连续两轮新增发现数下降（Round 2: 10 → Round 3: 7 → Round 4: 2，均为残句）。设计冻结，ADR-0016/0017 改 accepted。实现前仍需 owner 确认 spec §待拍板 1–12 与三波范围。
