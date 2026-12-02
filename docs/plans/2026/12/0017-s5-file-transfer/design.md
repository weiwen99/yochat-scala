# Plan 0017 design：S5 文件传输

- Status: **frozen**（2026-12-03；四轮三轴评审，P1=0）
- 前序：ADR-0003、ADR-0006、ADR-0007、ADR-0008、ADR-0010/0011、ADR-0012、ADR-0015、**ADR-0016（S5 平台与传输边界）**、**ADR-0017（文件传输协议与存储）**
- 来源：`docs/spec/product/file-transfer.md` 的 15 条需求；`.scratch/s5-file-transfer/spec.md`
- 范围：桌面（Electron + 浏览器）；relay-only；不做手机端、直连、群聊

## 规模与交付边界

基线（2026-12-03，`9edca14`，生产只计五个模块 `*/src`，测试计 `*/test`）：生产 24,669 行、测试 11,081 行、表 17 张。只计 `*/src`/`*/test`，不含 `shell/*.js`（2,534 行）与 `spike/src`（2,143 行）。

| 维度 | 需求给的 | 本计划产出 | 倍率 |
| --- | --- | --- | --- |
| 需求条数 | D 批 15 | 15（A6 / B5 / C4） | 1× |
| 表数 | 0（现 17） | +8 | n/a（基线 0） |
| 组件数 | 0 | +4 个界面区域 | n/a（基线 0） |
| 配置项 | 0 | +2（发送/共享默认有效期） | n/a（基线 0） |
| 工程师日 | 未给 | 25–35（估算） | — |
| 发布波次 | 1 | 3 | 3× |

- **波次 3×**：A 改消息载荷与设备级取回，B 改共享与路径边界，C 改多源、记录与限流。三者接口独立，可分别回退；C 依赖 A/B。
- **新模块 `files/`**：`server` 7,640 行、`store` 7,075 行，均已贴近 8,000 行模块上限。文件协议、路径策略、限流与传输状态机放进 `files/`（包 `yochat.files`），`server` 只接线，`store` 只加行级仓库。新模块复用 `Store`、`RelayClient`、`StoreCrypto`，不新建运行时、存储抽象或命令入口。S5-A 的第 0 张工单是 build 与门禁接线：`build.mill` 增加 `files` 模块，`check.sh` 增加 `files.checkFormat` / `files.fix --check` / `files.test` / `files.bench`，`docs/agents/engineering.md` 的模块布局加一行，纯核心检查与依赖检查覆盖新模块。
- **行数预算**（观测，不是门）：`files` +2,000–2,800 生产；`store` +750–900；`server` +120–180；`transport` +50–60；`core` +250–350；`ui` +1,200–1,600。测试 +2,500–3,500。`core` 的增量主要落在 `DataPayload.scala`（现 185 行）与新的 `FileDescriptor.scala`，不改 `AppStep.scala`（现 1,706 行）的大段结构。结项回填实测。
- **表 +8 的理由**：发送记录（消息 id + 内容指纹）、共享根、可见范围、下载/浏览记录、断点续传进度、镜像本地内容、镜像注册、镜像逐请求同意各一张；不新建第二套消息存储。镜像注册与请求同意必须分开，否则同一行会同时表示「谁是镜像」和「谁可以取」，授权会落到错的对象。
- **组件 +4**：发送卡片与文件选择、共享管理与浏览、传输台与同意框、记录与汇总。都是现有 Laminar 组件树的新叶子。
- **配置 +2**：本机偏好，不参与协议，不同步。其余上限是常量，不是配置。

## 状态与前序

S1–S4 已实现并推送（`9edca14`）。S4 交付了联系人分组与本人设备同步，S2b 交付了联系人可见的签名设备列表，S3 交付了搜索与十万条门。S5 复用这些事实：

- 共享可见范围用 S4 的 `contact_groups` 与 `contact_group_members`；分组增删成员立即影响可见性。
- 按设备组织共享用 S2b 的 `PeerDeviceList`：请求方知道对端有哪些设备、别名与吊销状态。S5 只有主力设备参与文件面，A2 只显示卡片。
- 文件消息复用 S1 的顺序、ACK、去重、rekey 与 S2/S3 的设备同步、删除。
- 聊天与文件共享同一条中继连接；中继语义不变，只新增载荷种类。

## 背景与缺口

1. 目前只能发文本；`DataPayload` 最高 v3，没有文件描述符。
2. 中继有 8 种载荷（Wire、Reply、RekeyRequest、RekeyAccept、DeviceSync、DeviceList、Fanout、FanoutAck），没有文件控制与分块。未知 kind 会被 `RelayPayload.decode` 拒绝、`RelayServer` 丢弃。
3. 存储没有文件发送、共享、可见范围、传输记录与续传进度。
4. UI 没有文件选择、文件卡片、共享浏览、下载进度、提供方传输台与记录。
5. 现有 `server` 与 `store` 模块接近 8,000 行上限，文件传输必须落在一个新模块里。

## 目标

- S5-A：把文件作为会话消息发送；默认引用源路径，可选独立副本；七天默认有效期；按块取回并逐块校验；源文件变化如实呈现；撤销；只暴露显示名与相对路径。
- S5-B：共享文件或目录；按设备组织；按分组/联系人/全部联系人设可见范围；逐层浏览；符号链接与 `..` 不越界；共享有效期与撤销。
- S5-C：同一内容从多台设备并发取回；非源头镜像逐请求同意；提供方进行中传输可见；下载/浏览记录与汇总；请求速率、并发、上行与内存上限；文件压力下聊天不受影响。

## 非目标与已知约束

- 手机端、直连不在 S5（ADR-0016）；群聊 8 条在 `requirements.md:174–181`，不在 S5；自动更新、安装包、Windows、签名公证在 `TODO.md` 的发布面，不在 S5。
- 文件只在提供设备在线时可取；中继不存储文件。
- 撤销不回收已取得的字节；不承诺物理擦除。
- 浏览器模式不能引用原路径：网页上传必然复制；目录共享与不复制发送只在 Electron 壳内可用。
- **A2 不参与文件面**：不下载、不共享、不应答 `FileControl`/`FileChunk`；只显示同步过来的文件卡片。这是 ADR-0010/0011 的只读边界，不是待补的洞。
- 跨收件人自动发现不做；镜像只经本人明示同意。
- 搜索不覆盖文件名。
- 单文件上限 8 GiB；目录单层上限 10,000 条目，超过截断并提示。
- 中继可见文件传输的载荷种类、帧数、时机与大小；内容与文件元数据在握手后加密，但免会话生命周期帧（sendId、action、revision、expiresAt）明文。
- 旧中继不认识新 kind，文件帧被静默丢弃；S5 要求客户端与中继同批升级。
- 提供方看不到请求方的真实网络地址（relay-only）；传输台显示「经中继 · 请求方地址不可见」与中继地址。
- 镜像撤销在租约到期后生效，时延 ≤5 分钟。
- 记录不自动过期；每条约 100 字节，十万条约 10 MB。
- `content_tag` 相等表示同一内容，离线读库可判内容相等，但拿不到原始哈希。
- 共享是活引用：目录新增文件自动出现；内容变化以新版本呈现；发送是时点引用。
- 发送侧源变化先用 `size`/`mtime` 判定；同尺寸同秒改写只能在传输中由块哈希发现。
- 镜像必须是请求方的有效联系人；不同收件人之间没有联系人关系时多源退化为单源。
- `download_id` 由客户端选择，恶意请求方可以抬高自己的下载计数；记录不是安全边界。

## 设计

### 1. 模块与数据流

```
ui/ ──HTTP/SSE──> server/ ──> files/ ──> transport/ (RelayClient)
                    │            │
                    └──> store/ <┘
core/ <── DataPayload v4 / FileDescriptor / Merkle 校验
```

- `core`：`FileDescriptor`、`DataPayload` v4、显示名与相对路径校验、分块参数校验、Merkle 根计算与验证。
- `store`：八张表、行级仓库、`Store` 上的窄 API、schema v8。
- `files`：握手、授权、分块、续传、路径策略、共享浏览、多源、限流、记录汇总。
- `server`：HTTP 路由、SSE 事件、把 `RelayPayload.FileControl/FileChunk` 转给 `files` 服务、把文件描述符接进 `AppStep`/`AppEffectExecutor`。
- `ui`：文件卡片、发送对话框、共享浏览、传输台、记录。
- `transport`：新增两种载荷与第三个入站队列。

`files` 的传输状态机沿用 `step(state, event) -> (state, effects)` 的形状：状态是内存中的 `Map[TransferId, Transfer]`，事件是入站帧、时钟、取消；字节读写与网络发送是 effects。它不是第二套持久状态机；持久状态只在 `transfer_progress`。

### 2. 文件消息

`FileDescriptor`（core）：

| 字段 | 类型 | 约束 |
| --- | --- | --- |
| `sendId` | 16 字节 | 随机；发送方与接收方都用它引用 |
| `contentId` | 32 字节 | 整文件 SHA-256 |
| `size` | u64 | 0..8 GiB |
| `chunkSize` | u32 | 固定 262,144 |
| `chunkCount` | u32 | `ceil(size / chunkSize)`，0 字节文件为 0 |
| `chunkRoot` | 32 字节 | 块哈希叶子的二进制 Merkle 根；0 块时为 `SHA-256(empty)` |
| `expiresAt` | u64 | 毫秒；发送时写入 |
| `sourceDevicePub` | 32 字节 | 持有文件并提供取回的设备 |
| `copy` | Bool | 独立副本 |
| `displayName` | string | UTF-8，发送侧净化后 ≤120 字节；不得等于 `.` 或 `..`；不含 `/`、`\`、NUL |

`DataPayload` v4 的布局：`version=4 | flags | [order] | [quote] | [file] | [binding] | body`。`flags` 允许 `Binding(1) | Order(2) | Quote(4) | File(8)`。文件块固定字段 + `displayName` 字符串；`copy` 编码在 `fileFlags` bit0。v1–v3 解码路径不变；v4 只接受 `File` 标志。没有文件标志的 v4 拒绝。

发送流程：

1. UI 调 `POST /api/files/send`：`conversationId`、`path`（Electron）或上传体（浏览器）、`copy`、`expiryDays`、`caption`。
2. `files` 校验路径：绝对路径、普通文件、可读、大小 ≤8 GiB；解析真实路径；计算每块 SHA-256、Merkle 树与 `chunkRoot`、`contentId`。
3. 若 `copy`：复制到 `data/files/<sendId>`（`rw-------`，fsync）；之后只读副本。若不复制：记录源路径与发送时 `size`/`mtime`（密封）。
4. 通过 `AppEvent.UserSend` 发一条带 `FileDescriptor` 的消息；`AppStep` 编 v4；`AppEffectExecutor` 在消息事务里写 `file_sends`。
5. 接收方 `AppStep` 解出描述符，`PersistInbound` 同事务写 `file_sends`（`direction=inbound`）。
6. `ApiJson.messageJson` 增加 `file` 字段；设备同步的消息记录带同一描述符，A2 写 `file_sends`（`message_id = companion_messages.source_id`）但禁用下载；`CompanionView` 按这个 id 关联卡片。

期限延长：发送方 `POST /api/files/sends/<id>/extend` 更新本地 `expires_at`，并给收件人设备发 `expire-update`。`revoke` / `expire-update` 是免会话的自签名 `FileControl` 子类型：含 `sendId`、`sourceDevicePub`、`action`、`revision`（单调递增）、`expiresAt`、时间戳与源设备 Ed25519 签名；不建 X25519、不加密。收件人校验签名者等于描述符的 `sourceDevicePub`，`revision` 不大于本机记录则忽略；`file_sends.revision` 保存高水位。撤销是单调终态，不能被 `expire-update` 复活。延长上限 30 天（待 owner 确认）。重试 3 次（约 15 秒）；错过帧的收件人在下一次 `open` 得到 `revoked`/`expired`。A2 不处理生命周期帧。

删除消息：传播删除时，同一事务里先写 `messages` 再标记 `file_sends.revoked` 并排队 `revoke`；「仅本机」删除不撤销发送。界面说明「删除消息会同时停止继续提供该文件」只在传播删除时出现。

### 3. 握手与授权

`FileControl` 是 JSON；握手阶段两条消息明文签名，之后全部 AEAD 密封；免会话的 `revoke` / `expire-update` 是例外，明文签名、不加密（含 sendId、sourceDevicePub、action、revision、expiresAt、时间戳与 Ed25519 签名）。

```
requester                         provider
   |-- hello(transferId, reqDev, reqEph, ts, sig) -->|
   |<-- hello-ack(transferId, provDev, provEph, reqDev, reqEph, ts, sig) --|
   |== controlKey/chunkKey = HKDF(X25519(reqEph, provEph), salt=transferId|reqDev|provDev) ==|
   |-- open(sealed: sendId | shareId+path+expectedContentId? | contentId+sourceDev+lease, downloadId, bitmap) -->|
   |<-- accept(sealed: contentId,size,chunkSize,chunkCount,chunkRoot,displayName,expiresAt,sourceDevicePub,mirrors) --|
   |<-- reject(sealed: reason) --|
```

- `hello` / `hello-ack` 用设备 Ed25519 签名；时间戳偏差 ≤5 分钟；`transferId` 16 字节随机。提供方保留 10 分钟内的 `transferId` 去重表（每个请求方最多 1,024 条），重复直接丢弃。
- **回帧前授权**：提供方收到 `hello` 后先校验请求方用户是有效联系人、未拉黑、请求方设备在对方签名的 `PeerDeviceList` 或会话对端主设备内。不匹配静默丢弃，不回 `hello-ack`、不落盘、不记录用户可见错误。共享/发送的具体可见性在 `open` 再判。
- `open` 的授权：发送按收件人；共享按 `all/group/contact` 实时判定；镜像按租约。每次 `open` 重判，不缓存。设备吊销在提供方收到新的签名设备列表后生效；未收到前旧列表内的设备仍可能取回，这是已知约束。
- 密钥：`HKDF-SHA256(shared, salt=transferId || reqDev || provDev, info="yochat-file-control-v1")` 与 `...-chunk-v1`。共享秘密全零拒绝，不派生密钥。控制帧 AEAD 随机 nonce，明文含 `seq`（每方向单调），重放/乱序拒绝；分块 nonce 由索引确定，索引只增不减。

### 4. 分块与续传

- 分块 256 KiB。提供方按请求读取文件，不整文件载入内存；读取后重新计算块哈希，必须等于该路径对应的叶子：发送路径来自 `sealed_chunk_hashes`，共享/镜像在 `open` 时现算并在内存中保持到传输结束；不等回 `changed` 并中止。
- `chunk-request` 最多 32 个索引；接收方在途窗口 8。`FileChunk` 明文：`index u32 | leafHash 32 | proofCount u8 | proof hashes | chunkBytes`；AEAD AAD = `transferId | index | chunkRoot`；nonce = `0u32 | index u64`。接收方先验 `leafHash == SHA-256(chunkBytes)`，再用 `proof` 验证到 `chunkRoot`。
- Merkle 树：叶子是每块 SHA-256；父节点是 `SHA-256(left || right)`；奇数节点原样上提，不复制。证明顺序由叶索引与该层节点数决定：自叶层向上，若当前索引为偶数且存在 `i+1` 则兄弟在右，否则在左；该层为奇数且当前为末位时原样上提、不消耗哈希。`chunkRoot` 在描述符与 `accept` 中；8 GiB / 256 KiB = 32,768 个叶子，树高 15，单块证明最多 15 个哈希。
- 接收方逐块写入临时文件 `data/downloads/.partial-<downloadId>`；位图写 `transfer_progress`。完成后整文件 SHA-256 必须等于 `contentId`，然后 `fsync`、原子改名为 `data/downloads/<sanitized name>`（重名加 ` (2)`）。
- 文件名净化：只保留 Unicode 字母/数字、`-`、`_`、`.`、空格；去掉控制字符、路径分隔符、前后点号；长度 ≤120 字节；保留名（`.`、`..`、`CON` 等）加前缀。落盘用净化后的名字，不拼接对端提供的路径分量。`java.nio` 异常只映射为 `storage`，不回显文件名或路径。
- 任一块失败：删除临时文件、清进度、记录失败、回 `abort`。用户取消同。
- 应用重启后按 `transfer_progress` 的位图继续；临时文件超过 7 天未完成则清理。
- 0 字节文件：`chunkCount=0`，`accept` 后直接 `complete`，整文件哈希为 `SHA-256(empty)`。

### 5. 共享与浏览

- `file_shares`：`share_id` 16 字节；`device_pub` 提供设备；`sealed_meta` 含绝对根路径、显示名、kind、文件 `contentId`/`size`；`expires_at` 可空；`status` active/revoked/expired。
- 注册共享：绝对路径必须是普通文件或目录；解析 `toRealPath`；拒绝 `/`、`/etc`、`/proc`、`/sys`、`/dev`；允许 home 根但界面警告；拒绝符号链接根。
- 可见范围：`file_share_grants` 可多条；`all` 表示全部有效联系人；`group` 指向 S4 分组；`contact` 指向单个用户。分组被删/墓碑 → 该条不再匹配。共享方自己永远可见。
- 浏览：
  1. `shares`：返回当前设备上对请求方可见的共享列表（`shareId`、显示名、kind、文件大小、expiresAt）。请求方先拿列表，再逐项 `list`。
  2. `list(shareId, relPath, cursor, limit≤200)`：载入共享并判定可见性与状态；解密 `sealed_meta` 取绝对根路径，`root = toRealPath(that path)`；`target = toRealPath(root.resolve(relPath))`；若 `relPath` 含 `..` 或 `target` 不以 `root` 为前缀（`Path.startsWith` 分量级）→ `outside-root`；列目录（名字排序，游标为最后返回的名字，单层上限 10,000，超过 `truncated=true`）。
  3. 每个条目只返回 `name`、`isDir`、`size`（文件）。符号链接先 `toRealPath`，越界则跳过；跳过的条目记诊断（shareId + 原因码，不含文件名），并在共享设置页汇总成可见提示。
- 打开共享文件：`open(shareId, relPath)`；重新做边界检查；`stat` 普通文件；计算 `contentId` 与 Merkle 树；返回与发送相同的描述符字段（`sendId` 位置用 `shareId+path` 代替）。
- 共享的源变化：共享是活引用。`open` 按当前文件计算 `contentId`；请求方带 `expectedContentId` 且与当前不一致时回 `changed`，必须用新 `contentId` 开新下载；传输中文件变化则块哈希不符，中止。源文件被删除或移动时，条目在浏览中标为不可用并说明原因。界面显示「源文件已变化，请重新获取」。

### 6. 多源与镜像

- `mirror_contents`：接收方完成下载后，UI 询问「允许把这份内容作为镜像提供给别人吗？」默认否；同意后本机写 `mirror_contents`（密封的 `contentId → 本地最终路径`、显示名、size、chunkRoot），并向源设备发 `mirror-register`（密封，含 `contentId`）。源设备记录 `(content_tag, mirrorDevice, sourceDevice)`。
- `accept.mirrors` 的每项是 `{devicePub, lease}`；只列已登记的镜像，不判断在线。登记本身是「可被其他请求方发现」的同意；未登记的下载者不透露。请求方对每台镜像走同一握手，`open` 带 `(contentId, sourceDevicePub, lease)`。
- `lease` 由源设备签名，含 `contentId | requesterUserPub | requesterDevicePub | sourceDevicePub | expiresAt (≤5 分钟) | nonce`。源设备只在发送/共享 active、未过期、请求方仍在可见范围时签发。镜像校验签名者等于 `sourceDevicePub`、该设备在源用户签名设备列表内、租约未过期；再按 `mirror_consents` 判定请求方：没有记录则弹同意框（一次/永远/拒绝），记 `(content_tag, mirrorDevice, requesterUser, requesterDevice)`；「永远」后同一组合不再问，改回立即生效。
- 撤销/过期在租约到期后对镜像生效；源设备撤销后不再签发新租约。镜像不缓存租约超过 `expiresAt`。
- 未登记为镜像的设备不出现在 `accept.mirrors`；源设备不透露未登记的下载者。镜像必须是请求方的有效联系人，否则 `hello` 被静默丢弃，多源退化为单源；这是跨收件人镜像的已知约束。
- 多源并发：接收方最多同时连 2 个源；每个源在途窗口 8；同一块只接受一个源的结果，所有源的块都必须验证到同一 `chunkRoot`。

### 7. 记录、限流与进行中视图

- `transfer_records`：提供方对每次 `open`（download）与每次 `list`（browse）写一行；`download_id` 由请求方生成，一次逻辑下载一个，多源/续传沿用。成功以收到 `complete` 为准。汇总按 `download_id` 去重：下载次数、去重人数、成功次数、成功人数、浏览次数、去重浏览人数。`download_id` 由客户端选择，恶意请求方可以抬高自己的计数；记录不是安全边界。
- 汇总 SQL 按 `content_tag`、`peer_user_pub`、`started_at` 过滤；索引 `(content_tag, started_at)`、`(peer_user_pub, started_at)`、`(started_at)`；聚合与按时间段删除都走索引，提交 `EXPLAIN QUERY PLAN` 断言。
- 删除记录：用户可删除全部或按时间段；这是唯一删除路径，不自动过期。
- 限流：每请求方设备并发 2、在途块 8、上行 8 MiB/s、在途缓冲 4 MiB、浏览 1 次/秒（突发 4）；全局并发 4、上行 32 MiB/s、打开文件句柄 ≤32、文件队列 64 MiB / 256 帧。超限回 `busy` 或排队；文件队列与聊天队列分离。
- 进行中视图：提供方内存中的活动传输表，含请求方用户/设备、速率、已发送字节、当前共享内相对路径、开始时间、中继地址；不含请求方网络地址（relay-only）。传输结束移除。
- 诊断：`/api/files/stats` 返回被拒绝/排队计数、活动传输数、队列水位；被拒绝的路径越界只含 `shareId` 与原因码。

### 8. 锁序与事务

完整锁序（沿用 ADR-0007/0012 前缀）：
`invitations → contacts → sessions → messages → message_order → delivery_receipts → companion_messages → conversations → message_quotes → contact_groups → contact_group_members → file_sends → file_shares → file_share_grants → transfer_records → transfer_progress → mirror_contents → mirror_registrations → mirror_consents → meta`。`devices`、`device_sync`、`blocked_peers`、`peer_device_lists`、`companion_deletions` 不在文件写事务内；授权读取在独立短事务/读事务完成。

- 文件消息落盘在既有消息事务里顺带写 `file_sends`；不先取 `file_sends` 再取 `messages`。
- 删除消息与撤销发送在同一事务：先 `messages` 后 `file_sends`；仅本机删除不写撤销。
- 共享/记录/进度各自短事务，不持有消息锁；不跨事务持有文件句柄。
- 授权读取的 `contacts`、`blocked_peers`、`peer_device_lists`、`contact_groups` 在读事务或独立短事务里完成，不进入文件写事务。
- 文件读取在事务外进行；事务只写元数据。

### 9. 失败模式与错误码

| 场景 | 错误码 | 行为 | 规则 |
| --- | --- | --- | --- |
| 提供方离线 | `unavailable` | UI 标暂不可用 | 可用性 |
| 文件过期 | `expired` | 不读磁盘 | REQ_V18R6 |
| 撤销 | `revoked` | 不读磁盘 | REQ_E2E8 |
| 源文件被修改/移动/删除（发送） | `changed` | 不提供不一致数据 | REQ_P5MF |
| 共享条目内容标识变化/删除/移动 | `changed` | 提示用新版本重新获取；删除/移动标不可用 | REQ_P5MF |
| 块哈希或 Merkle 证明不符 | `integrity` | 中止、删临时文件、不落最终文件 | REQ_7ASS |
| `hello` 非联系人/拉黑 | 无帧 | 静默丢弃 | ADR-0003 |
| `open` 未授权/分组外 | `unauthorized` | 不透露内容是否存在 | REQ_ZMQ |
| 提供方忙 | `busy` | 请求方有界退避 | REQ_DCB0 |
| 共享路径越界 | `outside-root` | 拒绝并记诊断 | REQ_ERJ5 |
| 磁盘满/写失败 | `storage` | 清理临时文件 | 可用性 |
| 中继断开 | `unavailable` | 传输失败，保留进度，可重试 | 可用性 |

错误码只进诊断与界面；不写文件名、路径、内容哈希到日志。`hello` 阶段的非联系人请求不产生任何帧或用户可见错误。

### 10. UI

- 聊天输入区：回形针、文件选择、副本开关（旁注「将占用额外本地空间」）、有效期（1/7/30 天）、说明文字。发送后立即出现文件卡片。
- 文件卡片：显示名、大小、剩余有效期、状态、下载按钮、进度、取消、延长（1/7/30 天，受 30 天上限）。撤销/过期/源变化各自有明确文案。A2 的卡片显示「文件 · 在主力设备取回」，按钮禁用。
- 共享：联系人详情新增「共享」；顶层按设备（别名、在线/离线）；目录逐层；下载。自己的共享在「设置 · 共享」管理：添加文件/目录、范围（全部/分组/联系人）、有效期、撤销；越界符号链接的跳过项在这里汇总提示。
- 传输台：进行中（请求方用户/设备、速率、字节、相对路径、中继地址与「请求方地址不可见」）、同意框（一次/永远/拒绝）、记录与汇总。
- 浏览器模式：文件选择上传后提示「网页模式会复制一份」；目录共享入口禁用并说明需要桌面应用。

## 测试规格等价

S5 全部为新增能力，不改 S1 的 16 条行为契约（注册表 `server/test/src/yochat/server/e2e/S1E2E.scala`）。旧实现的文件传输测试（数量未核）只作行为参考；D 批在 `docs/plans/2026/11/0001-yochat-rewrite/test-parity.md` 已标为 T1 不映射，S5 另建 `test-parity.md`。每条核心保证至少一条负向用例：

- 路径：`..`、绝对路径、越界符号链接、`a\b` 文件名、超长名被拒绝；共享根外文件取不到。
- 完整性：篡改一块 → 只拒绝该块并换源/中止；整文件哈希不符 → 中止且无最终文件；Merkle 证明伪造被拒绝。
- 授权：非联系人 `hello` 无回帧；被拉黑、分组外、吊销设备 → 拒绝；主设备与列表内设备 → 允许。
- 生命周期：过期、撤销、源变化 → 拒绝且不提供新内容；镜像租约过期 → 拒绝。
- 限流：每请求方上行/并发上限生效；文件压力下 100 条聊天消息仍 <5s。
- 续传：中断后按位图继续；重启后继续；最终逐字节一致。
- 多源：两块来自不同源、逐块验证、整文件一致；未登记镜像不出现在候选。

## 性能门

- 现有门不变：1,000 条两进程 <5s、10,000 条协议回放 <50s、10,000 条两进程 <60s、空闲内存 ≤800MB、十万条搜索门。
- 新增 `files.bench`（m1，固定 64 MiB 文件，warmup 后 3 次取中位）：
  - 单源经本机中继取回 64 MiB <60s；
  - 同一时段 100 条聊天消息 <5s；
  - 64 MiB 传输期间提供方进程 RSS 增量中位 ≤256 MiB；
  - 10,000 条目目录列举 p95 <2s。
- 多源速度是观测，不是门：记录单源与双源 p50；relay-only 下两源共享同一中继链路，不承诺必然提速。功能门是「块来自 ≥2 个源且整文件一致」。
- 回执存 `tmp/checks/`；超阈值非零退出。

## 协议模型

Q1–Q6 不变；S5 的文件协议不新增 Quint 模型。理由是它是设备级请求/响应与分块传输，不改现有消息状态机；其安全性质（授权、块完整性、续传状态、租约过期）由 Scala 状态机测试与属性测试覆盖。若 owner 要求模型级证明，另立一轮并签字。

## 取代的旧文档

本计划取代 `docs/spec/product/file-transfer.md` 作为实现来源的地位（该文件仍是只读产品需求快照）；取代 `docs/references/2026-11-20-yochat-reference-study/requirements.md` 的 D 批文件传输 15 条作为待办的地位。群聊 8 条继续留在后续。S1–S4 的行为契约与 ADR 不变。

## 验收

1. A 发送 64 MiB 文件 → B 下载逐字节一致；A 不产生额外副本（Electron 路径模式）；选择副本后源文件修改不影响 B；副本开关旁有磁盘占用说明；A 与 B 的卡片都显示剩余有效期；A 延长后 B 在下一个 `revision` 更新。
2. 不选副本修改源文件 → B 得到 `changed`，无部分文件；传输中篡改一块 → 中止；共享条目变化 → 旧标识下载失败并提示新版本。
3. 撤销/过期 → 新请求拒绝；界面含「已取得字节无法收回」。
4. 目录共享给分组 → 组内可见可浏览可下载；组外不可见；增删成员立即生效；越界符号链接拒绝并在共享设置页提示；设置共享不产生会话消息、不产生本地副本。
5. A、B、C 互为联系人；B 登记为镜像 → C 从 A 取得 `{devicePub, lease}` 后并发从 A、B 取块，块来自至少两个源、文件逐字节一致；B 首次被 C 请求时出现含 C 用户与设备的同意框，选「永远同意」后同一（请求方，内容）不再问，改回立即生效；源头设备 A 提供自己的共享时不出现同意框；A 撤销后新租约停止。
6. 多联系人高速请求 → 本机可用、聊天 100 条 <5s、单请求方被压到上行上限、诊断计数可见。
7. 一个文件、两个源、一次重启后，按内容/联系人/时间段汇总的六项数字（下载次数、去重人数、成功次数、成功人数、浏览次数、去重浏览人数）与实际一致，时间戳完整；`shares` 列表不计浏览；可删除记录。
8. 传输台逐项显示请求方用户、设备、速率、已传输字节、共享内相对路径，网络地址显示「经中继 · 请求方地址不可见」与中继地址；同时两个传输分别列出，结束后移除。
9. `./check.sh` 全绿；`files.bench` 回执达标。

## 工单拆分

S5-A：build 与门禁接线（0）、核心描述符/v4/Merkle（1）、`file_sends` 与 schema v8（2）、握手/分块/路径策略（3）、服务器发送/取回/撤销/延长（4）、UI 卡片与进度（5）、E2E 发送与篡改（6）。

S5-B：共享/范围存储（1）、`shares`/`list`/边界（2）、服务器共享 API（3）、UI 共享管理与浏览（4）、E2E 分组与符号链接（5）。

S5-C：镜像注册/租约/同意（1）、记录与汇总（2）、限流、传输台与诊断（3）、E2E 并发与聊天隔离（4）。
