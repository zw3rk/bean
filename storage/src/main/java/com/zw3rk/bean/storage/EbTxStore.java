/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.zip.CRC32;

/**
 * A durable, <b>keyed-by-(announce slot, EB hash)</b> sidecar for Linear-Leios <b>Endorser-Block
 * transaction bodies</b> (#193). It sits alongside the {@link ImmutableDb} under a node's {@code
 * --db-dir} and persists the EB tx bodies that were folded into an adopted ranking block, so they
 * survive a restart.
 *
 * <p><b>Why it exists (RCA #189).</b> On a from-genesis Leios node the boot re-fold rebuilds the
 * CertState / delegation map by replaying the local chain — but the {@link ImmutableDb} holds only
 * <em>ranking blocks</em>, and on Linear Leios most stake / pool / delegation certs are confirmed
 * inside an <em>Endorser Block</em>, whose tx bodies live only in memory (the live {@code
 * LeiosProducerService.ebTxsForSlot} / {@code LeiosRelayStore.txsForSlot} maps). So every restart
 * dropped all EB-carried delegations → pools read {@code delegators=0 / liveStake=0} → σ=0 → the
 * node would not VRF-elect them → ~45% of forging capacity non-deterministically disabled between
 * restarts. This store closes the gap: the live fold writes each adopted RB's EB tx bodies here
 * (keyed by the RB slot), and the boot re-fold reads them back through {@code
 * FromGenesisCertStateReplay.rebuild(chainDb, tracker, ebTxsForSlot)} — deterministic and stable
 * across restarts.
 *
 * <p><b>Why the key is (slot, EB hash), not the slot alone</b> (P1, {@code
 * lode/plan/leios-fork-recovery.md}). Two Endorser Blocks can share an announce slot — a slot
 * battle, an equivocating announcer, or two announcing ranking blocks on competing branches. A
 * slot-only key resolved <b>last-write-wins</b>, so a certified EB's closure could silently be
 * served as some other EB's transactions: the fold then applies state the CertRB never certified
 * (divergence), or Gate B phase-1-rejects a perfectly good CertRB (the fork factory of {@code
 * lode/research/leios/eb-park-cascade.md}). The EB hash is part of the key end-to-end.
 *
 * <p><b>On-disk layout &amp; the storage idiom.</b> A directory containing one append-only data
 * file ({@link #DATA_FILE}). Each {@code put} appends one self-describing record and {@code fsync}s
 * it; an in-memory index maps {@code (slot, ebHash) → (offset, length)} — <em>never</em> the tx
 * bytes themselves, so the heap stays bounded by the record <em>count</em> and {@link #get} reads
 * bytes back from disk on demand (the {@link ImmutableDb} pattern). A record is:
 *
 * <pre>{@code
 * u32  MAGIC (0x45425432 "EBT2")
 * i64  slot
 * i32  ebHashLen, ebHashLen bytes    (the announced EB hash — 32 B in practice)
 * i32  txCount
 * repeat txCount:  i32 len, len bytes
 * i32  crc32   (CRC-32 over slot .. last tx byte)
 * }</pre>
 *
 * <p><b>Legacy v1 records</b> ({@code MAGIC 0x45425458 "EBTX"}, no EB hash) written by an older
 * bean are still scanned and indexed under a <em>hash-unknown</em> key so an in-place upgrade does
 * not throw away a from-genesis node's EB history. They are reachable only through {@link
 * #getLegacyBySlot}, whose sole caller must log loudly — a slot-only resolution is exactly the
 * defect this store now fixes. Records are self-delimiting, so no sidecar index file is needed: a
 * reopen scans the data file to rebuild the index, stopping at the first torn / truncated /
 * CRC-mismatched record (a crash tail) and truncating the file to the last complete record — so the
 * in-memory index always matches disk. A repeated {@code (slot, ebHash)} resolves
 * <b>last-write-wins</b> (the newest complete record); an EB at a given point is immutable, so that
 * is a rewrite of identical content.
 *
 * <p><b>Retention (S-EBTX-GROW).</b> Every observed EB is persisted, and most are never certified.
 * Two collections bound the file and its in-memory index; both reclaim the disk by rewriting the
 * survivors, one record at a time (nothing rounds up to a segment). The rewrite copies in bulk
 * without the monitor, so writers are held only for the short tail and publish, and it is deferred
 * when the survivors would not fit on the volume with headroom to spare ({@link #compact}).
 *
 * <ul>
 *   <li>{@link #pruneUncertifiedBelow} runs under <b>every</b> retention policy, including the
 *       archival default. It drops the EBs below a frontier that the fold never asked for as a
 *       certified closure ({@link #markCertified}). Certified closures stay for as long as the
 *       store does: the boot re-fold and the settled replay need them, exactly as upstream keeps
 *       them in its immutable LeiosDb partition while its volatile partition is collected. So on an
 *       archival node the sidecar grows with the certified EBs of the chain it holds — like the
 *       {@link ImmutableDb} beside it — and not with every EB ever seen.
 *   <li>{@link #pruneBelow} runs only under a non-archival {@code --history-retention}. It drops
 *       every record announced below the horizon, certified or not; the horizon comes from the same
 *       {@link RetentionPolicy#horizonSlot} as {@link ImmutableDb#pruneBelow}'s, so block history
 *       and EB history retire together.
 * </ul>
 *
 * <p>The certified marks live in memory only. A restart therefore forgets them, and {@link
 * #pruneUncertifiedBelow} collects nothing until {@link #markCertifiedSetComplete} says the set is
 * whole again — the node says so after the from-genesis boot re-fold, which walks every block the
 * chain holds and marks each certified EB. Legacy (slot-only) records are never collected by it:
 * their certification cannot be told.
 *
 * <p><b>Concurrency.</b> {@link #put} is {@code synchronized} (append + fsync + index publish under
 * the monitor); a prune holds the monitor only for its cut and its tail-and-publish step ({@link
 * #compact}); {@link #get} is lock-free — it reads the {@code (channel, index)} pair as ONE
 * immutable snapshot (so it can never pair a rewritten file with pre-rewrite offsets), takes an
 * index entry (published only after the record's {@code fsync}) and does a positional {@link
 * FileChannel} read, which does not disturb the append offset. A read that lands on the channel a
 * concurrent prune has just replaced retries against the fresh snapshot, bounded so a real bug
 * cannot spin. {@code byte[]} in and out are defensively copied by construction: {@code put}
 * serialises the caller's bytes into the record, and {@code get} materialises fresh arrays from
 * disk.
 *
 * <p><b>Store-owned I/O threads (interrupt immunity).</b> A {@link FileChannel} is an {@link
 * java.nio.channels.InterruptibleChannel}: if the thread inside a read, write or force is
 * interrupted, the JDK <em>closes the channel</em> for every user and throws {@link
 * java.nio.channels.ClosedByInterruptException}. Callers of this store include Leios closure-race
 * attempts, whose virtual threads {@code LeiosClosureSources.Attempt.cancel()} interrupts when
 * another source wins. magic-164, 2026-11-01 07:06Z and 09:31Z: a cancelled loser was inside {@code
 * put}'s write, the channel closed under it, the {@code StorageException} was node-wide, and the
 * producer exited 70 twice. Parking the caller's flag (the earlier fix) does not help: the cancel
 * arrives <em>during</em> the write, after the flag was parked. The reopen-and-retry heal runs on
 * the same interruptible thread, so a further interrupt during the reopen's scan or the retried
 * write is fatal too; {@code Regression_eb_tx_store_interrupt_does_not_close_channel} reproduces
 * that against the old code with an interrupt storm.
 *
 * <p>So no caller thread ever touches the channel. Every channel operation runs on a thread this
 * store owns and never interrupts: one I/O thread for open/scan, append, heal, prune and close, and
 * a small reader pool for {@link #get}. The caller submits the work and waits for it
 * <em>uninterruptibly</em>; an interrupt that arrives meanwhile is remembered and re-asserted on
 * the caller when the wait ends, so cancellation still reaches the caller, after the operation
 * finished. What the interrupt can no longer do is close the shared channel or cut a record short.
 *
 * <ul>
 *   <li><b>Ordering and durability are unchanged.</b> {@code put}, {@code putIfAbsent} and {@code
 *       close} still hold this monitor for the whole call, and they wait for their task, so the I/O
 *       thread runs at most one task at a time, in monitor order. A prune's publish step does the
 *       same; its bulk copy runs on a separate compaction thread without the monitor. The bytes,
 *       the fsync before the index publish, and the heal-once-on-a-closed-channel path are the same
 *       code as before; only the thread that runs it changed.
 *   <li><b>Back-pressure is unchanged.</b> A writer still blocks for its own write and fsync, and
 *       the I/O queue never holds more than one task. A reader blocks for its own read.
 *   <li><b>Real I/O failures still surface.</b> An exception on a store thread is rethrown on the
 *       caller unchanged: a disk failure is still a {@link StorageException}, so it stays as fatal
 *       as before. A suppressed marker records the caller's stack for the log.
 *   <li><b>Threads.</b> Platform daemon threads, created on demand and retired after {@link
 *       #IDLE_THREAD_KEEPALIVE_SECONDS} idle, so an unclosed or closed store holds no thread for
 *       long. The pools are never shut down: nothing can be rejected, and a {@link #get} after
 *       {@link #close} behaves as it always did.
 * </ul>
 */
public final class EbTxStore implements AutoCloseable {

  /** The single append-only data file inside the store directory. */
  public static final String DATA_FILE = "eb-txs.dat";

  /** The staging name a {@link #pruneBelow} rewrite publishes from (never a live read target). */
  static final String COMPACTING_FILE = DATA_FILE + ".compacting";

  /**
   * The second live file of a drain ({@link #compact}): appends and drained survivors land here
   * while the data file is consumed from its end. Unlike {@link #COMPACTING_FILE} it holds records
   * that exist nowhere else, so an open that finds it reads it, never deletes it.
   */
  static final String DRAIN_FILE = DATA_FILE + ".drain";

  private static final int MAGIC_V1 = 0x45425458; // "EBTX" — legacy, slot-keyed (read-only)
  private static final int MAGIC = 0x45425432; // "EBT2" — (slot, ebHash)-keyed
  private static final int V1_HEADER_LEN = 4 + 8 + 4; // MAGIC + slot + txCount
  private static final int CRC_LEN = 4;

  // Sanity bounds so a torn record can never drive an absurd allocation during a scan/read. An EB
  // carries whole transactions; a Cardano tx body is well under a few MiB, and an EB references far
  // fewer than a million of them — anything past these is a corrupt / half-written record.
  private static final int MAX_TX_COUNT = 1 << 20;
  private static final int MAX_TX_LEN = 32 << 20; // 32 MiB
  private static final int MAX_EB_HASH_LEN = 64;

  /**
   * Largest record {@link #encode} can hold whole: magic(4) + slot(8) + hashLen(4) + hash(≤64) +
   * txCount(4) + per-tx length(4) + bodies + CRC(4). Anything larger cannot be allocated as one
   * {@link java.nio.ByteBuffer}, so the put door refuses it before the {@code int} arithmetic in
   * {@code encode} can wrap.
   */
  static final int MAX_RECORD_BYTES = Integer.MAX_VALUE - (4 + 8 + CRC_LEN);

  /**
   * Cap on consecutive zero-progress channel operations in the read/write loops ({@link #append},
   * {@link #read}, {@link #copyRecord}, {@link #readAt}): a channel that returns {@code 0} forever
   * without making progress would otherwise wedge the calling thread in an unbounded busy-spin.
   * Past the cap the operation fails loudly instead (same posture as {@code VolatileDb}).
   */
  static final int MAX_CONSECUTIVE_ZERO_PROGRESS = 1024;

  /** How long an idle store thread lives before it retires (a new one starts on demand). */
  static final long IDLE_THREAD_KEEPALIVE_SECONDS = 30;

  /**
   * Reader threads: reads are positional and lock-free, so a few run side by side and a read does
   * not wait for a concurrent append's fsync on the I/O thread.
   */
  static final int READER_THREADS = 2;

  /**
   * Test-only post-rename fault hook for the {@link #publishCompaction} publish path (T102,
   * S3-R7-C3): when non-null it is thrown right after the staging rename publishes and before the
   * directory force, so a test can simulate a post-rename directory-force or reopen failure without
   * filesystem privileges. An {@link UncheckedIOException} or {@link java.io.IOException} thrown
   * here takes the same self-heal path as a real failure. Null in production; tests must clear it
   * in a {@code finally}.
   */
  static volatile RuntimeException postRenameFailureForTest;

  /**
   * Bytes that must stay free on the store's volume after a rewrite has written its survivors (see
   * {@link #compact}); a rewrite that would leave less is deferred. A system property so an
   * operator can tune it without a rebuild.
   */
  static final String COMPACT_MIN_FREE_PROPERTY = "cardano.bean.ebTxs.compactMinFreeBytes";

  /**
   * Default for {@link #COMPACT_MIN_FREE_PROPERTY}: 10 GiB. darwin-2's supervisor refuses to launch
   * a node below 8 GB free, and a full volume locks out ssh, so a rewrite must never be what takes
   * the host under that line.
   */
  static final long DEFAULT_COMPACT_MIN_FREE_BYTES = 10L << 30;

  /** Pace of a rewrite's unlocked bulk copy, in bytes per second; {@code 0} or less is unpaced. */
  static final String COMPACT_RATE_PROPERTY = "cardano.bean.ebTxs.compactBytesPerSecond";

  /**
   * Default for {@link #COMPACT_RATE_PROPERTY}: 128 MiB/s, read and write each. The copy holds no
   * lock, so pacing costs only wall time, and it keeps the disk available to the chain store and
   * the UTxO LSM beside it.
   */
  static final long DEFAULT_COMPACT_BYTES_PER_SECOND = 128L << 20;

  /**
   * Bytes a drain moves per locked step ({@link #compact}); writers wait at most one step. A system
   * property, like the others.
   */
  static final String DRAIN_CHUNK_PROPERTY = "cardano.bean.ebTxs.drainChunkBytes";

  /** Default for {@link #DRAIN_CHUNK_PROPERTY}: 32 MiB, well under a second per step. */
  static final long DEFAULT_DRAIN_CHUNK_BYTES = 32L << 20;

  /**
   * A collection rewrites the store only once the records it would drop are at least this fraction
   * of the file's bytes, so a 5-minute tick does not rewrite tens of GB to drop a few records. A
   * rewrite moves every survivor, so a ratio r costs about (1 - r) / r bytes written per dropped
   * byte (r = 0.10 is ~9x, r = 0.25 is ~3x). A system property, like the others; a value that is
   * not a number in the open interval (0, 1) is ignored and the default applies.
   */
  static final String COMPACT_GARBAGE_RATIO_PROPERTY = "cardano.bean.ebTxs.compactGarbageRatio";

  /** Default for {@link #COMPACT_GARBAGE_RATIO_PROPERTY}: 25 % (about 3x write amplification). */
  static final double DEFAULT_COMPACT_GARBAGE_RATIO = 0.25;

  /** A rewrite that moved at least this many bytes logs its size and timings. */
  static final long LOG_COMPACTION_ABOVE_BYTES = 64L << 20;

  /** Test-only override of the volume's usable bytes for the disk guard; null in production. */
  static volatile java.util.function.LongSupplier usableSpaceForTest;

  private static final System.Logger LOG = System.getLogger(EbTxStore.class.getName());

  /** The first this many corrupt-survivor skips each log a WARNING; later ones log every 100th. */
  private static final long CORRUPT_LOG_FIRST = 10;

  /**
   * Records a rewrite or drain skipped because their bytes no longer matched their CRC (see {@link
   * #skipCorrupt}); since this store object was created.
   */
  private final AtomicLong corruptSkipped = new AtomicLong();

  /**
   * The EB hash a stored closure commits to: the hash of the EB whose references are {@code
   * (Blake2b-256(tx), tx.length)} of {@code txs}, in order. A record is intact when this equals the
   * EB hash it is keyed under. The storage module cannot hash (it is a leaf with no crypto
   * dependency, ADR-0010), so the node supplies it ({@link #setClosureCheck}). A check that throws
   * or returns {@code null} is a mismatch.
   */
  @FunctionalInterface
  public interface ClosureCheck {
    byte[] ebHashOf(List<byte[]> txs);
  }

  /**
   * BF-3: the re-hash run on every keyed read, or {@code null} (none attached: every read is
   * trusted).
   */
  private volatile ClosureCheck closureCheck;

  /**
   * BF-3: refuse a stored closure that fails {@link #closureCheck}. Off by default (count first): a
   * mismatch is counted, logged and still served.
   */
  private volatile boolean closureCheckEnforce;

  /** Keyed reads whose bytes failed {@link #closureCheck}, since this store object was created. */
  private final AtomicLong closureCheckMismatches = new AtomicLong();

  /**
   * BF-3: re-hash every stored closure on read against the EB hash it is keyed under.
   *
   * <p>The CRC only catches bytes that changed after they were written; it cannot tell a record
   * whose bytes were wrong when written, nor rot that kept a valid CRC. A keyed read that fails
   * {@code check} is counted and logged (EB key, record offset, committed vs re-hashed EB hash).
   * Without {@code enforce} (MONITOR, the node's default — owner rule: count first) it is still
   * served, exactly as before. With {@code enforce} it is refused: read as "not held", its index
   * entry dropped so a re-acquired closure is persisted afresh. Legacy slot-only records carry no
   * hash and are not judged.
   *
   * <p>Upstream does not re-hash its LeiosDb on use ({@code applyEndorserBlockNoValidation}); this
   * is a local-integrity guard, never a judgement of any peer.
   */
  public void setClosureCheck(ClosureCheck check, boolean enforce) {
    setClosureCheck(check, enforce, () -> {});
  }

  /** As above, also telling {@code onMismatch} of each mismatch (a node-wide metric). */
  public void setClosureCheck(ClosureCheck check, boolean enforce, Runnable onMismatch) {
    this.closureCheckMismatchListener = onMismatch == null ? () -> {} : onMismatch;
    this.closureCheckEnforce = enforce;
    this.closureCheck = check;
  }

  /** Told of each {@link #closureCheck} mismatch; never fails a read. */
  private volatile Runnable closureCheckMismatchListener = () -> {};

  /**
   * Keyed reads whose stored bytes did not re-hash to their EB hash (see {@link #setClosureCheck}).
   */
  public long closureCheckMismatches() {
    return closureCheckMismatches.get();
  }

  /**
   * The index key: an EB's announce slot plus its hash (binary; empty for a legacy v1 record).
   * Equality matches the old hex-key equality exactly; hex is formatted lazily only for error
   * messages.
   */
  private static final class EbKey {
    private final long slot;
    private final byte[] ebHash;
    private final int hash;

    EbKey(long slot, byte[] ebHash) {
      this.slot = slot;
      this.ebHash = ebHash;
      this.hash = 31 * Long.hashCode(slot) + Arrays.hashCode(ebHash);
    }

    long slot() {
      return slot;
    }

    byte[] ebHash() {
      return ebHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof EbKey other && slot == other.slot && Arrays.equals(ebHash, other.ebHash);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * The open data file paired with the index whose offsets describe it. Read as ONE reference by
   * the lock-free {@link #get}, and replaced wholesale by {@link #pruneBelow}'s rewrite, so a
   * reader can never combine a rewritten file with stale offsets. The index maps {@code (slot,
   * ebHash) → {offset, byteLen}} of the latest complete record — never the tx bytes themselves.
   *
   * <p>While a drain runs ({@link #compact}), {@code drain} is the open {@link #DRAIN_FILE}: every
   * append lands there, and an index entry {@code {offset, byteLen, 1}} (three elements) locates a
   * record in it rather than in {@code channel}. {@code null} otherwise.
   */
  private record Snapshot(
      FileChannel channel, ConcurrentHashMap<EbKey, long[]> index, FileChannel drain) {

    Snapshot(FileChannel channel, ConcurrentHashMap<EbKey, long[]> index) {
      this(channel, index, null);
    }

    /** The file {@code loc} points into. */
    FileChannel channelOf(long[] loc) {
      return loc.length > 2 ? drain : channel;
    }
  }

  private final Path dir;
  private final Path dataFile;

  /**
   * The one thread that writes: open/scan, append (and its heal), prune and close. Never
   * interrupted (see the class doc). Every task is submitted by a caller that holds {@code this}
   * and waits for it, so tasks run one at a time, in monitor order, and may touch the
   * monitor-guarded fields ({@link #writeOffset}, {@link #snapshot}) without taking it themselves —
   * they must not take it: the waiting caller holds it.
   */
  private final ThreadPoolExecutor ioThread;

  /** The threads {@link #get} reads on. Never interrupted (see the class doc). */
  private final ThreadPoolExecutor readerThreads;

  /**
   * The thread a rewrite's bulk copy runs on, without the monitor (see {@link #compact}). Never
   * interrupted (see the class doc).
   */
  private final ThreadPoolExecutor compactThread;

  /** Serialises rewrites: {@link #pruneBelow} and {@link #pruneUncertifiedBelow} take turns. */
  private final Object compactionLock = new Object();

  /**
   * EBs the fold has asked for as certified closures in this process (S-EBTX-GROW). A key may be
   * marked before its record exists (the fold asks, a repair delivers later); it still protects the
   * record once it lands. Trimmed by {@link #pruneBelow}.
   */
  private final Set<EbKey> certified = ConcurrentHashMap.newKeySet();

  /** True once {@link #certified} covers every certified EB the chain holds; see the class doc. */
  private volatile boolean certifiedSetComplete;

  /** Set by {@link #close}; a closed store refuses writes instead of healing itself back open. */
  private volatile boolean closed;

  /** Written only under {@code this} (open / prune); read without the monitor by {@link #get}. */
  private volatile Snapshot snapshot;

  /**
   * The append cursor: byte offset of the end of the last complete record (guarded by {@code
   * this}).
   */
  private long writeOffset;

  /** The append cursor of the {@link #DRAIN_FILE} while a drain runs (guarded by {@code this}). */
  private long drainWriteOffset;

  /** Open (creating if absent) the store rooted at {@code dir}, scanning any existing records. */
  public EbTxStore(Path dir) {
    this.dir = dir;
    this.dataFile = dir.resolve(DATA_FILE);
    this.ioThread = storeThreads(1, "eb-tx-store-io");
    this.readerThreads = storeThreads(READER_THREADS, "eb-tx-store-read");
    this.compactThread = storeThreads(1, "eb-tx-store-compact");
    try {
      onStoreThread(ioThread, this::openAndScan);
    } catch (IOException e) {
      throw new StorageException("opening EbTxStore at " + dir + " failed", e);
    }
  }

  /** The constructor's body, on the I/O thread. */
  private Void openAndScan() throws IOException {
    Files.createDirectories(dir);
    // A prune interrupted before its atomic publish leaves this staging file behind; it is never
    // a read target, so drop it before opening (the live file is still the pre-prune one).
    Files.deleteIfExists(dir.resolve(COMPACTING_FILE));
    // NOFOLLOW_LINKS on every open of a store-owned file (STORE-01, as ImmutableDb's segments and
    // sidecar already do). A symlink standing where the data file belongs is a redirection
    // attempt, not a layout: without this the store would append EB bodies, and later TRUNCATE,
    // wherever the link points. CREATE still creates a genuinely absent file.
    FileChannel opened =
        FileChannel.open(
            dataFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
    this.snapshot = scanOpened(opened);
    return null;
  }

  /**
   * Index {@code opened} (the data file) and, when a drain was running, the {@link #DRAIN_FILE}
   * after it: the drain file is newer, so its records win. Sets both append cursors. On the I/O
   * thread, or under the monitor on a reader thread (see {@link #reopenAfterClose}).
   */
  private Snapshot scanOpened(FileChannel opened) throws IOException {
    Path drainFile = dir.resolve(DRAIN_FILE);
    FileChannel drain = null;
    if (Files.exists(drainFile, LinkOption.NOFOLLOW_LINKS)) {
      try {
        drain =
            FileChannel.open(
                drainFile,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
      } catch (IOException | RuntimeException e) {
        closeQuietly(opened);
        throw e;
      }
    }
    Snapshot opening = new Snapshot(opened, new ConcurrentHashMap<>(), drain);
    this.writeOffset = scan(opened, opening.index(), false);
    this.drainWriteOffset = drain == null ? 0 : scan(drain, opening.index(), true);
    return opening;
  }

  /**
   * A pool of {@code threads} platform daemon threads named {@code name-N}, created on demand and
   * retired after {@link #IDLE_THREAD_KEEPALIVE_SECONDS} idle. FIFO, so a one-thread pool runs its
   * tasks in submission order.
   */
  private static ThreadPoolExecutor storeThreads(int threads, String name) {
    AtomicInteger seq = new AtomicInteger();
    ThreadFactory factory =
        task -> {
          Thread t = new Thread(task, name + "-" + seq.incrementAndGet());
          t.setDaemon(true);
          // WS78: every store task goes through submit(), so FutureTask captures any Throwable and
          // the waiting caller rethrows it under its own failure policy (a StorageException stays
          // node-wide there). Only an executor-internal failure could reach this handler; log it
          // loudly rather than let the worker die silently.
          t.setUncaughtExceptionHandler(
              (thread, e) ->
                  System.getLogger(EbTxStore.class.getName())
                      .log(
                          System.Logger.Level.ERROR,
                          "EbTxStore worker " + thread.getName() + " died outside a store task",
                          e));
          return t;
        };
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            IDLE_THREAD_KEEPALIVE_SECONDS,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            factory);
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  /** A unit of channel work that may fail with an {@link IOException}. */
  @FunctionalInterface
  private interface ChannelWork<T> {
    T run() throws IOException;
  }

  /**
   * Run {@code work} on one of the store's own threads and wait for it <b>uninterruptibly</b>. An
   * interrupt that reaches the caller meanwhile — or was already set on entry — is remembered and
   * re-asserted when the wait ends; it never reaches the channel. The work's own exception is
   * rethrown unchanged (an {@link IOException}, a {@link StorageException}, any other {@link
   * RuntimeException} or {@link Error}), carrying the caller's stack as a suppressed marker.
   *
   * <p>Never call this from a store thread: the work would wait for its own pool.
   */
  private static <T> T onStoreThread(ThreadPoolExecutor pool, ChannelWork<T> work)
      throws IOException {
    Callable<T> task = work::run;
    Future<T> pending = pool.submit(task);
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return pending.get();
        } catch (InterruptedException remembered) {
          interrupted = true; // the work is still running; let it finish, keep the request
        } catch (ExecutionException failed) {
          Throwable cause = failed.getCause();
          if (cause instanceof Error error) {
            throw error; // unchanged, no marker: a VM error may be a shared preallocated instance
          }
          cause.addSuppressed(
              new StorageCallSite("EbTxStore call from thread " + Thread.currentThread()));
          if (cause instanceof IOException io) {
            throw io;
          }
          if (cause instanceof RuntimeException runtime) {
            throw runtime;
          }
          throw new StorageException("EbTxStore work failed", cause);
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Marks, in a rethrown store-thread failure, the caller's stack. Diagnostic only. */
  private static final class StorageCallSite extends Exception {
    private static final long serialVersionUID = 1L;

    StorageCallSite(String message) {
      super(message);
    }
  }

  /**
   * {@link #put} unless {@code (slot, ebHash)} is already stored; the check and the append are one
   * {@code synchronized} step, so two concurrent depositors of the same point append one record.
   *
   * @return whether a record was appended
   */
  public synchronized boolean putIfAbsent(long slot, byte[] ebHash, List<byte[]> txBodies) {
    if (contains(slot, ebHash == null ? EMPTY_HASH : ebHash)) {
      return false;
    }
    put(slot, ebHash, txBodies);
    return true;
  }

  /**
   * Persist the transaction bodies of the Endorser Block {@code ebHash} announced at {@code slot}.
   * Appends one record and fsyncs it, then publishes the index entry (last-write-wins for a
   * repeated {@code (slot, ebHash)}). The bodies are copied into the record, so a later caller
   * mutation cannot corrupt the store.
   */
  public synchronized void put(long slot, byte[] ebHash, List<byte[]> txBodies) {
    requireOpen("append");
    byte[] hash = ebHash == null ? new byte[0] : ebHash.clone();
    if (hash.length > MAX_EB_HASH_LEN) {
      throw new StorageException("implausible EB hash length " + hash.length + " at slot " + slot);
    }
    if (txBodies.size() > MAX_TX_COUNT) {
      throw new StorageException("implausible EB tx count " + txBodies.size() + " at slot " + slot);
    }
    for (byte[] tx : txBodies) {
      Objects.requireNonNull(tx, "tx");
      if (tx.length > MAX_TX_LEN) {
        throw new StorageException("implausible EB tx length " + tx.length + " at slot " + slot);
      }
    }
    // Total bound in long arithmetic: the per-item bounds above still admit a sum past 2^31,
    // which would wrap encode()'s int sums. Refuse before encoding (and before allocating).
    long total = 4L + 8 + 4 + hash.length + 4 + CRC_LEN;
    for (byte[] tx : txBodies) {
      total += 4L + tx.length;
    }
    if (total > MAX_RECORD_BYTES) {
      throw new StorageException("implausible EB record length " + total + " at slot " + slot);
    }
    byte[] record = encode(slot, hash, txBodies);
    try {
      onStoreThread(ioThread, () -> appendHealingOnce(record, slot, hash));
    } catch (IOException e) {
      throw new StorageException("appending EB tx bodies at slot " + slot + " to " + dir, e);
    }
  }

  /**
   * {@link #append}, healing a closed channel once. Runs on the I/O thread while the caller of
   * {@link #put} holds the monitor.
   */
  private Void appendHealingOnce(byte[] record, long slot, byte[] hash) throws IOException {
    try {
      append(record, slot, hash);
    } catch (ClosedChannelException channelDied) {
      // A FileChannel is an InterruptibleChannel: the JDK CLOSES it, permanently, if the calling
      // thread is interrupted during (or arrives already interrupted at) a write or force. Every
      // later append then fails with a bare ClosedChannelException, and the store is dead for the
      // lifetime of the process — no restart-free recovery, no signal beyond the failures.
      //
      // Measured cost of not healing (magic-164, 2026-09-03): the data file went unwritten from
      // 04:19 to 11:54 while 587 appends failed. Because a failure here propagates out of
      // EbFoldingBlockSink.applyBlock, the reorg guard rolled the chain back rather than skip a
      // gap (σ-drift #35), so the node's tip FROZE and re-applied the same block forever. It cost
      // roughly three hours of block adoption and all voting in those windows, and it read from
      // outside as a diffusion fault: "tip frozen, no peer ahead", with the Leios path still
      // ingesting happily on its own connections.
      //
      // So: reopen and retry exactly once. The trigger does not need to be known to make the
      // recovery correct — whatever closed the channel, a store that heals is strictly better than
      // one that wedges a consensus path. A second failure is real and propagates.
      //
      // Since 2026-11-01 the store's own I/O thread runs this, so a caller's interrupt can no
      // longer be the trigger. The heal stays for every other cause.
      reopenAfterClose(snapshot, channelDied, slot);
      try {
        append(record, slot, hash);
      } catch (IOException stillBroken) {
        throw new StorageException(
            "appending EB tx bodies at slot " + slot + " to " + dir + " after reopen", stillBroken);
      }
    }
    return null;
  }

  /**
   * One append at the current cursor, fsynced, with the index entry published only once the bytes
   * are durable. Runs on the I/O thread, which is never interrupted (see the class doc); the
   * caller's interrupt status is handled by {@link #onStoreThread}.
   */
  private void append(byte[] record, long slot, byte[] hash) throws IOException {
    Snapshot current = snapshot;
    boolean draining = current.drain() != null;
    FileChannel target = draining ? current.drain() : current.channel();
    long startOffset = draining ? drainWriteOffset : writeOffset;
    long offset = startOffset;
    ByteBuffer buf = ByteBuffer.wrap(record);
    int zeroProgress = 0;
    try {
      while (buf.hasRemaining()) {
        int n = target.write(buf, offset);
        if (n < 0) {
          throw new IOException("unexpected end of file at " + offset);
        }
        if (n == 0) {
          if (++zeroProgress > MAX_CONSECUTIVE_ZERO_PROGRESS) {
            throw new IOException("channel made no write progress at " + offset);
          }
          Thread.onSpinWait();
        } else {
          zeroProgress = 0;
        }
        offset += n;
      }
      target.force(true); // durability is the point — the record must survive a crash
    } catch (ClosedChannelException closedChannel) {
      throw closedChannel;
    } catch (IOException | RuntimeException writeOrForceFailed) {
      if (offset > startOffset && target.isOpen()) {
        try {
          target.truncate(startOffset);
          target.force(true);
        } catch (IOException | RuntimeException healFailed) {
          writeOrForceFailed.addSuppressed(healFailed);
        }
      }
      throw writeOrForceFailed;
    }
    // put() already cloned hash, so reference it directly instead of cloning it a second time.
    if (draining) {
      drainWriteOffset = offset;
      current.index().put(new EbKey(slot, hash), new long[] {startOffset, record.length, 1});
    } else {
      writeOffset = offset;
      current.index().put(new EbKey(slot, hash), new long[] {startOffset, record.length});
    }
  }

  /**
   * Replace a closed channel with a freshly opened one over the same file, re-deriving the append
   * cursor and index by scanning what is durably on disk. Not {@code synchronized} itself: it runs
   * on a store thread while the monitor is held for it — on the I/O thread under {@link #put}'s
   * monitor, or on a reader thread inside {@code synchronized (this)} in {@link #read} (WS96 b). So
   * a write-side heal and a read-side heal can never reopen the file at the same time.
   *
   * <p>Scanning rather than trusting {@link #writeOffset} is deliberate: the channel died mid-write
   * for all we know, so the last record may be torn. {@link #scan} stops at the last intact record,
   * which is precisely the cursor a fresh open would have produced.
   *
   * @param observed the {@link Snapshot} the caller saw die (from {@link #read}, the value it read
   *     before the failing operation; from {@link #put}, the current field — equivalent, since
   *     {@code put} holds this monitor for the whole call). If {@link #snapshot} has already moved
   *     past it by the time this acquires the monitor, another thread's self-heal (or a prune)
   *     already republished a fresh one — nothing to redo.
   */
  private void reopenAfterClose(Snapshot observed, ClosedChannelException cause, long slot) {
    if (closed) {
      throw new StorageException("EbTxStore at " + dir + " is closed", cause);
    }
    if (snapshot != observed) {
      return;
    }
    try {
      FileChannel reopened =
          FileChannel.open(
              dataFile,
              StandardOpenOption.CREATE,
              StandardOpenOption.READ,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS);
      // Both files of a running drain: the dead channel may be either, and the drain file's
      // records exist nowhere else. The surviving channel of the old pair is closed so it leaks
      // nothing; a reader still on it retries on the fresh snapshot.
      Snapshot fresh = scanOpened(reopened);
      this.snapshot = fresh;
      closeQuietly(observed.channel());
      if (observed.drain() != null) {
        closeQuietly(observed.drain());
      }
    } catch (IOException reopenFailed) {
      reopenFailed.addSuppressed(cause);
      throw new StorageException(
          "reopening EbTxStore at " + dir + " after a closed channel at slot " + slot,
          reopenFailed);
    }
  }

  /**
   * The transaction bodies persisted for the Endorser Block {@code ebHash} announced at {@code
   * slot}, read fresh from disk, or empty if that exact EB was never stored. The returned list is
   * immutable and each {@code byte[]} is a fresh copy (safe to hand to a fold).
   */
  public Optional<List<byte[]>> get(long slot, byte[] ebHash) {
    return readOnStoreThread(lookupKey(slot, ebHash), slot);
  }

  /**
   * A <b>legacy v1</b> (slot-only) record, if this store was written by a bean that predates the P1
   * (slot, EB hash) key. Present only for records the upgrade inherited; never written. The caller
   * <b>must log loudly</b> — a slot-only resolution cannot distinguish two EBs announced at the
   * same slot, which is exactly the defect the hash key closes.
   */
  public Optional<List<byte[]>> getLegacyBySlot(long slot) {
    return readOnStoreThread(new EbKey(slot, EMPTY_HASH), slot);
  }

  /** {@link #read} on a reader thread (see the class doc); the caller waits uninterruptibly. */
  private Optional<List<byte[]>> readOnStoreThread(EbKey key, long slot) {
    try {
      return onStoreThread(readerThreads, () -> read(key, slot));
    } catch (IOException unexpected) {
      // read() wraps its own I/O failures; this is only the checked signature of the hand-off.
      throw new StorageException(
          "reading EB tx bodies at slot " + slot + " from " + dir, unexpected);
    }
  }

  /** The read itself; runs on a reader thread, never on the caller's. */
  private Optional<List<byte[]>> read(EbKey key, long slot) {
    for (int attempt = 0; ; attempt++) {
      Snapshot current = snapshot; // the (channel, offsets) pair — always read as one
      long[] loc = current.index().get(key);
      if (loc == null) {
        return Optional.empty();
      }
      try {
        if (loc[1] < 0 || loc[1] > MAX_RECORD_BYTES) {
          return Optional.empty();
        }
        ByteBuffer buf = ByteBuffer.allocate((int) loc[1]);
        long pos = loc[0];
        int zeroProgress = 0;
        FileChannel source = current.channelOf(loc);
        if (source == null) {
          // E34-F4: enterDrain shares the index with the snapshot it replaces, so a reader that
          // loaded the pre-drain snapshot can see an entry already moved into the drain file.
          // Re-read the published snapshot, which carries the drain channel.
          if (attempt < 16) {
            Thread.onSpinWait();
            continue;
          }
          return Optional.empty();
        }
        while (buf.hasRemaining()) {
          int n = source.read(buf, pos);
          if (n < 0) {
            if (moved(current, key, loc) && attempt < 16) {
              break; // a drain moved it, then truncated its old place: read it where it is now
            }
            return Optional.empty(); // truncated under us — treat as absent
          }
          if (n == 0) {
            if (++zeroProgress > MAX_CONSECUTIVE_ZERO_PROGRESS) {
              throw new IOException("channel made no read progress at " + pos);
            }
            Thread.onSpinWait();
          } else {
            zeroProgress = 0;
          }
          pos += n;
        }
        if (buf.hasRemaining()) {
          continue; // moved (see above): retry on the current index entry
        }
        buf.flip();
        // A6: verify the record CRC on every fresh read. scan() checks it at open and
        // pruneBelow() checks it when copying survivors, but neither covers corruption that
        // arrives BETWEEN open and use — bit rot, a stray write — and a changed transaction body
        // stays structurally parseable, so decode() will not necessarily notice. Returning an
        // unverified closure to the fold is the failure this closes.
        //
        // Empty, not an exception: the resolver contract (LeiosSidecarClosures.live) reads empty
        // as "not held", which makes the fold re-acquire authenticated bytes from the network.
        // That is the recovery this caller wants; a throw would take the node down instead.
        if (!crcMatches(buf)) {
          if (moved(current, key, loc) && attempt < 16) {
            continue; // a drain moved it while this read ran
          }
          return Optional.empty();
        }
        List<byte[]> txs = decode(buf, key.ebHash(), slot);
        if (!commitsToItsKey(key, loc, txs) && closureCheckEnforce) {
          // BF-3: local corruption. Drop exactly this entry (a concurrent rewrite that moved it
          // keeps its own), so contains() turns false and a re-acquired closure is persisted again.
          current.index().remove(key, loc);
          return Optional.empty();
        }
        return Optional.of(txs);
      } catch (java.nio.channels.ClosedChannelException replaced) {
        // WS96 (b): a dead channel does not always mean a concurrent pruneBelow already published
        // a fresh snapshot to retry against. Before reads moved onto the store's reader threads,
        // a reader's OWN interrupt closed the channel for every caller; a read-only boot replay
        // (SettledSinkReplay#rebuild) never calls put(), so nothing else was ever going to
        // self-heal it the way put() does (the 2026-09-03 fix, "a store that heals is strictly
        // better than one that wedges a consensus path"). An unchanged snapshot (current ==
        // snapshot) used to be read as "the store itself was closed" and refuse immediately; it
        // actually just means nobody has reopened it YET — so reopen it here, exactly as put()
        // would, before giving up. Proven: a WS92 refold's fast-restart replay hit this exact
        // StorageException for an EB body an independent out-of-band scan showed was present,
        // complete and CRC-valid on disk (7346 records, clean EOF, no torn tail). The heal stays
        // for any other cause of a closed channel.
        if (attempt >= 16) {
          throw new StorageException(
              "reading EB tx bodies at slot " + slot + " from " + dir, replaced);
        }
        if (current == snapshot) {
          synchronized (this) { // exclusive with a writer's task, which runs under the monitor
            reopenAfterClose(current, replaced, slot);
          }
        }
        // else: a concurrent self-heal/prune already republished a fresh snapshot; the next loop
        // iteration re-reads `snapshot` and retries against it.
      } catch (IOException e) {
        throw new StorageException("reading EB tx bodies at slot " + slot + " from " + dir, e);
      }
    }
  }

  /** Whether the record {@code loc} a read used has since been moved or republished. */
  private boolean moved(Snapshot seen, EbKey key, long[] loc) {
    return snapshot != seen || seen.index().get(key) != loc;
  }

  /**
   * Whether a record has been persisted for the EB {@code ebHash} announced at {@code slot} (a
   * lock-free index check, no disk read).
   */
  public boolean contains(long slot, byte[] ebHash) {
    return snapshot.index().containsKey(lookupKey(slot, ebHash));
  }

  /** Number of distinct (slot, EB hash) records stored. */
  public long size() {
    return snapshot.index().size();
  }

  private static final byte[] EMPTY_HASH = new byte[0];

  private static EbKey key(long slot, byte[] ebHash) {
    return new EbKey(slot, ebHash.clone());
  }

  /**
   * A lookup-only index key: {@link ConcurrentHashMap} lookups retain neither the key nor its
   * bytes, so the caller's array is referenced, not cloned. Never use for insertion.
   */
  private static EbKey lookupKey(long slot, byte[] ebHash) {
    return new EbKey(slot, ebHash == null ? EMPTY_HASH : ebHash);
  }

  /**
   * How many survivors a rewrite or drain dropped because their stored bytes failed their CRC
   * (each already read as "not held"); see {@link #skipCorrupt}.
   */
  public long corruptRecordsSkipped() {
    return corruptSkipped.get();
  }

  /** The current durable length of the data file (a test seam for the torn-tail path). */
  public synchronized long dataFileLength() {
    return writeOffset + drainWriteOffset;
  }

  /**
   * Retire EB history older than {@code horizonSlot}: drop every record whose announce slot is
   * strictly below it — from the in-memory index <em>and</em> from disk — returning the number of
   * records removed. Same horizon semantics as {@link ImmutableDb#pruneBelow}, so both stores can
   * be driven from one {@link RetentionPolicy}/{@link Pruner} tick.
   *
   * <p>The surviving records are copied <b>verbatim</b> (magic, CRC and all, in file order) into a
   * staging file which is fsynced and then {@link StandardCopyOption#ATOMIC_MOVE}d over the live
   * name, so a crash mid-prune leaves the previous complete file in place — never a half-rewritten
   * one. The reopened channel and the rebuilt offset index are published as one {@link Snapshot};
   * the superseded channel is closed only after that publication, and a reader caught on it
   * retries. A prune that would remove nothing is a no-op (no rewrite, no fsync), so ticking often
   * is cheap.
   */
  public long pruneBelow(long horizonSlot) {
    long removed = compact(key -> key.slot() < horizonSlot, "below slot " + horizonSlot);
    certified.removeIf(key -> key.slot() < horizonSlot); // keeps the mark set bounded too
    return removed;
  }

  /**
   * Record that the fold asked for the closure of the EB {@code ebHash} announced at {@code slot}
   * as a <b>certified</b> closure — a CertRB on the chain the fold follows certifies it. Such a
   * record is never collected by {@link #pruneUncertifiedBelow}. Idempotent, lock-free, and
   * independent of whether the record exists yet. In memory only (see the class doc).
   */
  public void markCertified(long slot, byte[] ebHash) {
    certified.add(key(slot, ebHash == null ? new byte[0] : ebHash));
  }

  /**
   * Declare the certified set complete: every EB certified by a block the chain store holds has
   * been {@linkplain #markCertified marked} in this process. Until this is called {@link
   * #pruneUncertifiedBelow} collects nothing.
   */
  public void markCertifiedSetComplete() {
    certifiedSetComplete = true;
  }

  /** Whether {@link #markCertifiedSetComplete} has been called on this instance. */
  public boolean certifiedSetComplete() {
    return certifiedSetComplete;
  }

  /**
   * Collect the EBs announced strictly below {@code frontierSlot} that were never {@linkplain
   * #markCertified marked certified}, from the index and from disk, returning how many records were
   * removed (S-EBTX-GROW). Collects nothing until the certified set is {@linkplain
   * #markCertifiedSetComplete complete}, and never a legacy slot-only record.
   *
   * <p>The caller chooses a frontier below which every certification on its chain has already been
   * folded (and so marked); the node uses {@code min(settled tip slot, fold frontier)}. Same crash
   * behaviour as {@link #pruneBelow}: the previous complete file survives a crash mid-rewrite.
   */
  public long pruneUncertifiedBelow(long frontierSlot) {
    if (!certifiedSetComplete) {
      return 0;
    }
    return compact(
        key ->
            key.slot() < frontierSlot
                && key.ebHash().length != 0 // a legacy record's certification cannot be told
                && !certified.contains(key),
        "uncertified below slot " + frontierSlot);
  }

  /**
   * Drop every record whose key matches {@code drop}, rewriting the survivors into a staging file
   * that an atomic rename publishes. Returns the number of records removed; {@code 0} when nothing
   * matched or the rewrite was deferred (see below).
   *
   * <p><b>Two phases, so a large rewrite never holds the writers (E34).</b> The first collection on
   * darwin-2 rewrites tens of GB. The old rewrite ran entirely under the monitor on the I/O thread,
   * so every {@link #put} — including the live fold's write-through — waited for the whole copy.
   * Now:
   *
   * <ol>
   *   <li><b>Bulk copy, unlocked.</b> Under the monitor, take the snapshot and the append cursor
   *       (the cut). Then, without the monitor and on the store's own compaction thread, copy every
   *       surviving record below the cut into the staging file and fsync it, paced at {@link
   *       #COMPACT_RATE_PROPERTY}. The file is append-only, so those bytes do not change while
   *       {@link #put} keeps appending past the cut and {@link #get} keeps reading.
   *   <li><b>Tail and publish, locked.</b> Under the monitor, on the I/O thread: re-read the index
   *       (now stable). Each survivor the bulk copy moved keeps its new offset; anything else that
   *       survives — records appended past the cut, or a record that became certified meanwhile —
   *       is copied now. Then fsync, rename, directory fsync, reopen and publish, as before. This
   *       phase copies only what arrived during the bulk copy.
   * </ol>
   *
   * If the snapshot changed between the phases (a closed-channel heal reopened the file) or the
   * bulk copy's channel closed under it, the staging file is dropped and the rewrite is retried on
   * the next tick.
   *
   * <p><b>When.</b> Only once the records to drop are at least {@link
   * #COMPACT_GARBAGE_RATIO_PROPERTY} of the file: each rewrite moves every survivor, so ticking it
   * for a handful of records would rewrite the whole file every few minutes.
   *
   * <p><b>Disk guard, and the drain.</b> The rewrite needs the survivors' bytes of extra space
   * until the rename frees the old file. When the volume would keep less than {@link
   * #COMPACT_MIN_FREE_PROPERTY} free after writing them (darwin-2's first collection: ~54 GB file,
   * survivors far larger than the ~14 GB free), the store <b>drains</b> instead: appends switch to
   * a second file ({@link #DRAIN_FILE}), and chunk by chunk ({@link #DRAIN_CHUNK_PROPERTY}, under
   * the monitor) the data file's last records are moved there or dropped, fsynced, and the data
   * file truncated below them. Extra space is one chunk; the drain pauses when even that would
   * break the headroom, and a restart resumes it (an open reads both files). When the data file is
   * empty the drain file is renamed over it. Neither path ever fills the disk.
   */
  private long compact(Predicate<EbKey> drop, String what) {
    synchronized (compactionLock) {
      requireOpen("prune");
      final Snapshot base;
      final long cut;
      synchronized (this) {
        base = snapshot;
        cut = writeOffset;
      }
      long minFree = longProperty(COMPACT_MIN_FREE_PROPERTY, DEFAULT_COMPACT_MIN_FREE_BYTES);
      if (base.drain() != null) {
        return drain(drop, what, minFree); // a drain is running (or survived a restart): resume it
      }
      // Weakly consistent while put() appends; anything at or past the cut waits for phase 2.
      List<Map.Entry<EbKey, long[]>> bulk = new ArrayList<>();
      long dropping = 0;
      long droppingBytes = 0;
      long bulkBytes = 0;
      for (Map.Entry<EbKey, long[]> entry : base.index().entrySet()) {
        long[] loc = entry.getValue();
        if (loc[0] + loc[1] > cut) {
          continue;
        }
        if (drop.test(entry.getKey())) {
          dropping++;
          droppingBytes += loc[1];
        } else {
          bulk.add(Map.entry(entry.getKey(), loc));
          bulkBytes += loc[1];
        }
      }
      if (dropping == 0) {
        return 0;
      }
      double ratio = garbageRatio();
      if (droppingBytes < ratio * cut) {
        return 0; // not worth rewriting the file yet; a later tick drops these with more
      }
      long usable = usableSpace();
      if (usable - bulkBytes < minFree) {
        long chunkBytes = drainChunkBytes();
        if (usable - Math.min(chunkBytes, bulkBytes) < minFree) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⚠️ eb-txs: deferring the collection of %d record(s) %s: %d byte(s) free, %d"
                      + " must stay free (%s), and even one %d-byte drain chunk would break that."
                      + " Nothing is dropped; free disk space to let it run.",
                  dropping, what, usable, minFree, COMPACT_MIN_FREE_PROPERTY, chunkBytes));
          return 0;
        }
        // The survivors do not fit beside the file. Drain it instead: consume it from its end
        // into a second file, one bounded chunk at a time, so the extra space is one chunk.
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🧹 eb-txs: draining %d byte(s) in place to drop %d record(s) %s: the %d survivor"
                    + " byte(s) do not fit in the %d free byte(s) with %d to spare",
                cut, dropping, what, bulkBytes, usable, minFree));
        synchronized (this) {
          try {
            onStoreThread(ioThread, this::enterDrain);
          } catch (IOException e) {
            throw new StorageException("starting to drain " + dataFile, e);
          }
        }
        return drain(drop, what, minFree);
      }
      Path staging = dir.resolve(COMPACTING_FILE);
      boolean published = false;
      try {
        long started = System.nanoTime();
        Map<Long, Long> moved = new java.util.HashMap<>();
        long bulkEnd;
        try {
          bulkEnd = onStoreThread(compactThread, () -> copyBulk(base, bulk, staging, moved, what));
        } catch (ClosedChannelException channelReplaced) {
          return 0; // a heal or close replaced the channel under the bulk copy; retry next tick
        }
        long bulkNanos = System.nanoTime() - started;
        long removed;
        synchronized (this) {
          removed =
              onStoreThread(
                  ioThread,
                  () -> publishCompaction(base, cut, staging, bulkEnd, moved, drop, what));
        }
        published = removed >= 0;
        if (removed > 0 && bulkBytes >= LOG_COMPACTION_ABOVE_BYTES) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🧹 eb-txs: rewrote %d survivor byte(s) of %d (%s) in %.1f s unlocked + %.1f s"
                      + " locked; dropped %d record(s)",
                  bulkBytes,
                  cut,
                  what,
                  bulkNanos / 1e9,
                  (System.nanoTime() - started - bulkNanos) / 1e9,
                  removed));
        }
        return Math.max(removed, 0);
      } catch (IOException e) {
        throw new StorageException("pruning EB tx bodies " + what + " in " + dir, e);
      } finally {
        if (!published) {
          try {
            Files.deleteIfExists(staging); // a symlink is unlinked, never followed
          } catch (IOException ignored) {
            // The next open deletes it too.
          }
        }
      }
    }
  }

  /** Switch appends to a fresh {@link #DRAIN_FILE}. On the I/O thread under the monitor. */
  private Void enterDrain() throws IOException {
    requireOpen("prune");
    Snapshot current = snapshot;
    FileChannel drain =
        FileChannel.open(
            dir.resolve(DRAIN_FILE),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
    forceDirectory(dir); // the drain file must be found by a reopen once it holds a record
    drainWriteOffset = 0;
    snapshot = new Snapshot(current.channel(), current.index(), drain);
    return null;
  }

  /** What one {@link #drainChunk} did. */
  private record DrainStep(long removed, long copied, boolean finished) {}

  /**
   * Drain the data file into the {@link #DRAIN_FILE} (see {@link #compact}): repeatedly, under the
   * monitor, move the records of the file's last chunk that {@code drop} keeps, fsync them, then
   * truncate the data file below them. When the data file is empty the drain file is renamed over
   * it. Pauses — staying in drain mode, which a restart resumes — when a chunk would leave less
   * than {@code minFree} free (an APFS clone of the old file keeps its blocks allocated, so a
   * truncate need not free anything). Returns the records removed by this call.
   */
  private long drain(Predicate<EbKey> drop, String what, long minFree) {
    long chunkBytes = drainChunkBytes();
    long bytesPerSecond = longProperty(COMPACT_RATE_PROPERTY, DEFAULT_COMPACT_BYTES_PER_SECOND);
    long started = System.nanoTime();
    long removed = 0;
    long copied = 0;
    while (true) {
      if (closed || Thread.currentThread().isInterrupted()) {
        return removed;
      }
      long usable = usableSpace();
      long left;
      synchronized (this) {
        left = writeOffset; // what the data file still holds: no chunk copies more than that
      }
      if (usable - Math.min(chunkBytes, left) < minFree) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠️ eb-txs: drain paused %s: %d byte(s) free, %d must stay free (%s); it resumes"
                    + " on a later tick. Nothing is lost: every record is in one of the two"
                    + " files.",
                what, usable, minFree, COMPACT_MIN_FREE_PROPERTY));
        return removed;
      }
      DrainStep step;
      synchronized (this) {
        try {
          step = onStoreThread(ioThread, () -> drainChunk(drop, chunkBytes, what));
        } catch (IOException e) {
          throw new StorageException("draining EB tx bodies " + what + " in " + dir, e);
        }
      }
      removed += step.removed();
      copied += step.copied();
      if (step.finished()) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🧹 eb-txs: drain finished %s: dropped %d record(s), moved %d byte(s) in %.1f s",
                what, removed, copied, (System.nanoTime() - started) / 1e9));
        return removed;
      }
      pace(started, copied, bytesPerSecond); // unlocked: writers run between chunks
      try {
        Thread.sleep(1); // and let a waiting writer take the monitor even when nothing was copied
      } catch (InterruptedException stop) {
        Thread.currentThread().interrupt();
        return removed; // the node is stopping; the drain resumes on the next start
      }
    }
  }

  /**
   * One drain step, on the I/O thread under the monitor. Moves the surviving records of the data
   * file's last {@code chunkBytes} (at least one record) to the drain file, fsyncs them, publishes
   * their new index entries, drops the rest from the index, and only then truncates the data file
   * below them — so a crash at any point leaves every kept record in one of the two files (a
   * duplicate in both resolves to the drain copy, which a reopen scans last). Finishes the drain
   * when the data file holds nothing.
   */
  private DrainStep drainChunk(Predicate<EbKey> drop, long chunkBytes, String what)
      throws IOException {
    requireOpen("prune");
    Snapshot current = snapshot;
    FileChannel drain = current.drain();
    ConcurrentHashMap<EbKey, long[]> index = current.index();
    List<Map.Entry<EbKey, long[]>> inData = new ArrayList<>();
    for (Map.Entry<EbKey, long[]> entry : index.entrySet()) {
      if (entry.getValue().length == 2) {
        inData.add(entry);
      }
    }
    if (inData.isEmpty()) {
      finishDrain(current);
      return new DrainStep(0, 0, true);
    }
    inData.sort(Comparator.comparingLong(e -> e.getValue()[0]));
    int first = inData.size() - 1;
    long chunkFloor = writeOffset - chunkBytes;
    while (first > 0 && inData.get(first - 1).getValue()[0] >= chunkFloor) {
      first--;
    }
    List<Map.Entry<EbKey, long[]>> chunk = inData.subList(first, inData.size());
    long chunkStart = chunk.get(0).getValue()[0];
    long at = drainWriteOffset;
    List<Map.Entry<EbKey, long[]>> movedTo = new ArrayList<>();
    List<Map.Entry<EbKey, long[]>> dropped = new ArrayList<>();
    List<Map.Entry<EbKey, long[]>> corrupt = new ArrayList<>();
    try {
      for (Map.Entry<EbKey, long[]> entry : chunk) {
        long[] loc = entry.getValue();
        if (drop.test(entry.getKey())) {
          dropped.add(entry);
          continue;
        }
        long end = copyRecord(current.channel(), loc[0], (int) loc[1], drain, at, what);
        if (end < 0) {
          corrupt.add(entry); // unreadable already: skip it rather than stall the drain
          continue;
        }
        movedTo.add(Map.entry(entry.getKey(), new long[] {at, loc[1], 1}));
        at = end;
      }
      drain.force(true); // the moved records must be durable before their old place goes
    } catch (IOException | RuntimeException copyFailed) {
      if (at > drainWriteOffset && drain.isOpen()) {
        try {
          drain.truncate(drainWriteOffset);
          drain.force(true);
        } catch (IOException | RuntimeException healFailed) {
          copyFailed.addSuppressed(healFailed);
        }
      }
      throw copyFailed;
    }
    long copied = at - drainWriteOffset;
    drainWriteOffset = at;
    // Publish each moved record's new place only if its entry is still the one copied (a put
    // during this step cannot happen — it waits for the monitor — but stay exact).
    int m = 0;
    for (Map.Entry<EbKey, long[]> entry : chunk) {
      if (m < movedTo.size() && movedTo.get(m).getKey().equals(entry.getKey())) {
        index.replace(entry.getKey(), entry.getValue(), movedTo.get(m).getValue());
        m++;
      }
    }
    for (Map.Entry<EbKey, long[]> entry : dropped) {
      index.remove(entry.getKey(), entry.getValue());
    }
    for (Map.Entry<EbKey, long[]> entry : corrupt) {
      if (index.remove(entry.getKey(), entry.getValue())) {
        skipCorrupt(entry.getKey(), entry.getValue()[0], what);
      }
    }
    current.channel().truncate(chunkStart);
    current.channel().force(true);
    writeOffset = chunkStart;
    return new DrainStep(dropped.size(), copied, false);
  }

  /**
   * The data file is empty: rename the drain file over it and publish it as the only file. Its
   * channel stays open (same inode), so readers of drain entries are undisturbed.
   */
  private void finishDrain(Snapshot current) throws IOException {
    current.channel().truncate(0);
    current.channel().force(true);
    Files.move(
        dir.resolve(DRAIN_FILE),
        dataFile,
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
    ConcurrentHashMap<EbKey, long[]> index = new ConcurrentHashMap<>();
    for (Map.Entry<EbKey, long[]> entry : current.index().entrySet()) {
      long[] loc = entry.getValue();
      index.put(entry.getKey(), new long[] {loc[0], loc[1]});
    }
    writeOffset = drainWriteOffset;
    drainWriteOffset = 0;
    snapshot = new Snapshot(current.drain(), index);
    closeQuietly(current.channel());
    // A crash before this force lands may leave the old name pair on disk: an empty data file and
    // the drain file, which a reopen resumes as a drain and finishes again.
    forceDirectory(dir);
  }

  /**
   * Phase 1 of {@link #compact}: copy {@code bulk} (in file order) from {@code base} into a fresh
   * {@code staging} file, CRC-checking each record, recording old → new offsets in {@code moved},
   * and fsync. Runs on the compaction thread without the monitor. Returns the staging length.
   */
  private long copyBulk(
      Snapshot base,
      List<Map.Entry<EbKey, long[]>> bulk,
      Path staging,
      Map<Long, Long> moved,
      String what)
      throws IOException {
    bulk.sort(Comparator.comparingLong(e -> e.getValue()[0])); // preserve file order
    long bytesPerSecond = longProperty(COMPACT_RATE_PROPERTY, DEFAULT_COMPACT_BYTES_PER_SECOND);
    long started = System.nanoTime();
    long at = 0;
    try (FileChannel out =
        FileChannel.open(
            staging,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS)) {
      for (Map.Entry<EbKey, long[]> survivor : bulk) {
        long from = survivor.getValue()[0];
        long end = copyRecord(base.channel(), from, (int) survivor.getValue()[1], out, at, what);
        if (end < 0) {
          continue; // corrupt: not moved; phase 2 meets it again, drops it and reports it
        }
        moved.put(from, at);
        at = end;
        pace(started, at, bytesPerSecond);
      }
      out.force(true);
    }
    return at;
  }

  /**
   * Phase 2 of {@link #compact}, on the I/O thread under the monitor: copy the survivors the bulk
   * copy did not move, then fsync, rename and publish. Returns the number of records removed, or
   * {@code -1} when the snapshot changed since the cut (nothing published; retry next tick).
   */
  private long publishCompaction(
      Snapshot base,
      long cut,
      Path staging,
      long bulkEnd,
      Map<Long, Long> moved,
      Predicate<EbKey> drop,
      String what)
      throws IOException {
    requireOpen("prune");
    if (snapshot != base) {
      return -1;
    }
    ConcurrentHashMap<EbKey, long[]> index = new ConcurrentHashMap<>();
    List<Map.Entry<EbKey, long[]>> late = new ArrayList<>();
    long removed = 0;
    for (Map.Entry<EbKey, long[]> entry : base.index().entrySet()) {
      long[] loc = entry.getValue();
      if (drop.test(entry.getKey())) {
        removed++;
        continue;
      }
      Long movedTo = loc[0] + loc[1] <= cut ? moved.get(loc[0]) : null;
      if (movedTo != null) {
        index.put(entry.getKey(), new long[] {movedTo, loc[1]});
      } else {
        late.add(entry);
      }
    }
    late.sort(Comparator.comparingLong(e -> e.getValue()[0]));
    long at = bulkEnd;
    try (FileChannel out =
        FileChannel.open(staging, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      for (Map.Entry<EbKey, long[]> survivor : late) {
        long from = survivor.getValue()[0];
        long len = survivor.getValue()[1];
        long end = copyRecord(base.channel(), from, (int) len, out, at, what);
        if (end < 0) {
          skipCorrupt(survivor.getKey(), from, what); // not published: it reads as not held anyway
          continue;
        }
        index.put(survivor.getKey(), new long[] {at, len});
        at = end;
      }
      // A bulk-copied record can be superseded by a later put of the same key (identical bytes,
      // an EB is immutable); the copy appended above comes later, so a rescan's last-write-wins
      // resolves it the same way this index does.
      out.truncate(at);
      out.force(true); // the survivors must be durable before the rename that publishes them
    }
    Files.move(
        staging, dataFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    final FileChannel reopened;
    try {
      // The rename's durability is unproven until the directory force lands; like the reopen
      // below, a failure here must take the self-heal path, not leave the snapshot pointing at
      // the unlinked pre-prune inode.
      if (postRenameFailureForTest != null) {
        throw postRenameFailureForTest;
      }
      forceDirectory(dir);
      reopened =
          FileChannel.open(
              dataFile,
              StandardOpenOption.READ,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS);
    } catch (UncheckedIOException | StorageException | IOException publishFailed) {
      // The rename above already published the compacted file, so the old channel now dangles
      // on the unlinked inode: any later put through it would vanish silently. Close it — but
      // keep the survivors' (post-compaction) index, so contains/size/get still see the records
      // the published file holds: the next put (or read, on its ClosedChannelException)
      // self-heals by reopening the live file (reopenAfterClose).
      closeQuietly(base.channel());
      snapshot = new Snapshot(base.channel(), index);
      throw new StorageException("pruning EB tx bodies " + what + " in " + dir, publishFailed);
    }
    writeOffset = at;
    snapshot = new Snapshot(reopened, index);
    // Only now: a reader caught on the old channel retries on the fresh snapshot. Quiet: the
    // prune already succeeded, so a close failure must not fail it.
    closeQuietly(base.channel());
    return removed;
  }

  /**
   * Copy the record of {@code len} bytes at {@code from} in {@code in} verbatim to {@code out} at
   * {@code at}, returning the new end. Verifies the CRC first (MEDIUM-12): a bit-rotted survivor
   * copied verbatim would make the next open's scan truncate at it, losing it AND every survivor
   * after it, so it is not copied. Returns {@code -1} for such a record and writes nothing; the
   * caller drops its index entry and reports it ({@link #skipCorrupt}). A read of that record
   * already returns empty, so the closure is re-acquired from the network, as for any record the
   * store does not hold.
   */
  private long copyRecord(FileChannel in, long from, int len, FileChannel out, long at, String what)
      throws IOException {
    ByteBuffer record = readAt(in, from, len);
    if (record == null) {
      throw new StorageException(
          "EB record at offset " + from + " vanished during prune " + what + " in " + dir);
    }
    if (!crcMatches(record)) {
      return -1;
    }
    int zeroProgress = 0;
    while (record.hasRemaining()) {
      int n = out.write(record, at);
      if (n < 0) {
        throw new IOException("unexpected end of file at " + at);
      }
      if (n == 0) {
        if (++zeroProgress > MAX_CONSECUTIVE_ZERO_PROGRESS) {
          throw new IOException("channel made no write progress at " + at);
        }
        Thread.onSpinWait();
      } else {
        zeroProgress = 0;
      }
      at += n;
    }
    return at;
  }

  /**
   * BF-3: whether a keyed record's bytes re-hash to the EB hash it is stored under. True when no
   * check is attached or the record is a legacy slot-only one; a mismatch is counted and logged
   * with the EB key, the record's offset and the committed vs re-hashed EB hash (rate-limited like
   * {@link #skipCorrupt}).
   */
  private boolean commitsToItsKey(EbKey key, long[] loc, List<byte[]> txs) {
    ClosureCheck check = closureCheck;
    if (check == null || key.ebHash().length == 0) {
      return true;
    }
    byte[] rehashed;
    try {
      rehashed = check.ebHashOf(txs);
    } catch (RuntimeException failed) {
      rehashed = null; // a closure the check cannot even hash commits to nothing
    }
    if (rehashed != null && Arrays.equals(rehashed, key.ebHash())) {
      return true;
    }
    long n = closureCheckMismatches.incrementAndGet();
    try {
      closureCheckMismatchListener.run();
    } catch (RuntimeException listenerBug) {
      // a metric must never cost the read
    }
    if (n <= CORRUPT_LOG_FIRST || n % 100 == 0) {
      HexFormat hex = HexFormat.of();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ eb-txs: stored closure for slot %d, EB %s (%d txs, record at offset %d of %s)"
                  + " re-hashes to %s, not its committed EB hash — local corruption; %s (%d so"
                  + " far).",
              key.slot(),
              hex.formatHex(key.ebHash()),
              txs.size(),
              loc[0],
              loc.length > 2 ? DRAIN_FILE : DATA_FILE,
              rehashed == null ? "nothing (unhashable)" : hex.formatHex(rehashed),
              closureCheckEnforce
                  ? "ENFORCE: refused and dropped from the index, re-acquired on demand"
                  : "MONITOR (default): served anyway, enforce refuses it",
              n));
    }
    return false;
  }

  /**
   * Account for a survivor skipped because its bytes failed their CRC: count it and log a WARNING
   * naming its slot and EB hash. Rate-limited to the first {@value #CORRUPT_LOG_FIRST} per store,
   * then every 100th, so a badly rotted file cannot flood the log.
   */
  private void skipCorrupt(EbKey key, long offset, String what) {
    long n = corruptSkipped.incrementAndGet();
    if (n <= CORRUPT_LOG_FIRST || n % 100 == 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ eb-txs: skipped a corrupt record %s (CRC mismatch at offset %d in %s): slot %d,"
                  + " EB %s; it is no longer held and is re-acquired on demand (%d skipped so far).",
              what,
              offset,
              dir,
              key.slot(),
              HexFormat.of().formatHex(key.ebHash()),
              n));
    }
  }

  /** Sleep so that {@code bytes} since {@code startedNanos} stay at or under the given rate. */
  private static void pace(long startedNanos, long bytes, long bytesPerSecond) {
    if (bytesPerSecond <= 0) {
      return; // unpaced
    }
    long dueNanos = (long) (bytes * 1e9 / bytesPerSecond);
    long aheadMillis = (dueNanos - (System.nanoTime() - startedNanos)) / 1_000_000;
    if (aheadMillis > 0) {
      try {
        Thread.sleep(aheadMillis);
      } catch (InterruptedException never) {
        Thread.currentThread().interrupt(); // store threads are never interrupted
      }
    }
  }

  /** Usable bytes on the store's volume (or the test override). */
  private long usableSpace() {
    java.util.function.LongSupplier override = usableSpaceForTest;
    if (override != null) {
      return override.getAsLong();
    }
    try {
      return Files.getFileStore(dir).getUsableSpace();
    } catch (IOException e) {
      throw new StorageException("reading the free space of " + dir, e);
    }
  }

  private static long drainChunkBytes() {
    return Math.max(1, longProperty(DRAIN_CHUNK_PROPERTY, DEFAULT_DRAIN_CHUNK_BYTES));
  }

  /** The configured garbage ratio; the default unless the property is a number in (0, 1). */
  static double garbageRatio() {
    double ratio = doubleProperty(COMPACT_GARBAGE_RATIO_PROPERTY, DEFAULT_COMPACT_GARBAGE_RATIO);
    return ratio > 0 && ratio < 1 ? ratio : DEFAULT_COMPACT_GARBAGE_RATIO; // false for NaN too
  }

  private static double doubleProperty(String name, double fallback) {
    String value = System.getProperty(name);
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      return Double.parseDouble(value.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static long longProperty(String name, long fallback) {
    String value = System.getProperty(name);
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private void requireOpen(String operation) {
    if (closed) {
      throw new StorageException("EbTxStore at " + dir + " is closed; refusing to " + operation);
    }
  }

  /**
   * Best-effort close: a close failure must never fail an already-published prune. Package-visible
   * so the regression test can prove a close failure stays quiet.
   */
  static void closeQuietly(FileChannel channel) {
    try {
      channel.close();
    } catch (IOException ignored) {
      // The channel is unusable either way; the snapshot already points elsewhere.
    }
  }

  /**
   * Force and close the data file. {@code synchronized} so it cannot interleave with an in-flight
   * {@link #put}/{@link #pruneBelow} — the same posture {@code ImmutableDb.close} takes (LOWLVL-7).
   * Both of those mutate under this monitor, so an unsynchronised close could close the channel
   * mid-append (a {@code ClosedChannelException} out of a settled write), or read {@code snapshot}
   * before a prune's publish and then force+close the superseded channel while the rewritten one
   * leaks. Safe to hold the monitor: nothing here re-enters it.
   */
  @Override
  public synchronized void close() {
    closed = true; // before the channel goes: a later put must refuse, not heal the store open
    Snapshot current = snapshot;
    try {
      onStoreThread(
          ioThread,
          () -> {
            current.channel().force(true);
            current.channel().close();
            if (current.drain() != null) {
              current.drain().force(true);
              current.drain().close();
            }
            return null;
          });
    } catch (IOException e) {
      throw new StorageException("closing EbTxStore at " + dir + " failed", e);
    }
  }

  /**
   * fsync the store directory so the prune's rename is durable, where the filesystem allows it: an
   * unsupported directory open is not a failure (the same "where supported" posture {@link
   * ImmutableDb} takes), but a failed force on an opened directory is — the rename's durability is
   * unproven and the caller must hear about it.
   */
  private static void forceDirectory(Path directory) {
    final FileChannel opened;
    try {
      opened = FileChannel.open(directory, StandardOpenOption.READ);
    } catch (IOException | RuntimeException unsupported) {
      // directory fsync unavailable on this filesystem — the atomic rename still stands
      return;
    }
    try (opened) {
      forceChannel(opened);
    } catch (IOException forceFailed) {
      // CN158: classified as a storage failure (node halt), not a raw UncheckedIOException.
      throw new StorageException("forcing directory " + directory, forceFailed);
    }
  }

  /**
   * Force one open channel's data and metadata. Package-visible so the regression test can prove a
   * failed {@code force} surfaces instead of being swallowed with the open-unsupported case.
   */
  static void forceChannel(FileChannel channel) throws IOException {
    channel.force(true);
  }

  // ---- internals --------------------------------------------------------------------------------

  /** Serialise one v2 record for {@code (slot, ebHash)} + {@code txBodies} (see the class doc). */
  private static byte[] encode(long slot, byte[] ebHash, List<byte[]> txBodies) {
    int bodyLen = 4 + ebHash.length + 4; // ebHashLen + hash + txCount
    for (byte[] tx : txBodies) {
      bodyLen += 4 + tx.length;
    }
    ByteBuffer buf = ByteBuffer.allocate(4 + 8 + bodyLen + CRC_LEN);
    buf.putInt(MAGIC);
    int crcStart = buf.position();
    buf.putLong(slot);
    buf.putInt(ebHash.length);
    buf.put(ebHash);
    buf.putInt(txBodies.size());
    for (byte[] tx : txBodies) {
      buf.putInt(tx.length);
      buf.put(tx);
    }
    CRC32 crc = new CRC32();
    crc.update(buf.array(), crcStart, buf.position() - crcStart);
    buf.putInt((int) crc.getValue());
    return buf.array();
  }

  /**
   * Whether the record in {@code buf} (positioned at its magic, limited at its last CRC byte) still
   * matches its stored CRC-32 — computed, as {@link #encode} does, over {@code slot} through the
   * last transaction byte. A6: the read path must not trust bytes it has not checked.
   */
  private static boolean crcMatches(ByteBuffer buf) {
    int base = buf.position();
    int len = buf.remaining();
    if (len < 4 + CRC_LEN) {
      return false; // too short to carry a header and a checksum at all
    }
    CRC32 crc = new CRC32();
    crc.update(buf.array(), buf.arrayOffset() + base + 4, len - 4 - CRC_LEN);
    return (int) crc.getValue() == buf.getInt(base + len - CRC_LEN);
  }

  /**
   * Parse a complete record (already validated during scan) into its tx bodies — v2 ({@code EBT2},
   * with the EB hash) or a legacy v1 ({@code EBTX}) record.
   */
  private static List<byte[]> decode(ByteBuffer buf, byte[] expectedHash, long expectedSlot) {
    int magic = buf.getInt();
    long slot = buf.getLong();
    if ((magic != MAGIC && magic != MAGIC_V1) || slot != expectedSlot) {
      throw new StorageException(
          "corrupt EB record: magic/slot mismatch (expected slot " + expectedSlot + ")");
    }
    if (magic == MAGIC) {
      // A6: bind the record to the key it was fetched under. The index maps (slot, EB hash) to an
      // offset; if that mapping is ever wrong, a CRC-clean record for a DIFFERENT EB would
      // otherwise be returned as this EB's closure, which the CRC alone cannot detect. The stored
      // hash is compared in place against the input array (no copy on the match path); only a
      // mismatch allocates the bytes for the error message.
      int hashLen = buf.getInt();
      int hashAt = buf.position();
      int absoluteAt = buf.arrayOffset() + hashAt;
      boolean matches =
          hashLen == expectedHash.length
              && hashLen <= buf.remaining()
              && Arrays.equals(
                  expectedHash,
                  0,
                  expectedHash.length,
                  buf.array(),
                  absoluteAt,
                  absoluteAt + hashLen);
      if (!matches) {
        byte[] storedHash = new byte[hashLen];
        buf.get(storedHash);
        throw new StorageException(
            "corrupt EB record at slot "
                + expectedSlot
                + ": stored EB hash "
                + HexFormat.of().formatHex(storedHash)
                + " does not match the requested key");
      }
      buf.position(hashAt + hashLen);
    }
    // The same bounds scan() applies before it indexes a record. The CRC was checked, but a record
    // rewritten in place after the scan could carry any count, and each drives an allocation.
    int txCount = buf.getInt();
    if (txCount < 0 || txCount > MAX_TX_COUNT) {
      throw new StorageException(
          "corrupt EB record at slot " + expectedSlot + ": implausible tx count " + txCount);
    }
    List<byte[]> txs = new ArrayList<>(Math.min(txCount, 1024));
    for (int i = 0; i < txCount; i++) {
      if (buf.remaining() < 4 + CRC_LEN) {
        throw new StorageException("corrupt EB record at slot " + expectedSlot + ": truncated");
      }
      int len = buf.getInt();
      if (len < 0 || len > MAX_TX_LEN || len > buf.remaining() - CRC_LEN) {
        throw new StorageException(
            "corrupt EB record at slot " + expectedSlot + ": implausible tx length " + len);
      }
      byte[] tx = new byte[len];
      buf.get(tx);
      txs.add(tx);
    }
    return Collections.unmodifiableList(txs);
  }

  private static final int SCAN_WINDOW_BYTES = 256 * 1024;

  /**
   * Scan the data file from the start, rebuilding the in-memory index and returning the offset of
   * the end of the last complete record. Stops at the first torn / short / CRC-mismatched record (a
   * crash tail) and truncates the file to that offset, so the store's on-disk state and its index
   * always agree and the next append lands cleanly.
   */
  private static long scan(
      FileChannel channel, ConcurrentHashMap<EbKey, long[]> index, boolean drainFile)
      throws IOException {
    long fileSize = channel.size();
    long offset = 0;
    ByteBuffer window = ByteBuffer.allocate(0);
    long windowStart = 0;
    while (offset + V1_HEADER_LEN + CRC_LEN <= fileSize) {
      if (offset < windowStart || offset + 4 + 8 > windowStart + window.limit()) {
        int readLen = (int) Math.min((long) SCAN_WINDOW_BYTES, fileSize - offset);
        ByteBuffer refilled = readAt(channel, offset, readLen);
        if (refilled == null) {
          break;
        }
        window = refilled;
        windowStart = offset;
      }
      int rel = (int) (offset - windowStart);
      int magic = window.getInt(rel);
      if (magic != MAGIC && magic != MAGIC_V1) {
        break; // torn / not a record boundary — stop at the last good offset
      }
      long slot = window.getLong(rel + 4);
      // v2 records carry the EB hash between the slot and the tx count; v1 records do not.
      byte[] ebHash = new byte[0];
      long cursor = offset + 4 + 8;
      if (magic == MAGIC) {
        ByteBuffer hashLenBuf = sliceWindow(channel, fileSize, window, windowStart, cursor, 4);
        if (hashLenBuf == null) {
          break;
        }
        int hashLen = hashLenBuf.getInt();
        if (hashLen < 0 || hashLen > MAX_EB_HASH_LEN || cursor + 4 + hashLen > fileSize) {
          break; // implausible hash length ⇒ a half-written record
        }
        ByteBuffer hashBuf =
            sliceWindow(channel, fileSize, window, windowStart, cursor + 4, hashLen);
        if (hashBuf == null) {
          break;
        }
        ebHash = new byte[hashLen];
        hashBuf.get(ebHash);
        cursor += 4 + hashLen;
      }
      if (cursor + 4 + CRC_LEN > fileSize) {
        break;
      }
      ByteBuffer countBuf = sliceWindow(channel, fileSize, window, windowStart, cursor, 4);
      if (countBuf == null) {
        break;
      }
      int txCount = countBuf.getInt();
      if (txCount < 0 || txCount > MAX_TX_COUNT) {
        break; // implausible count ⇒ a half-written record
      }
      long pos = cursor + 4;
      boolean torn = false;
      for (int i = 0; i < txCount; i++) {
        if (pos + 4 > fileSize) {
          torn = true;
          break;
        }
        if (pos < windowStart || pos + 4 > windowStart + window.limit()) {
          int readLen = (int) Math.min((long) SCAN_WINDOW_BYTES, fileSize - pos);
          ByteBuffer refilled = readAt(channel, pos, readLen);
          if (refilled == null) {
            torn = true;
            break;
          }
          window = refilled;
          windowStart = pos;
        }
        int len = window.getInt((int) (pos - windowStart));
        if (len < 0 || len > MAX_TX_LEN || pos + 4 + len > fileSize) {
          torn = true;
          break;
        }
        pos += 4 + len;
      }
      if (torn || pos + CRC_LEN > fileSize) {
        break;
      }
      // Verify the CRC over slot..last-tx-byte before trusting the record. The windowed
      // walk above bounds every part, but the difference itself is still long arithmetic: a
      // record longer than the bytes left in the file is torn, not a huge allocation.
      long bodyLength = pos - (offset + 4);
      long tailLength = bodyLength + CRC_LEN;
      if (bodyLength < 0
          || bodyLength > (long) Integer.MAX_VALUE - CRC_LEN
          || tailLength > fileSize - (offset + 4)) {
        break;
      }
      int bodyLen = (int) bodyLength;
      ByteBuffer bodyAndCrc =
          sliceWindow(channel, fileSize, window, windowStart, offset + 4, bodyLen + CRC_LEN);
      if (bodyAndCrc == null) {
        break;
      }
      int expectedCrc = bodyAndCrc.getInt(bodyAndCrc.position() + bodyLen);
      bodyAndCrc.limit(bodyAndCrc.position() + bodyLen);
      CRC32 crc = new CRC32();
      crc.update(bodyAndCrc);
      if ((int) crc.getValue() != expectedCrc) {
        break; // torn write — the record body does not match its checksum
      }
      long recordLen = pos + CRC_LEN - offset;
      // last-write-wins per (slot, ebHash): a later duplicate overwrites. A legacy v1 record lands
      // under the hash-unknown key, reachable only through getLegacyBySlot.
      index.put(
          key(slot, ebHash),
          drainFile ? new long[] {offset, recordLen, 1} : new long[] {offset, recordLen});
      offset += recordLen;
    }
    if (offset < fileSize) {
      channel.truncate(offset); // drop the torn tail so appends resume cleanly
      channel.force(true);
    }
    return offset;
  }

  private static ByteBuffer sliceWindow(
      FileChannel channel, long fileSize, ByteBuffer window, long windowStart, long pos, int len)
      throws IOException {
    if (pos + len > fileSize) {
      return null;
    }
    if (pos >= windowStart && pos + len <= windowStart + window.limit()) {
      return window.slice((int) (pos - windowStart), len);
    }
    return readAt(channel, pos, len);
  }

  /** Read exactly {@code len} bytes at {@code pos} into a flipped buffer, or null on short read. */
  private static ByteBuffer readAt(FileChannel channel, long pos, int len) throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(len);
    long at = pos;
    int zeroProgress = 0;
    while (buf.hasRemaining()) {
      int n = channel.read(buf, at);
      if (n < 0) {
        return null;
      }
      if (n == 0) {
        if (++zeroProgress > MAX_CONSECUTIVE_ZERO_PROGRESS) {
          throw new IOException("channel made no read progress at " + at);
        }
        Thread.onSpinWait();
      } else {
        zeroProgress = 0;
      }
      at += n;
    }
    buf.flip();
    return buf;
  }
}
