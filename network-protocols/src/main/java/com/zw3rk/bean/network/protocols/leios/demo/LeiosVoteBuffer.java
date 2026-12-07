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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A byte-bounded, drop-oldest ring of recent demo-wire {@link DemoLeiosNotify.Vote}s, servable to
 * many peers at O(1) memory per subscriber (PLAN-RELAY-leios-carriage.md §2.2).
 *
 * <p>Unlike {@link LeiosRelayStore} (§1.6 of the plan), a stalled subscriber pins NOTHING: a
 * subscriber's cursor is a plain {@code long} sequence number into a fixed-capacity circular array,
 * not a reference into an append-only linked log. A cursor that falls behind the ring's retained
 * window is fast-forwarded to the oldest still-held vote (counted as {@link #laggedOut()}), and a
 * vote evicted to make room is simply overwritten in the array — nothing downstream can keep it
 * reachable.
 *
 * <p>Carries <b>votes only</b>: {@link #block} and {@link #txs} are always the empty hold, exactly
 * like an unserviced protocol (never a reply), so this layer can never be tricked into offering an
 * EB body it does not have.
 *
 * <p>Three independent enforcement mechanisms keep this on a fixed heap budget regardless of what
 * an authenticated producer or a public subscriber does (plan §3):
 *
 * <ol>
 *   <li>{@link #put} truncates an oversized ingest batch to {@link #MAX_VOTES_PER_INGEST_BATCH} and
 *       drops the oldest ring entries until the fixed-capacity array is respected;
 *   <li>{@link #notificationSource} caps concurrent subscribers at {@link #MAX_SUBSCRIBERS}; past
 *       that a fresh subscription is a legal empty hold (parks forever), never an error;
 *   <li>{@link #reclaim()} drops the whole ring on demand — the memory governor's heap actuator.
 * </ol>
 */
public final class LeiosVoteBuffer implements LeiosServable {

  /** Default heap budget for the ring (PLAN-RELAY-leios-carriage.md §3). */
  public static final long DEFAULT_MAX_BYTES = 512L * 1024;

  /** Retained-heap budget per vote, with slack over the measured ~144 B (plan §1.9). */
  public static final int VOTE_HEAP_BYTES = 160;

  /** How many votes one {@code MsgLeiosVotes} reply may carry. */
  public static final int MAX_VOTES_PER_REPLY = 64;

  /** Hard cap on concurrently-held subscriptions; past this a new one is an empty hold. */
  public static final int MAX_SUBSCRIBERS = 256;

  /**
   * Hard cap on votes admitted from one {@link #put} call, well under the 65 536 decode ceiling.
   */
  public static final int MAX_VOTES_PER_INGEST_BATCH = 512;

  private static final HexFormat HEX = HexFormat.of();

  private final long maxBytes;
  private final DemoLeiosNotify.Vote[] ring; // fixed ring slots = maxBytes / VOTE_HEAP_BYTES, >= 1
  private final Set<VoteKey> dedup = new HashSet<>();
  private final Object lock = new Object();

  // Sequence numbers: ring[(i % capacity)] holds the vote at sequence i for headIndex <= i <
  // nextIndex. The number currently held is (nextIndex - headIndex), always <= capacity.
  private long headIndex;
  private long nextIndex;

  private final AtomicLong receivedCount = new AtomicLong();
  private final AtomicLong admittedCount = new AtomicLong();
  private final AtomicLong droppedCount = new AtomicLong();
  private final AtomicLong servedCount = new AtomicLong();
  private final AtomicLong laggedOutCount = new AtomicLong();

  /**
   * Subscribers turned away past {@link #MAX_SUBSCRIBERS}.
   *
   * <p>Such a subscriber receives {@link #exhaustedSource()} — a source that parks forever and
   * never delivers a vote for the life of that connection — and the subscriber count is decremented
   * on that path, so the {@code subs=} gauge cannot show it. The starvation is invisible by
   * construction, which is precisely why it needs a counter of its own: on 2026-09-02 fra reached
   * {@code subs=63} against a cap of 64 and there would have been no signal had it crossed.
   */
  private final AtomicLong subscribersExhaustedCount = new AtomicLong();

  /**
   * Votes cut from an oversized ingest batch by {@link #MAX_VOTES_PER_INGEST_BATCH}.
   *
   * <p>This is a TAIL cut — unlike ring eviction, which drops the oldest — so it is the one local
   * mechanism whose shape matches a batch losing its end. It was silent, and therefore
   * indistinguishable from ordinary dedup inside {@code received - admitted}. Counting it lets that
   * mechanism be confirmed or ruled out from the numbers instead of argued about.
   */
  private final AtomicLong ingestTruncatedCount = new AtomicLong();

  private final AtomicInteger subscriberCount = new AtomicInteger();

  /** Hop tracing: opt-in and sampled — see {@link #put}. */
  private static final boolean HOP_TRACE = Boolean.getBoolean("cardano.bean.leios.vote.hopTrace");

  private static final long HOP_TRACE_SAMPLE =
      Math.max(1, Long.getLong("cardano.bean.leios.vote.hopTrace.sample", 20L));

  private static final AtomicLong hopTraceSeq = new AtomicLong();

  private static final System.Logger LOG = System.getLogger(LeiosVoteBuffer.class.getName());

  public LeiosVoteBuffer(long maxBytes) {
    if (maxBytes < VOTE_HEAP_BYTES) {
      throw new IllegalArgumentException(
          "maxBytes must hold at least one vote (" + VOTE_HEAP_BYTES + " bytes), got " + maxBytes);
    }
    this.maxBytes = maxBytes;
    int capacity = (int) Math.min(Integer.MAX_VALUE, maxBytes / VOTE_HEAP_BYTES);
    this.ring = new DemoLeiosNotify.Vote[Math.max(1, capacity)];
  }

  /**
   * Admit a batch from the AUTHENTICATED producer: shape-check each vote (32-byte hash, 48-byte
   * signature — the decoder already guarantees these; this re-check makes a non-wire caller safe
   * too), dedup on {@code (rbHash, voterId, signature)}, and drop-oldest to keep the ring inside
   * its fixed capacity. A batch over {@link #MAX_VOTES_PER_INGEST_BATCH} is truncated first.
   *
   * @return how many votes were newly admitted (excludes shape-invalid/duplicate/truncated ones).
   */
  public int put(List<DemoLeiosNotify.Vote> votes) {
    if (votes == null || votes.isEmpty()) {
      return 0;
    }
    receivedCount.addAndGet(votes.size());
    // HOP TIMESTAMP (opt-in, -Dcardano.bean.leios.vote.hopTrace). The vote wire record carries no
    // time of its own, so end-to-end latency can only be reconstructed by stamping the same
    // (rb, seat) pair at each hop and joining offline. Without this the latency budget from cast to
    // certifier has ZERO data points, which is why "the pull chain should diffuse in one RTT"
    // could be argued but never checked. Sampled, because at full vote volume one line per vote is
    // a lot of log for a number that only needs a distribution.
    if (HOP_TRACE && (hopTraceSeq.incrementAndGet() % HOP_TRACE_SAMPLE) == 0) {
      String line = hopTraceLine(votes);
      if (line != null) {
        LOG.log(System.Logger.Level.INFO, line);
      }
    }
    List<DemoLeiosNotify.Vote> batch = votes;
    if (votes.size() > MAX_VOTES_PER_INGEST_BATCH) {
      ingestTruncatedCount.addAndGet(votes.size() - MAX_VOTES_PER_INGEST_BATCH);
      batch = votes.subList(0, MAX_VOTES_PER_INGEST_BATCH);
    }
    int admitted = 0;
    synchronized (lock) {
      for (DemoLeiosNotify.Vote vote : batch) {
        if (!isShapeValid(vote)) {
          continue;
        }
        // R3-S3-014: probe without cloning — promote to an owning key only for a new vote.
        VoteKey key = VoteKey.probe(vote);
        if (dedup.contains(key)) {
          continue; // already held — a buggy/hostile producer cannot multiply one vote
        }
        key.ownBytes();
        dedup.add(key);
        if (nextIndex - headIndex == ring.length) {
          DemoLeiosNotify.Vote evicted = ring[(int) (headIndex % ring.length)];
          dedup.remove(VoteKey.probe(evicted));
          headIndex++;
          droppedCount.incrementAndGet();
        }
        ring[(int) (nextIndex % ring.length)] = vote;
        nextIndex++;
        admitted++;
      }
      if (admitted > 0) {
        lock.notifyAll(); // wake every parked subscriber's next()
      }
    }
    admittedCount.addAndGet(admitted);
    return admitted;
  }

  /**
   * AD113: the sampled hop-trace line for a batch, or {@code null} when its first vote is not
   * shape-valid (a null or short hash must never abort the batch that {@link #put} promises to
   * skip invalid votes of).
   */
  static String hopTraceLine(List<DemoLeiosNotify.Vote> votes) {
    DemoLeiosNotify.Vote v = votes.get(0);
    if (!isShapeValid(v)) {
      return null;
    }
    return "🔬 vote-hop admit rb="
        + HEX.formatHex(v.rbHash()).substring(0, 12)
        + " seat="
        + v.voterId()
        + " n="
        + votes.size()
        + " t="
        + System.currentTimeMillis();
  }

  private static boolean isShapeValid(DemoLeiosNotify.Vote vote) {
    return vote != null
        && vote.rbHash() != null
        && vote.rbHash().length == 32
        && vote.signature() != null
        && vote.signature().length == 48
        && vote.voterId() >= 0;
  }

  /**
   * The identity of a vote for dedup: {@code (rbHash, voterId, signature)}. Package-visible because
   * {@link LeiosVoteDedupGate} gates the SAME votes one hop earlier (at {@code putVotes}, before
   * the store fans them out) and the two surfaces must not disagree about what "the same vote" is.
   *
   * <p>PERF-BYTES-R2-03: a binary key — no per-vote hex formatting and string concatenation.
   * Equality matches the old {@code hex(rbHash) + ':' + voterId + ':' + hex(signature)} string key
   * exactly (hex and decimal encodings are injective, and neither alphabet contains {@code ':'}).
   */
  static VoteKey voteKey(DemoLeiosNotify.Vote vote) {
    return new VoteKey(vote.rbHash(), vote.voterId(), vote.signature());
  }

  /**
   * PERF-BYTES-R2-03: the binary identity of a vote for dedup. Owns defensive copies of the hash
   * and signature with a precomputed hash code, so set admission/probing hashes fixed-size arrays
   * instead of formatting and hashing variable-length hex strings.
   */
  static final class VoteKey {
    private byte[] rbHash;
    private final int voterId;
    private byte[] signature;
    private final int hashCode;

    /**
     * Promote a probe to an owning key in place: clone the borrowed arrays so the key stays valid
     * after the vote's bytes are reused or mutated. The contents are unchanged, so the precomputed
     * hash stays exact.
     */
    void ownBytes() {
      rbHash = rbHash.clone();
      signature = signature.clone();
    }

    VoteKey(byte[] rbHash, int voterId, byte[] signature) {
      this(rbHash, voterId, signature, true);
    }

    /**
     * R3-S3-014: a non-cloning probe for {@link Set#contains}/{@link Set#remove} — borrows the
     * vote's arrays and precomputes the same content hash, so a duplicate costs no allocation.
     * Never insert a probe into a set: it aliases mutable vote bytes.
     */
    static VoteKey probe(DemoLeiosNotify.Vote vote) {
      return new VoteKey(vote.rbHash(), vote.voterId(), vote.signature(), false);
    }

    private VoteKey(byte[] rbHash, int voterId, byte[] signature, boolean copy) {
      this.rbHash = copy ? rbHash.clone() : rbHash;
      this.voterId = voterId;
      this.signature = copy ? signature.clone() : signature;
      int h = voterId;
      h = 31 * h + Arrays.hashCode(this.rbHash);
      this.hashCode = 31 * h + Arrays.hashCode(this.signature);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof VoteKey other
          && voterId == other.voterId
          && Arrays.equals(rbHash, other.rbHash)
          && Arrays.equals(signature, other.signature);
    }

    @Override
    public int hashCode() {
      return hashCode;
    }
  }

  @Override
  public DemoLeiosNotifyServer.Source notificationSource() {
    if (subscriberCount.incrementAndGet() > MAX_SUBSCRIBERS) {
      subscriberCount.decrementAndGet();
      subscribersExhaustedCount.incrementAndGet(); // the only trace this peer will ever leave
      return exhaustedSource(); // a legal empty hold, not an error (A0.10)
    }
    long start;
    synchronized (lock) {
      start = headIndex; // a fresh subscriber sees everything currently retained
    }
    return new Subscription(start);
  }

  /** Past {@link #MAX_SUBSCRIBERS}: parks forever on its own private monitor. Never counted. */
  private static DemoLeiosNotifyServer.Source exhaustedSource() {
    Object park = new Object();
    return () -> {
      synchronized (park) {
        park.wait();
      }
      throw new IllegalStateException("unreachable — exhausted source never wakes");
    };
  }

  /** LeiosServable/DemoLeiosFetchServer.Store: this carrier holds no bodies — always empty. */
  @Override
  public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
    return Optional.empty();
  }

  /** LeiosServable/DemoLeiosFetchServer.Store: this carrier holds no bodies — always empty. */
  @Override
  public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
    return List.of();
  }

  /**
   * Drop everything the ring holds (the memory governor's heap actuator under pressure — plan §3).
   * A drained ring costs a few seconds of vote history and nothing else; a parked subscriber simply
   * keeps waiting for the next vote, exactly as an idle ring behaves.
   *
   * @return the number of bytes released (an accounting estimate, {@link #VOTE_HEAP_BYTES} each).
   */
  public long reclaim() {
    synchronized (lock) {
      long freed = (nextIndex - headIndex) * VOTE_HEAP_BYTES;
      java.util.Arrays.fill(ring, null); // let GC reclaim the dropped votes promptly
      dedup.clear();
      headIndex = nextIndex;
      return freed;
    }
  }

  // ---- observability (the heartbeat + tests) ----------------------------------------------------

  /** The configured byte budget. */
  public long maxBytes() {
    return maxBytes;
  }

  /** Bytes currently retained (an accounting estimate: held-votes x {@link #VOTE_HEAP_BYTES}). */
  public long bufferedBytes() {
    synchronized (lock) {
      return (nextIndex - headIndex) * VOTE_HEAP_BYTES;
    }
  }

  /**
   * Votes cut from oversized ingest batches (tests/ops). A TAIL cut, unlike ring eviction; expected
   * to stay 0 while replies are capped at {@link #MAX_VOTES_PER_REPLY}.
   */
  public long ingestTruncated() {
    return ingestTruncatedCount.get();
  }

  /**
   * Subscribers turned away past {@link #MAX_SUBSCRIBERS} (tests/ops). Any non-zero value means a
   * peer is holding a connection that will never receive a vote.
   */
  public long subscribersExhausted() {
    return subscribersExhaustedCount.get();
  }

  /** Total votes ever offered to {@link #put}, admitted or not. */
  public long received() {
    return receivedCount.get();
  }

  /** Total votes newly admitted into the ring (post shape-check + dedup + truncation). */
  public long admitted() {
    return admittedCount.get();
  }

  /** Total votes evicted to keep the ring inside its byte budget. */
  public long dropped() {
    return droppedCount.get();
  }

  /** Total votes handed to a subscriber across every {@code Votes} reply ever sent. */
  public long served() {
    return servedCount.get();
  }

  /** Total times a subscriber's cursor was snapped forward past evicted history. */
  public long laggedOut() {
    return laggedOutCount.get();
  }

  /** Currently held subscriptions (never counts an exhausted past-cap hold). */
  public int subscribers() {
    return subscriberCount.get();
  }

  /**
   * One downstream peer's cursor into the shared ring. Single-threaded by contract ({@link
   * DemoLeiosNotifyServer} calls {@link #next} and {@link #close} from its one serving thread).
   */
  private final class Subscription implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private long cursor;
    private volatile boolean closed;

    private Subscription(long cursor) {
      this.cursor = cursor;
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      synchronized (lock) {
        while (true) {
          if (closed) {
            throw new IllegalStateException("notification source used after close");
          }
          if (cursor < headIndex) {
            laggedOutCount.incrementAndGet();
            cursor = headIndex; // snap forward — never pin an evicted vote
          }
          if (cursor < nextIndex) {
            List<DemoLeiosNotify.Vote> batch = sliceFrom(cursor);
            cursor += batch.size();
            servedCount.addAndGet(batch.size());
            return new DemoLeiosNotify.Votes(batch);
          }
          lock.wait(); // released while waiting; interruptible (task #26's contract)
        }
      }
    }

    @Override
    public void close() {
      synchronized (lock) {
        if (!closed) {
          closed = true;
          subscriberCount.decrementAndGet();
          lock.notifyAll(); // release our own park promptly; harmless no-op for the rest
        }
      }
    }
  }

  /**
   * Called under {@code lock}: up to {@link #MAX_VOTES_PER_REPLY} votes starting at {@code from}.
   */
  private List<DemoLeiosNotify.Vote> sliceFrom(long from) {
    int n = (int) Math.min(nextIndex - from, MAX_VOTES_PER_REPLY);
    List<DemoLeiosNotify.Vote> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      out.add(ring[(int) ((from + i) % ring.length)]);
    }
    return out;
  }
}
