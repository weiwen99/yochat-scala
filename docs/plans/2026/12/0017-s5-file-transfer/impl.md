# Plan 0017 implementation record: S5 file transfer

## Object

- Design baseline: `d97ef9e` (frozen design + ADR-0016/0017).
- Implementation commits: `a9e5e67`, `17c67ba`, `c5a7dbe`, `7d2be3c`, `a3bfc38`, `cddaf4c`, plus the review-fix commit that adds this record.
- Waves: S5-A send/retrieve, S5-B shares/browse, S5-C mirrors/records/rate limits. Implemented as one delivery because the user asked for all three waves before acceptance.

## Implemented

- `core`: Merkle tree/proofs, display-name sanitization, `FileDescriptor`, `DataPayload` v4, file attachment.
- `store`: schema v8 (file sends/shares/grants, transfer records/progress, mirror contents/registrations/consents), `FileRepository`, sealed metadata and Merkle leaves, query indexes and plan tests.
- `transport`: `FileControl`/`FileChunk` wire kinds and the 64 MiB / 256-frame file-incoming queue.
- `files`: path policy (root/traversal/symlink), hashing, AEAD, leases, rate limits, provider/requester/downloader, lifecycle, mirror consent, requester and provider records.
- `server`: `FileService` in the app lifecycle, effects, runtime payload handling, A2 descriptor projection, HTTP routes, browser upload.
- `ui`: file cards, attach button (desktop path prompt and browser upload), Files tab, share/create/revoke, browse, download, mirror consent, records delete, transfer station fields.

## Verification run

| Command | Result |
| --- | --- |
| `./mill core.test` | PASS 145/145 (TenKReplay 38s) |
| `./mill store.test` | `FileStoreSpec` 5/5 PASS; `ThroughputSpec.G13-partial` FAIL (known host-load sensitivity; same failure on baseline `main`) |
| `./mill transport.test` | PASS 8/8 |
| `./mill files.test` | PASS 5/5 |
| `./mill server.test` | PASS 452/452 |
| `./mill ui.fastLinkJS` | PASS |
| `./mill server.s5e2e` | PASS ~29s: send, download, revoke, expiry, reverse send, share browse/download, provider restart, record delete |
| `./mill server.s5mirrore2e` | PASS ~50s: C registers as mirror, consent gate, B uses two sources, source A stops mid-transfer, B completes from C |
| `./mill files.bench` | PASS, 64 MiB hash median about 114 MiB/s on the current host |
| `./mill files.checkFormat` / `files.fix --check` | PASS |
| `./mill core/store/transport/server/ui.checkFormat` and `*.fix --check` | PASS |

Not run: full `./check.sh` desktop/Electron gates; `server.s2perf`/`s2bperf`; `store.searchbench`. The store throughput failure is recorded above rather than hidden.

## Review round 1

Object: `git diff d97ef9e...HEAD` plus the review-fix commit. Two axes, separate reports.

### Standards findings and disposition

| Finding | Disposition |
| --- | --- |
| File-wide `// scalafix:off` disabled all rules in eight `files` sources | **Fix**: narrowed to the specific rules each imperative boundary needs (`var`/`while`, Option-safe Map reads, one clock read) with reasons; `files.fix --check` green. |
| Placeholder `throw new IllegalStateException` for nonce/signature/seed | **Fix**: added `Nonce.zero`/`Signature.zero`; seed paths now `flatMap` the `Either`; no placeholder throws remain in `files`. |
| Blocking file I/O on the compute pool (`Files.size`, `hashFile`, `readChunk`) | **Fix**: wrapped in `IO.blocking`; `openSend` is evaluated inside `IO.blocking`. |
| No query-plan evidence for file tables | **Fix**: added `file_shares_device_created` and `transfer_progress_updated` indexes, ensured on existing v8 stores, and a `FileStoreSpec` plan test. |
| New vocabulary absent from `GLOSSARY.md` / S5 status stale in `AGENTS.md` | **Fix**: added file-transfer terms and a status note. |
| `HttpApi.long` loosened for every route to accept numeric strings | **Fix**: restored strict `long`; added `fileLong` used only by the file download route. |
| Global 32 MiB/s cap and 4 MiB in-flight buffer missing | **Partial fix**: global token bucket added; file-incoming budget reduced to 4 MiB. Open-file-handle cap remains deferred; active handles are bounded per transfer but not counted globally. |
| `RateLimiter.withTransfer` could leak permits on cancellation | **Fix**: release moved into `guarantee`. |
| `queued` counter never increments | **Defer**: transfer station shows 0; queued is a display-only field. Cost is one store/runtime counter, not a correctness boundary. |
| Typed control frames vs hand-built `ujson` maps; string transfer states; 15-field `ProviderOpen` | **Defer**: judgement-call smells; refactoring would touch the frozen wire shape or the whole downloader for no acceptance gain. |
| `FileStats`/view model duplication, long parameter lists | **Defer**: contained in adapter/UI surfaces; not worth the churn in this wave. |

### Spec findings and disposition

| Finding | Disposition |
| --- | --- |
| Device-organised browse with device aliases/offline state | **Defer with deviation**: design narrowed browse to the primary device; no device-level UI was added. Recorded here as an explicit deviation, not as implemented spec. |
| Transfer station should show requester user/device/network/rate/bytes | **Fix**: UI now shows peer user and device plus network/rate/bytes; stats JSON already carried them. |
| Records should be filterable and deletable; UI showed only a summary | **Partial fix**: UI shows success/unique counts and a delete-all button; time/content filters remain API-only. Deferred UI filters. |
| Symlink skips should be visible to the sharer | **Defer**: `skippedSymlinks` reaches the requester; sharer-side aggregation is not implemented. Cost: one share-list projection + UI row. |
| Resource caps (global uplink, 4 MiB buffer, ≤32 handles) | **Partial fix**: global uplink and 4 MiB buffer added; handle cap deferred as above. |
| `files.bench` missing | **Fix**: added and wired into `check.sh`; receipt recorded above. |
| Send expiry hardcoded to 7 days | **Fix**: desktop and browser send paths prompt for 1–30 days with 7 as the default. |
| Browser share kind always `dir`, so file shares failed | **Fix**: kind is inferred from a trailing slash; files send `file`. |
| Card download errors discarded | **Fix**: failure now goes to `ui.failure`. |
| Browse record written before path resolution | **Fix**: record only after `FilePaths.list` succeeds. |
| Mirror consent showed 8-char prefixes | **Fix**: full requester user/device keys shown. |

## Known constraints

- `ThroughputSpec.G13-partial` fails on this host on baseline `main` as well; it is not treated as an S5 regression.
- The mirror E2E uses three local processes and a 32 MiB file; it exercises source-offline fallback and C-side service, but not multiple mirrors in one accept (the downloader currently takes the first offer).
- File-message deletion revokes outbound sends for single-message deletion; range deletion still relies on the message store and does not emit per-send lifecycle frames.

## Review round 2

Object: `git diff cddaf4c..HEAD`. Findings and closure:

- **Fixed**: 4 MiB file-incoming budget contradicted ADR-0017's 64 MiB/256-frame queue; reverted to 64 MiB.
- **Fixed**: share kind is inferred from the resolved path, so a directory without a trailing slash no longer fails `share-kind`.
- **Fixed**: `Merkle`/`DisplayName` blanket lint suppression narrowed to `var`/`while`; `FilePaths.list` and `verifyFile` moved to `IO.blocking`.
- **Fixed**: `files.bench` now hashes 64 MiB with three samples and reports the median (114.5 MiB/s on this host).
- **Still open**: open-file-handle cap, record-table query plans beyond the two added, `queued` counter, multi-mirror selection, and range-delete per-send lifecycle. These are recorded as deferred, not closed.
- **Accepted constraint**: 4 concurrent peers × 8 MiB/s equals the 32 MiB/s global cap, so the global token bucket is a guardrail rather than the binding limit.
- **Accepted constraint**: `Nonce.zero` is only reachable if constructing a 12-byte nonce from 12 random bytes fails; the type check cannot fail for that input, but the fallback is not a security boundary.
