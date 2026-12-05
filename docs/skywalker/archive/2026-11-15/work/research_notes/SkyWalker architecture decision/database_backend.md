# SkyWalker packed storage and database options

## Does Buildbarn validate the single packed-file idea?

### Takeaway

Yes. A packed blockstore plus a key-to-location index is a directly relevant design, and may be a better payload representation than one filesystem file per graph record. A database and a packed store are compatible choices: they solve overlapping but different parts of the problem. No database should be selected as mandatory before measuring the actual record sizes and access pattern.

### Cited Findings

- Buildbarn's local storage backend writes blobs into a large file with a hash-table index. The sample configuration has a `blocks` backing file, a separate `key_location_map` file and persistent state. Thus it can use **one payload file containing many logical blocks**, not necessarily one file for the entire storage subsystem. [Buildbarn README](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/README.md).
- The block device abstraction accepts either a raw device or a regular filesystem file of configured size. A regular file is explicitly supported; no loopback-device setup is required. [Block-device configuration](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/proto/configuration/blockdevice/blockdevice.proto).
- Logical blocks progress from new to current to old. New objects enter new blocks; when the relevant new block fills, rotation eventually discards the oldest old block. Accessed old objects are copied forward, whereas current objects can be read in place. Multiple new blocks spread future refresh traffic. This is a bounded cache policy with LRU-like behavior, not an eternal append-only log. [Rotation implementation](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/blobstore/local/old_current_new_location_blob_map.go).
- Old-object refresh is real read/write work. `FlatBlobAccess` fetches and copies old data; `FindMissing` can also refresh it, with a lock limiting redundant concurrent refreshes. Eliminating per-object files does not eliminate data movement. [Blob access implementation](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/blobstore/local/flat_blob_access.go).
- The key-location map is deliberately lossy: bounded probe/mutation attempts can prematurely displace entries. It can live in memory or on a block device. This is appropriate for a replaceable cache but insufficient as the only authoritative index for results that must never be recomputed. [Lossy-map contract](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/proto/configuration/lossymap/lossymap.proto).
- Persistence is optional and requires both blocks and the index on a block device. Epoch synchronization periodically flushes data and then updates state; the documented interval trades overhead against recent data lost across restarts. The default example uses 300 seconds. Mutable stores such as Action Cache require a single new block, unlike immutable CAS. Spare blocks protect lingering readers during recycling. [Local-store configuration](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/proto/configuration/blobstore/blobstore.proto), [Synchronization implementation](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/blobstore/local/periodic_syncer.go).

### Inferences

- The user's packed-file suggestion is strong. Represent immutable providers, dependency traces, serialized evaluations and small tree fragments as compact immutable records in blocks, addressed by digest. Store large action outputs in the CAS tier, which may itself use packed blocks.
- Keep an index such as `digest → segment generation, offset, length, checksum`. Stable digests must outlive physical locations; block recycling changes location/generation, not semantic identity. Keep frequently requested index entries and decoded values in independently bounded RAM caches.
- A literal single file is optional. One fixed-size file partitioned into segments can reduce file/inode overhead; several segment files may simplify rollover, recovery or cleanup. Preserve one logical object-store interface so this choice remains benchmarkable.
- Do not copy Buildbarn's eviction policy into SkyWalker's authoritative completed ledger unchanged. Active results and their output/dependency closure need retention pins, a durable backing tier, or an explicit rule allowing recomputation after loss. The small completion entry cannot truthfully say reusable if its referenced bytes are gone.
- A custom packed store has implementation costs: atomic index publication, torn-write recovery, integrity checks, index recovery, format/version changes, live-record retention and bounded compaction/refresh overhead. These should be measured against an existing embedded database, not assumed free.

### Gaps

- No measurements establish whether custom packing, SQLite or RocksDB is fastest for SkyWalker's mix. Buildbarn's backend is evidence of a viable design, not a SkyWalker benchmark.
- No claim is made that every successful Buildbarn write is immediately durable; the inspected configuration explicitly permits periodic synchronization.

## When would SQLite, RocksDB, LMDB or PostgreSQL help?

### Takeaway

Treat storage selection as a benchmark of interchangeable implementations. SQLite WAL is a useful reference implementation for a local transactional index; a custom packed index can also be the first implementation if the contract stays narrow. RocksDB becomes attractive when measured batching/write needs justify its extra machinery. A graph database is unnecessary for demand-driven keyed lookups and packed adjacency.

### Cited Findings

- SQLite's 2017 small-blob experiment used about 100,000 randomly sized 8–12 KB blobs and found gains over individual files. Its own caveats report hardware variability and cases where cold filesystem cache favors direct I/O. The result supports testing packed storage, not promising the headline percentage for SkyWalker. [SQLite small-blob experiment](https://www.sqlite.org/fasterthanfs.html).
- SQLite WAL supports concurrent readers and a writer, but only one writer at a time and all direct participants on the same host. Long read transactions can delay checkpoints. Durability configuration matters. Current documentation identifies 3.51.3 or later (or listed patched backports) as containing the WAL-reset fix. [SQLite WAL](https://www.sqlite.org/wal.html).
- SQLite can sit behind an application server that exposes high-level operations, so many SkyWalker clients need not open the database directly. [Appropriate SQLite uses](https://www.sqlite.org/whentouse.html).
- RocksDB MultiGet batches key lookups to reduce repeated CPU work and allow parallel I/O. This fits batches of ready-node/certificate/adjacency requests, but does not imply every tiny batch is faster. [RocksDB MultiGet](https://github.com/meta/rocksdb/wiki/MultiGet-Performance).
- RocksDB memory includes block cache, memtables, filters/indexes and iterator-pinned blocks, with OS page cache additionally involved. Write pressure can cause stalls when flush/compaction falls behind. Its memory and maintenance I/O must count toward SkyWalker's window budget. [RocksDB memory](https://github.com/meta/rocksdb/wiki/Memory-usage-in-RocksDB), [Write stalls](https://github.com/meta/rocksdb/wiki/Write-Stalls).
- LMDB exposes data through a memory-mapped B-tree and serializes writers while supporting readers. Returned pointers have transaction-scoped lifetimes; long read transactions prevent page reuse. Mapping the database does not mean loading it all into resident memory, but page faults and pinning still have costs. [LMDB API documentation in source](https://github.com/LMDB/lmdb/blob/mdb.master/libraries/liblmdb/lmdb.h).
- PostgreSQL offers row locking and `SKIP LOCKED` for queue-like concurrent consumers, with explicit caveats that skipped rows do not form a general consistent query view. This is relevant to a future multi-host coordinator, not a reason to put a network round trip on every local dependency edge. [PostgreSQL SELECT locking](https://www.postgresql.org/docs/current/sql-select.html#SQL-FOR-UPDATE-SHARE).

### Inferences

- **Local prototype:** benchmark a packed payload store with (a) its own compact index and (b) SQLite WAL metadata. SQLite could also store the small immutable records directly to establish whether splitting payload/index is worthwhile. Use short batched transactions, prepared statements and bounded caches. Avoid a transaction/fsync per dependency edge.
- **RocksDB candidate:** compare when high write volume, batched point reads or large indexes demonstrably bottleneck the baseline. Tune combined memory, compaction and durability; compare equal persistence guarantees.
- **LMDB candidate:** useful for a read-heavy memory-mapped index if lifetimes are tightly controlled. Do not retain a read transaction across long-running build actions merely to preserve a build snapshot.
- **PostgreSQL candidate:** consider only if multiple hosts need a common authoritative metadata/lease service. Keep local hot caches and batch requests. Multiple remote clients of one local SkyWalker daemon do not alone require PostgreSQL.
- The useful database records are semantic-key→certificate/result references; packed dependency adjacency (and reverse adjacency only where the invalidation strategy needs it); snapshot-scoped file/directory/absence observations; repository/configuration bindings; retention references; and durable publication/recovery state. SQL tables or KV records are enough; graph traversal and readiness remain owned by SkyWalker's scheduler.
- Keep the local in-flight registry in the owning daemon for cheap shared futures; persist recovery metadata only to the degree the crash policy requires. A multi-host registry additionally needs atomic ownership, leases/fencing and subscriber-aware cancellation. A database does not make that protocol disappear.
- A database still uses storage and filesystem or device I/O. Its advantage is fewer per-file operations, packed layout, batching, locality, indexing and transactional metadata. It cannot turn cached file metadata into authoritative source truth. Reuse still needs a coherent snapshot or validated file/directory observations, including changes that a watcher may miss.
- Publishing a durably reusable completed record and separately storing its bytes is a cross-store consistency problem: make bytes recoverable before publishing the durable reference, or use a recoverable journal/manifest. Database atomicity alone does not atomically cover an external payload file. This is distinct from semantic readiness: consumers can resume immediately on a pinned live result before a bounded group commit finishes. Only eviction of that last live copy and durable-index publication must wait for recoverable storage. Do not add a per-node fsync-before-wake barrier. Bound the pending-publication buffer and state explicitly what a crash may lose.

### Gaps

- The implementation choice remains open. Benchmark warm/cold storage, mixed record sizes, random late reuse after eviction, writes plus reads, process crash/restart, compaction/rotation and concurrent requests on Linux/macOS/Windows.
- Measure p50/p99 lookup latency, batched throughput, first-action latency, total build time, resident memory/page-cache impact, bytes read/written, write amplification, recovery time and lost-work semantics. Compare with identical durability and retention requirements.

## Short recommendation for the main report

### Takeaway

Prefer a **storage-backed evaluator** with a bounded in-memory working set. The candidate physical design is **packed immutable records plus a compact index**, optionally using an embedded database for transactional metadata. Buildbarn is a precise reference for the packed blockstore, while its lossy eviction/durability policy must be adapted to SkyWalker's completed-work guarantees.

### Cited Findings

- Buildbarn supplies a concrete large-file/block-device plus index design and explicitly documents its cache lifecycle. [Local backend](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/proto/configuration/blobstore/blobstore.proto).
- SQLite and RocksDB provide different batching/indexing/durability tradeoffs, with no source establishing a universal winner for this workload. [SQLite measured scope](https://www.sqlite.org/fasterthanfs.html), [RocksDB batching](https://github.com/meta/rocksdb/wiki/MultiGet-Performance).

### Inferences

The database/blockstore choice does not decide whether SkyWalker is a Bazel fork or a new frontend. It decides where immutable evaluation products and their validity evidence live after leaving RAM. The essential contract is stable identity, lazy indexed access, explicit durability/retention and correct publication; the storage engine should remain replaceable until representative workloads establish a winner.

### Gaps

No implementation was created and no benchmark was run for this followup.
