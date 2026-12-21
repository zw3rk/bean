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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.BlockSizeEstimate;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The slot-driven block-production loop — the surrounding driver for {@link BlockForge}. Given a
 * slot and the epoch context (nonce, the pool's relative stake {@code σ}, the active-slot
 * coefficient {@code f}), it decides leadership with the slot VRF and, when the pool leads, forges
 * a Conway block chained onto the current {@link ChainDb} tip and appends it. A stake pool thus
 * <em>grows</em> the chain across slots rather than producing a single one-off block; the relay
 * ({@code ChainDbChainReader}) then diffuses what lands in the ChainDB.
 *
 * <p>The KES signing key is <strong>mutable instance state</strong>: a {@code SumKES} key is
 * forward-secure, so it is <em>evolved</em> forward as slots cross KES-period boundaries and a
 * spent period can never be re-signed. This statefulness is intrinsic to the scheme, confined to
 * one {@code ForgeLoop} (never global), and guarded — {@link #forgeSlot} runs as two {@code
 * synchronized} phases around an UNsynchronized forgeable-gate consult (the 2026-08-24 DEF-6b
 * restructure): phase A decides leadership and checks the KES window; the gate — which in the
 * producer's ENFORCE mode may block up to its late-forge spin — is consulted with the monitor
 * RELEASED, so the only other synchronized entry, {@link #warmKesKey}, never stalls behind a
 * spinning gate and no future adoption-side acquisition of this monitor can deadlock against it;
 * phase C then RE-CHECKS the KES window under the re-acquired monitor and runs the key evolution,
 * the signing, and the append as one atomic step. Forward security survives every interleaving: a
 * key that advanced past the slot's period while the gate waited is refused by the re-check ({@code
 * KES_EXPIRED}), never re-signed.
 *
 * <p>The block body is assembled from the transactions passed to {@link #forgeSlot} (typically
 * {@code mempool.bodyTxs()}); an empty list yields an empty block. Byte-exact acceptance by a stock
 * node on a devnet is the M3.5 cross-check.
 */
public final class ForgeLoop {

  private static final System.Logger LOG = System.getLogger(ForgeLoop.class.getName());

  /**
   * A forged block: its position + bytes, plus the {@code vrfOutput} and {@code prevHash} a
   * producer needs to fold it into the maintained Praos nonces ({@code PraosNonces.applyBlock}) so
   * η evolves correctly across epoch boundaries — the same inputs a follower derives from the
   * header. {@code prevHash} is null at the genesis successor.
   *
   * <p>{@code bodySize} is the serialized <b>block-body</b> size in bytes — exactly the value
   * stamped into the header's {@code hbBodySize} field and the one the network sizes against the
   * {@code maxBlockBodySize} protocol parameter — so a report can express how full the block was
   * ({@code fullness = 100 · bodySize / maxBlockBodySize}). {@code txCount} is the number of
   * transactions the body carried. Both are pure telemetry (they do not affect the forged bytes).
   */
  public record Forged(
      long blockNo,
      long slot,
      byte[] hash,
      byte[] header,
      byte[] block,
      byte[] cardanoBlock,
      byte[] vrfOutput,
      byte[] prevHash,
      long bodySize,
      int txCount) {

    /**
     * Back-compat constructor retaining the historical {@code block()} byte shape. Callers that do
     * not distinguish an era block from its {@code cardanoBlock} union arm use the same bytes for
     * both; the production forge supplies both exact encodings through the canonical constructor.
     */
    public Forged(
        long blockNo,
        long slot,
        byte[] hash,
        byte[] header,
        byte[] block,
        byte[] vrfOutput,
        byte[] prevHash,
        long bodySize,
        int txCount) {
      this(blockNo, slot, hash, header, block, block, vrfOutput, prevHash, bodySize, txCount);
    }

    /**
     * Back-compat constructor without the body-size / tx-count telemetry (defaults to {@code 0}) —
     * kept so existing callers/tests that never needed the fullness telemetry compile unchanged.
     * Production forges via the full canonical constructor with the real body size + tx count.
     */
    public Forged(
        long blockNo,
        long slot,
        byte[] hash,
        byte[] header,
        byte[] block,
        byte[] vrfOutput,
        byte[] prevHash) {
      this(blockNo, slot, hash, header, block, block, vrfOutput, prevHash, 0L, 0);
    }
  }

  /**
   * Per-stage nanos of the most recent {@link #forgeSlot} that produced a block — a telemetry
   * side-channel: the producer (which doesn't call forgeSlot directly, only via BlockProducer)
   * reads it right after {@code produce()} to attribute the forge time. Per-pool ForgeLoop with one
   * sequential caller, so the last value matches the just-returned block.
   *
   * <p><b>WP3b split.</b> The single broad {@code kes} bucket (measured {@code tSign - tVrf}) is
   * split into its seven constituent post-VRF, pre-encode sub-stages so the forge PDF can attribute
   * where a slow forge actually goes (KES evolution vs tip read vs body build vs the real signing).
   * {@link #kesNanos()} is retained as a <b>back-compatibility aggregate</b> — exactly the sum of
   * the seven sub-buckets ({@code == tSign - tVrf}) — so the existing {@code
   * forge-metrics-<net>.csv} {@code kes_ms} column keeps its historical meaning while the new
   * {@code forge-stage-detail-<net>.csv} carries the split. {@code vrfNanos}, {@code encNanos} and
   * {@code appendNanos} are unchanged.
   */
  public record StageTiming(
      long vrfNanos,
      long kesEvolveNanos,
      long forgeGateNanos,
      long tipReadNanos,
      long bodyBuildNanos,
      long bodyHashOrCertNanos,
      long headerBodyNanos,
      long kesSignNanos,
      long encNanos,
      long appendNanos,
      long appendBacklogNanos,
      long appendMonitorNanos,
      long appendLockedNanos,
      long appendCommitNanos,
      long appendGcNanos) {

    /**
     * The pre-append-split form (the append total only): the five append components are 0. The
     * components are a diagnostic split of {@code appendNanos}: backlog valve, ChainDb monitor
     * wait, locked append, EB-announcement commit, and JVM GC collection time accrued across the
     * whole append (an overlapping measure, not a part of the sum).
     */
    public StageTiming(
        long vrfNanos,
        long kesEvolveNanos,
        long forgeGateNanos,
        long tipReadNanos,
        long bodyBuildNanos,
        long bodyHashOrCertNanos,
        long headerBodyNanos,
        long kesSignNanos,
        long encNanos,
        long appendNanos) {
      this(
          vrfNanos,
          kesEvolveNanos,
          forgeGateNanos,
          tipReadNanos,
          bodyBuildNanos,
          bodyHashOrCertNanos,
          headerBodyNanos,
          kesSignNanos,
          encNanos,
          appendNanos,
          0,
          0,
          0,
          0,
          0);
    }

    /**
     * Back-compat aggregate: the broad pre-sign/body+KES bucket the old CSV called {@code kes_ms} —
     * the sum of the seven post-VRF, pre-encode sub-stages, byte-for-byte the old {@code tSign -
     * tVrf}. Keep computing the historical column from this so old plots keep rendering.
     */
    public long kesNanos() {
      return kesEvolveNanos
          + forgeGateNanos
          + tipReadNanos
          + bodyBuildNanos
          + bodyHashOrCertNanos
          + headerBodyNanos
          + kesSignNanos;
    }

    /**
     * The pre-split {@code (vrf, kes, enc, append)} form, keeping the whole KES/pre-sign work in
     * one bucket. Used by the initial value and by unit tests that only assert the old four-way
     * split; {@link #kesNanos()} then returns {@code kesNanos} exactly (the other six sub-buckets
     * are 0).
     */
    public StageTiming(long vrfNanos, long kesNanos, long encNanos, long appendNanos) {
      this(vrfNanos, 0, 0, 0, 0, 0, 0, kesNanos, encNanos, appendNanos);
    }
  }

  /** Normalized outcome of the most recent leadership/forge decision for this loop. */
  public enum OutcomeReason {
    NOT_LED,
    FORGED,
    KES_EXPIRED,
    FORGE_VETO,
    TIP_MOVED,
    BLOCK_TOO_LARGE,
    /**
     * Led, but the protocol major to stamp names no era bean forges (none, or a pre-Conway one), so
     * nothing was signed (A-ERA-FORGE).
     */
    ERA_NOT_FORGEABLE,
    /** Led, but a block for this (pool, slot) was already appended: the I2 latch refused. */
    ALREADY_APPENDED
  }

  /** The last slot decision, exposed so node-app can write a led-slot denominator row. */
  public record ForgeDecision(long slot, OutcomeReason reason) {}

  private volatile StageTiming lastStageTiming = new StageTiming(0, 0, 0, 0);

  /**
   * I2 latch: the slot of the last block this loop appended (one loop per pool, so the key is
   * (pool, slot)). Checked before every append attempt; a later slot supersedes it.
   */
  private volatile long appendedSlot = Long.MIN_VALUE;

  private volatile ForgeDecision lastDecision = new ForgeDecision(-1, OutcomeReason.NOT_LED);
  private volatile java.util.function.LongSupplier maxBlockBodySize = () -> 0;
  private volatile IntSupplier protocolMajorForForge;

  /**
   * The LEDGER's enacted protocol major (governance-driven, never the stamp or an operator
   * override); 0 or less = unknown. A scheduled birth era is a floor: a ledger that has hard-forked
   * past it (HardForkInitiation) moves the forged era with it, as upstream's HFC transition does.
   */
  private volatile IntSupplier ledgerMajorForEra = () -> 0;

  /**
   * The schedule's birth era, when a fork schedule is configured ({@code Optional.empty()}
   * otherwise). Read per forge, not captured at construction.
   */
  private volatile java.util.function.Supplier<java.util.Optional<Era>> birthEra =
      java.util.Optional::empty;

  /** Per-stage timing of the most recent forge. */
  public StageTiming lastStageTiming() {
    return lastStageTiming;
  }

  /**
   * The classification of the leader-VRF cache outcome on the announce path — a cheap telemetry
   * enum, never a correctness input (the forged cert is byte-identical whatever this says). {@code
   * HIT} = the precomputed leadership-schedule cert was reused; the miss reasons say <em>why</em>
   * the forge fell back to a fresh VRF prove, which is exactly the preprod diagnostic the RCA
   * needs. {@code UNKNOWN} is the residue a plain (non-schedule) cache or an out-of-range probe
   * cannot classify.
   */
  public enum VrfCacheStatus {
    HIT,
    NO_SCHEDULE,
    ETA_MISMATCH,
    KEY_MISMATCH,
    NO_CERT_FOR_SLOT,
    CACHE_DISABLED,
    UNKNOWN
  }

  // The leader-VRF cache status of the most recent FORGED block — the twin side-channel to
  // lastStageTiming, read by the producer after produce() to attribute vrf_cache_status. Set only
  // on
  // the success path (paired with lastStageTiming), so it always describes the just-returned block.
  private volatile VrfCacheStatus lastVrfCacheStatus = VrfCacheStatus.UNKNOWN;

  /** The {@link VrfCacheStatus} of the most recent forge (telemetry side-channel). */
  public VrfCacheStatus lastVrfCacheStatus() {
    return lastVrfCacheStatus;
  }

  /** The most recent forge decision and its normalized reason. */
  public ForgeDecision lastDecision() {
    return lastDecision;
  }

  private final ChainDb chainDb;
  private final Vrf.KeyPair vrf;
  private final byte[]
      issuerColdVkey; // the header's issuer_vkey; also the opcert's authorizing key
  private final OperationalCert opcert;
  private final long slotsPerKesPeriod;
  private final int maxKesEvolutions;
  private final int protocolMajor;
  private final int protocolMinor;

  // Forward-secure KES state — this IS the per-period evolved-key cache (task #179 / KE-1). The
  // key currently signs at internal period `kesKeyPeriod`, where internal period 0 corresponds to
  // the absolute opcert.kesPeriod(). `kesKey` is the LAST-EVOLVED key held AT that period, not a
  // pristine base key: {@link #evolveTo} advances it forward in place and {@link #kesKeyPeriod}
  // tracks where it stands. So a forge whose slot maps to the already-cached period signs with the
  // cached key and does ZERO Sum6Kes.update steps (kes_evolve → ~0); a forge in a later period
  // evolves FORWARD from the cached key by exactly the delta (never re-derived from a base seed —
  // that would be period-many hash-chain steps, the ~30 ms startup catch-up #73 pre-pays off the
  // forge path). Evolution is monotonic and forward-secure: a spent period's material is zeroized
  // by Sum6Kes.update, so an earlier period can never be re-signed.
  private volatile Sum6Kes.SignKey kesKey;
  private volatile int kesKeyPeriod;

  // Total number of Sum6Kes.update (forward evolution) steps this loop has ever performed, across
  // both the forge path ({@link #forgeSlot} → {@link #evolveTo}) and the off-path warm ({@link
  // #warmKesKey}). Pure telemetry / test observability: it makes the "no from-base re-evolution"
  // property of the cache DETERMINISTICALLY checkable — two forges in the same KES period leave it
  // unchanged (0 steps), and a forge one period later increments it by exactly one. It equals the
  // cached relative period `kesKeyPeriod` in steady state (each period is reached by one step from
  // its predecessor). Never a correctness input; the forged bytes are identical whatever it reads.
  private volatile long kesEvolutions;

  // #137/#133: the leader-only forgeable gate — set once at producer wiring (default: forge on the
  // read tip). After leadership + the KES check, forgeSlot reads the chain tip ONCE and hands it to
  // this gate, which decides forge/skip and returns the tip to BUILD on: normally the tip we read;
  // the producer's ENFORCE event-driven late-spin may wait for the follow to deliver a fresher tip
  // and return that instead (#133 — sharing that one read across the gate + the build removes the
  // per-forge redundant tip reads). Kept HERE because forgeSlot is the only point that knows bean
  // leads this slot; a plain functional type, so consensus takes no upward dependency on the
  // node-app spinner. See event-driven-forge-veto.md.
  private volatile ForgeableGate forgeableGate = ForgeableGate.ALWAYS;

  /** Max re-forges of a led slot whose build lost the append race to a newer tip. */
  static final int MAX_TIP_MOVED_RETRIES = 2;

  /** Whether a refused TIP_MOVED retry keeps its own outcome label instead of TIP_MOVED. */
  private static boolean retryRefusalKeepsLabel(OutcomeReason reason) {
    return reason == OutcomeReason.KES_EXPIRED
        || reason == OutcomeReason.ERA_NOT_FORGEABLE
        || reason == OutcomeReason.BLOCK_TOO_LARGE;
  }

  // True while the wall clock is still inside the given slot. Gates the TIP_MOVED re-forge: a block
  // on the new tip is only worth building if its slot has not ended. Default: never (no retry), so
  // an unwired loop keeps the single-attempt behaviour.
  private volatile java.util.function.LongPredicate slotStillOpen = s -> false;

  // Nanoseconds left in the given slot (<= 0 once it ended). A retry needs at least one build's
  // worth, so it never overruns into the next slot on a shared producer thread. Default: unbounded
  // (slotStillOpen alone gates).
  private volatile java.util.function.LongUnaryOperator slotRemainingNanos = s -> Long.MAX_VALUE;

  // Receives the duration of every build+append attempt (nanoseconds), so a leader-only gate that
  // reserves time for a build (the pending-block wait) can size it from what builds really take.
  private volatile java.util.function.LongConsumer buildNanosSink = n -> {};

  // The chain-level "may we forge at all" check the producer runs once per slot before produce();
  // re-asked on the new tip before each retry. Default: always yes.
  private volatile BooleanSupplier retryRecheck = () -> true;

  // #141 (P0.3 announce-first): the fire-and-forget sink for the post-append forge log. Default
  // DIRECT ⇒ the log is written inline on the calling thread (un-wired: tests, sole-producer path),
  // so behaviour is unchanged. The producer installs a shared AsyncForgeTelemetry drain so the
  // stdout write leaves the block-producer thread — the append→announce path then carries only the
  // ChainDB append + notifyAll, never a synchronized PrintStream write. See
  // lode/plan/forge-adoption-diffusion-improvement-plan.md §P0.3.
  private volatile ForgeTelemetrySink telemetrySink = ForgeTelemetrySink.DIRECT;

  // #169 (Lat-1) opportunistic announce: an optional lock-free fast-path buffer the ChainSync
  // responders consult FIRST. The instant a forged block is confirmed on-chain (addBlock linked it
  // to our tip), forgeSlot publishes its header + block bytes here, so a peer parked at our tip
  // rolls the header forward reading the volatile buffer — without waiting on the ChainDB
  // notifyAll → serving-thread wakeup to queue behind the settler/backpressure herd on the ChainDB
  // monitor. Default null ⇒ no publish (the sole-producer / test path is byte-for-byte unchanged).
  // Set once at wiring. Purely a diffusion accelerator — the forged bytes are identical whatever
  // this is. See lode/plan/opportunistic-announce-169.md.
  private volatile PendingHeaderBuffer announceBuffer;

  // #172 (SW-2) trusted block PUSH: an optional sink the same confirmed-on-chain forge publishes
  // to,
  // alongside the #169 announce buffer, so the producer can PUSH the block's ns8Header +
  // cardanoBlock
  // bytes down its authenticated relay duplex (RelayBlockPushClient) the instant it forges —
  // cutting
  // the producer→relay first hop from a RollForward-announce + BlockFetch pull to ~one-way. Default
  // NONE (no-op) ⇒ the forge path is byte-for-byte unchanged when the SW-2 flag is off / no push is
  // wired. A plain functional type so consensus takes no upward dependency on the node's relay push
  // feed. See lode/plan/relay-swarm-bidirectional-rework.md §3.3.
  private volatile BlockPushSink blockPushSink = BlockPushSink.NONE;

  /**
   * Locli forge clock. Default {@link ForgeTrace#NONE}. The node installs one listener; a trace-off
   * installer does not build a payload. Never a correctness input to the forged bytes.
   */
  private volatile ForgeTrace forgeTrace = ForgeTrace.NONE;

  /**
   * Live mempool sync-point source for the snapshot trace. Default empty (no trace). Set once at
   * wiring; read once per forge attempt before the ticked trace, so an unknown point skips both
   * lines for the attempt.
   */
  private volatile java.util.function.Supplier<Optional<ForgeTrace.MempoolSyncPoint>>
      mempoolSyncPoint = Optional::empty;

  /**
   * #133: the leader-only forgeable gate. {@link #forgeSlot} reads the chain tip <b>once</b> — in
   * its unsynchronized bridge between the leadership/KES phase and the signing phase, so a gate
   * that blocks (the producer's ENFORCE late-spin) never holds the ForgeLoop monitor — and hands it
   * here; the gate decides whether to forge and on WHICH tip to build. The default forges on the
   * passed tip. The producer's ENFORCE late-spin may instead wait for a fresher adopted tip and
   * return that, so the block is built on the freshest parent without a second {@code
   * chainDb.tip()} read on the forge path (a tip that moves after the verdict is caught by the
   * append's linkage check — {@code TIP_MOVED}). Never a correctness input to leadership (that is
   * already decided) — only fork-choice liveness. See event-driven-forge-veto.md.
   */
  @FunctionalInterface
  public interface ForgeableGate {
    /** Decide, given the led {@code slot} and the tip forgeSlot read once, forge/skip + the tip. */
    Verdict decide(long slot, Optional<StoredBlock> tip);

    /** The default: always forgeable, build on the tip forgeSlot read (no producer wiring). */
    ForgeableGate ALWAYS = (slot, tip) -> Verdict.forgeOn(tip);
  }

  /**
   * A forgeable-gate decision: forge on {@code tip}, or SKIP the slot (a born-orphan veto). {@code
   * tip} is the tip forgeSlot read (or a fresher one the enforce late-spin waited for) and is
   * ignored when {@code forge} is false.
   */
  public record Verdict(boolean forge, Optional<StoredBlock> tip, boolean emptyBody) {
    private static final Verdict SKIP = new Verdict(false, Optional.empty(), false);

    /** Skip this slot rather than forge a born-orphan (the tip stays the read one, unused). */
    public static Verdict skip() {
      return SKIP;
    }

    /** Forge on {@code tip} — the tip forgeSlot read, or a fresher one the gate waited for. */
    public static Verdict forgeOn(Optional<StoredBlock> tip) {
      return new Verdict(true, tip, false);
    }

    /**
     * Forge on {@code tip} with an EMPTY body — the block is taken, the transactions are not.
     *
     * <p>For when the mempool cannot safely supply a body but the CHAIN is settled: a body drawn
     * from state that predates the selected tip forges an invalid block (#204), yet an empty body
     * is valid against any tip. Skipping in that situation forfeits a won slot to keep transactions
     * that were never going to make it into this block anyway.
     */
    public static Verdict forgeEmptyOn(Optional<StoredBlock> tip) {
      return new Verdict(true, tip, true);
    }
  }

  /**
   * An optional cache of the slot's leader {@link BlockForge.VrfCert}, consulted by {@link
   * #forgeSlot} <em>before</em> it would recompute the (native, ~0.7 ms) VRF prove. It must return
   * the precomputed cert <b>only</b> when that cert is byte-identical to a fresh {@code
   * evaluateVrf(slot, epochNonce, vrfSecretKey)} — i.e. it was proved for this exact slot, epoch
   * nonce and VRF key — and {@link java.util.Optional#empty()} otherwise, so the forge recomputes
   * (the pre-cache behaviour). The forged header is byte-identical either way; the cache is a pure
   * optimization, never a correctness input.
   *
   * <p>The producer installs the #75 leadership schedule's already-proved cert here: the schedule
   * proved this exact VRF once when it decided the slot's leadership, so re-proving it in the forge
   * is pure waste on the announce-critical path (the {@code vrf} stage of {@link StageTiming}). The
   * schedule and the forge share η/slot/key, so the cached cert equals a fresh prove by
   * construction — the schedule-side guards (covers-slot, η match, VRF-key match) make any mismatch
   * a miss, never a wrong cert.
   */
  @FunctionalInterface
  public interface LeaderVrfCache {
    /**
     * The precomputed cert for exactly this (slot, epochNonce, vrfSecretKey), or empty to prove.
     */
    java.util.Optional<BlockForge.VrfCert> lookup(
        long slot, byte[] epochNonce, byte[] vrfSecretKey);

    /**
     * A <b>telemetry-only</b> classification of why {@link #lookup} would hit or miss for the same
     * (slot, epochNonce, vrfSecretKey) — the parallel diagnostic path WP2 asks for. It must be
     * cheap (no VRF prove, no build) because it may run on the forge path, and it never affects the
     * forged bytes. The forge consults it <em>only on a miss</em> (a hit is classified directly as
     * {@link VrfCacheStatus#HIT} without a second call), so the schedule-hit steady state pays
     * nothing extra. The default is {@link VrfCacheStatus#UNKNOWN}: a plain cache cannot say why.
     */
    default VrfCacheStatus status(long slot, byte[] epochNonce, byte[] vrfSecretKey) {
      return VrfCacheStatus.UNKNOWN;
    }

    /**
     * ZD15: whether the cache's cert was decided as a leader under exactly this {@code sigma}. A
     * HIT skips {@code isLeader} on the strength of the schedule's verdict, which holds only for
     * the σ the schedule swept with; when this returns {@code false} the forge re-runs {@code
     * isLeader} on the (byte-identical) cached cert under its own σ. The default is {@code true} (a
     * cache that cannot say keeps the historic skip).
     */
    default boolean sigmaAgrees(long slot, Ratio sigma) {
      return true;
    }

    /** The default: nothing cached — every slot recomputes (the pre-cache behaviour). */
    LeaderVrfCache NONE =
        new LeaderVrfCache() {
          @Override
          public java.util.Optional<BlockForge.VrfCert> lookup(
              long slot, byte[] epochNonce, byte[] vrfSecretKey) {
            return java.util.Optional.empty();
          }

          @Override
          public VrfCacheStatus status(long slot, byte[] epochNonce, byte[] vrfSecretKey) {
            return VrfCacheStatus.CACHE_DISABLED;
          }
        };
  }

  // The leader-VRF cert cache (default NONE ⇒ always recompute). Installed once at producer wiring
  // (the multi-pool schedule-driven node); on a cache hit forgeSlot reuses the schedule's already-
  // proved cert instead of re-proving the identical VRF, on any miss it falls back to a fresh
  // evaluateVrf — byte-identical. Confined to one ForgeLoop, never global. See setLeaderVrfCache.
  private volatile LeaderVrfCache leaderVrfCache = LeaderVrfCache.NONE;

  // Per-slot forge-decision logging (diagnostics) — gated, default off. With
  // -Dbean.forge.log.decisions=true, forgeSlot logs the leadership verdict (σ + leader fraction +
  // led?) on EVERY slot — verbose, for chasing a producer that never forges (σ ≤ 0 ⇒ isLeader
  // short-circuits false, the preprod no-forge suspect) or whose live σ disagrees with the
  // leadership schedule. The LED-but-skipped reasons (KES / forgeable-gate / tip-moved) and the
  // tip-gap on a forged slot are logged unconditionally — they fire only on led slots (rare), and
  // the tip-gap surfaces forge-on-stale-tip orphans (a large gap ⇒ we forged on a stale tip).
  //
  // #164: this is an INSTANCE field (default from the system property), not a static constant, so a
  // single loop — e.g. the never-forging preprod producer under investigation — can flip it on
  // independently, and tests can drive the routing. When on, forgeSlot emits the 🎲 verdict via the
  // async telemetry drain AFTER tVrf is sampled (see forgeSlot), so the verbose sigmaStr/
  // leaderFraction formatting + synchronized printf never inflate the measured vrf stage (the
  // observer effect that made preprod/preview vrf_ms read ~0.4–2.7 ms) nor sit on the announce
  // path.
  private static final boolean LOG_DECISIONS_DEFAULT =
      Boolean.getBoolean("bean.forge.log.decisions");
  private volatile boolean logDecisions = LOG_DECISIONS_DEFAULT;

  /** Short pool-id label (Blake2b-224(issuerColdVkey) hex prefix) for the forge-decision logs. */
  private final String poolLabel;

  // M9 T2.6 (Leios): the Leios certificate to embed in the next forged Dijkstra ranking block, if
  // any. Given the slot being forged, this supplies the encoded leios_certificate bytes for body
  // segment 4 when a quorum certificate is ready AND still within its inclusion deadline; empty ⇒
  // the segment is CBOR null (0xf6), the pre-Leios behaviour. Set once at producer wiring (default
  // always-empty); a LongFunction so consensus takes no upward dependency on the node's aggregator.
  // The producer recomputes/clears it each slot (deadline-gated), so ForgeLoop just splices what it
  // gets. The certified_eb header bit is tracked producer-side (LeiosRbFields); on-wire header
  // placement is M9.1-gated, so for now the cert rides body segment 4 and the body-hash binds it.
  private volatile java.util.function.LongFunction<Optional<byte[]>> leiosCertForSlot =
      slot -> Optional.empty();

  /**
   * Peras Wave P5: the Peras certificate segment to embed in the next forged Dijkstra block's
   * third body field ({@code peras_certificate}), if any. Given the slot being forged, supplies
   * the segment bytes (the {@link com.zw3rk.bean.consensus.peras.PerasCert} CBOR as a byte
   * string, the ledger slot form) when {@code
   * PerasCertInclusion} says this forge enters/continues cooldown (steady state supplies empty
   * ⇒ the canonical CBOR-null segment, byte-identical to today). Set once at producer wiring
   * behind {@code --peras}; default always-empty, so with Peras off the forged bytes are exactly
   * as before. The producer reserves the encoded length in the pack budget ({@code
   * ProducerWiring.extraBodyBytesForForge}) before packing, so a block carrying both a Leios cert
   * and a Peras cert never exceeds {@code maxBlockBodySize}.
   */
  private volatile java.util.function.LongFunction<Optional<byte[]>> perasCertForSlot =
      slot -> Optional.empty();

  /**
   * Leios respin (prototype-2026w27) — the <b>one-shot certify</b> decision consulted on every v2
   * (12-field-header) Dijkstra forge. Only the direct child of the announcing RB can certify: the
   * forge hands over the parent (the block being extended — its hash and slot) and the slot being
   * forged; the decision returns the encoded {@code leios_certificate = [signers_bitfield, 48B
   * aggregate]} bytes iff the respin rule holds — the parent carries an EB announcement, {@code
   * slot − parentSlot > minCertificationGap (10)}, the EB closure is held, and the 3/4-weight cert
   * is assembled. When present, the forge embeds the cert as body element 3, sets header field 10
   * {@code leios_certified = true}, and forges an <b>EMPTY</b> tx list; when empty, the cert slot
   * is nil and the block carries mempool txs as usual. A plain functional type so consensus takes
   * no upward dependency on the node's vote tally. See lode/research/leios/respin-wire-2026-07.md
   * §"The certify rule".
   */
  @FunctionalInterface
  public interface LeiosCertifySource {
    /** The encoded respin cert to embed when extending {@code parentHash}, or empty. */
    Optional<byte[]> certFor(long slot, byte[] parentHash, long parentSlot);

    /** The default: never certify (cert slot = nil; the plain-RB forge). */
    LeiosCertifySource NONE = (slot, parentHash, parentSlot) -> Optional.empty();

    /**
     * When {@link #certFor} returned empty, whether to decline the slot instead of publishing a
     * plain RB. The default forges the plain RB, which is what every existing source does.
     *
     * <p>The producer source returns true only for the direct child of an announcer whose closure
     * is already held when no certificate will be embedded. Publishing that plain RB ends the EB:
     * only this child can certify it. A parent that did not announce, a missing closure, and a
     * ready certificate all stay on the forge path. The producer source is opt-in ({@code
     * -Dcardano.bean.leios.forge.declinePlainRb}, default off, as upstream).
     */
    default boolean declinePlainRb(long slot, byte[] parentHash, long parentSlot) {
      // The short-circuit keeps a null parent from being touched; the names are the decision's
      // inputs, and the constant false is the pre-veto forge.
      return false && slot == parentSlot && parentHash.length == 0;
    }
  }

  // The respin certify decision (v2 path only). Default NONE ⇒ never certify. Set once at
  // producer wiring (LeiosProducerService.certifyFor); never per slot.
  private volatile LeiosCertifySource leiosCertifySource = LeiosCertifySource.NONE;

  /**
   * Leios-testnet respin — the <b>EB announcement</b> source consulted on every v2
   * (12-field-header) Dijkstra forge. Consulted AFTER the body snapshot.
   *
   * <p>A non-certifying RB asks {@link #announcementFor}: the RB carries a full normal tx body
   * (rbCap) and the EB carries only the mempool OVERFLOW beyond it (NodeKernel.hs:885-931 at the
   * pin). The provider forges the EB from that overflow (persisting it into the local store BEFORE
   * this header diffuses) and returns the raw CBOR {@code leios_announcement =
   * [announced_eb(hash32), announced_eb_size(uint32)]} to embed as header field 11, or empty when
   * there is no overflow (no EB ⇒ nil announcement — the upstream mkAndStoreEb rule).
   *
   * <p>A certifying RB asks {@link #announcementForCertifying}: its body carries the certificate
   * and no transactions, and it may still announce a fresh EB, taken from the mempool rebased onto
   * the certified EB's closure (ouroboros-consensus leios-prototype eb760ad93, NodeKernel/Forge.hs
   * partitionMempool:794-836, Shelley/Ledger/Forge.hs:95-97). The w28 prototype's cert XOR announce
   * shortcut is retired upstream; the testnet's Haskell producers announce in every certifying RB.
   *
   * <p>A plain functional type so consensus takes no upward dependency on the node's EB producer.
   */
  @FunctionalInterface
  public interface LeiosAnnounceSource {
    /** The encoded announcement for the RB being forged at {@code slot}, or empty (nil). */
    Optional<byte[]> announcementFor(long slot);

    /**
     * The encoded announcement for a CERTIFYING RB forged at {@code slot} on {@code parentHash}
     * (the announcing RB whose EB it certifies), or empty (nil). The default announces nothing.
     */
    default Optional<byte[]> announcementForCertifying(long slot, byte[] parentHash) {
      return Optional.empty();
    }

    /** The default: never announce (announcement = nil; the plain-RB forge). */
    LeiosAnnounceSource NONE = slot -> Optional.empty();

    /**
     * Build a transactional source whose announcement owns an explicit reserve/commit/abort
     * lifecycle. The ordinary functional form remains available for byte-only fixtures and
     * synthetic sources that reserve no ledger transactions. A certifying RB announces nothing.
     */
    static LeiosAnnounceSource transactional(
        java.util.function.LongFunction<Optional<LeiosAnnouncement>> source) {
      return transactional(source, (slot, parentHash) -> Optional.empty());
    }

    /** As above, with {@code certifying} for a certifying RB (see the interface doc). */
    static LeiosAnnounceSource transactional(
        java.util.function.LongFunction<Optional<LeiosAnnouncement>> source,
        CertifyingAnnouncement certifying) {
      java.util.Objects.requireNonNull(certifying, "certifying");
      return new TransactionalLeiosAnnounceSource() {
        @Override
        public Optional<LeiosAnnouncement> reserveFor(long slot) {
          return source.apply(slot);
        }

        @Override
        public Optional<LeiosAnnouncement> reserveForCertifying(long slot, byte[] parentHash) {
          return certifying.reserve(slot, parentHash);
        }
      };
    }
  }

  /** The certifying-RB reservation of a transactional {@link LeiosAnnounceSource}. */
  @FunctionalInterface
  public interface CertifyingAnnouncement {
    Optional<LeiosAnnouncement> reserve(long slot, byte[] parentHash);
  }

  /** Internal extension used by the live ledger-bearing announcement source. */
  private interface TransactionalLeiosAnnounceSource extends LeiosAnnounceSource {
    Optional<LeiosAnnouncement> reserveFor(long slot);

    Optional<LeiosAnnouncement> reserveForCertifying(long slot, byte[] parentHash);

    @Override
    default Optional<byte[]> announcementFor(long slot) {
      return reserveFor(slot).map(LeiosAnnouncement::encoded);
    }

    @Override
    default Optional<byte[]> announcementForCertifying(long slot, byte[] parentHash) {
      return reserveForCertifying(slot, parentHash).map(LeiosAnnouncement::encoded);
    }
  }

  /**
   * A non-destructive announcement reservation. {@link #commit()} records that the announcing RB
   * appended; {@link #abort()} releases its transactions after every pre-append failure. Both are
   * idempotent, and abort cannot undo a committed reservation.
   */
  public static final class LeiosAnnouncement {
    private final byte[] encoded;
    private final Runnable onCommit;
    private final Runnable onAbort;
    private final java.util.concurrent.atomic.AtomicInteger state =
        new java.util.concurrent.atomic.AtomicInteger();

    public LeiosAnnouncement(byte[] encoded, Runnable onCommit, Runnable onAbort) {
      this.encoded = encoded.clone();
      this.onCommit = java.util.Objects.requireNonNull(onCommit, "onCommit");
      this.onAbort = java.util.Objects.requireNonNull(onAbort, "onAbort");
    }

    public byte[] encoded() {
      return encoded.clone();
    }

    private void commit() {
      if (state.compareAndSet(0, 1)) {
        onCommit.run();
      }
    }

    private void abort() {
      if (state.compareAndSet(0, 2)) {
        onAbort.run();
      }
    }
  }

  // The respin announce decision (v2 path only). Default NONE ⇒ nil announcement.
  private volatile LeiosAnnounceSource leiosAnnounceSource = LeiosAnnounceSource.NONE;

  // #167 (LX1) / #168 (LX2): how the Dijkstra (arm-8) forge chooses between the 10-field and
  // 12-field Leios header_body (protocol_version + leios_certified + leios_announcement). The two
  // extra fields are part of the KES-signed bytes, so a 12-field forge is REJECTED by a still-10-
  // field network and vice-versa. See cardano-ledger #5889 + ouroboros-consensus #2102.
  //
  //   AUTO (default) — follow leiosHeaderAutoVerdict (the network-format detector fed by the
  // headers
  //                    bean adopts into its canonical chain). Safe: the verdict is false (10-field)
  //                    until the network has definitively moved to 12-field, so a fresh producer
  //                    forges the current 10-field header, byte-identical to today's live forge.
  //   V1 / V2        — force 10-field / 12-field, ignoring the detector (a deliberate
  // pin/override).
  //
  // Only consulted on the Dijkstra forge path; Conway forges are never 12-field either way.
  private volatile LeiosHeaderMode leiosHeaderMode = LeiosHeaderMode.AUTO;

  // The AUTO-mode verdict source: true ⇒ forge the 12-field header. Default () -> false is the
  // deploy-safe 10-field verdict (a producer with no detector wired never auto-switches). Wired at
  // producer setup to the shared LeiosHeaderFormatDetector::shouldForgeV2.
  private volatile BooleanSupplier leiosHeaderAutoVerdict = () -> false;

  /**
   * @param initialKesKey the hot KES key at its first period (internal period 0, i.e. absolute
   *     {@code opcert.kesPeriod()}), as freshly generated for {@code opcert}.
   */
  public ForgeLoop(
      ChainDb chainDb,
      Vrf.KeyPair vrf,
      byte[] issuerColdVkey,
      OperationalCert opcert,
      Sum6Kes.SignKey initialKesKey,
      long slotsPerKesPeriod,
      int protocolMajor,
      int protocolMinor) {
    // No genesis maxKESEvolutions given: fall back to the KES scheme's structural capacity. Prefer
    // the constructor that takes maxKesEvolutions so the forge stops at the genesis bound (CONS-7).
    this(
        chainDb,
        vrf,
        issuerColdVkey,
        opcert,
        initialKesKey,
        slotsPerKesPeriod,
        Sum6Kes.PERIODS,
        protocolMajor,
        protocolMinor);
  }

  /**
   * As above, with the genesis {@code maxKESEvolutions} (62 on Cardano mainnet/preview/preprod) —
   * the opcert evolution window the network enforces, which is independent of and ≤ the KES
   * scheme's structural {@code Sum6Kes.PERIODS} (64). Forging at relative KES period ≥ this bound
   * produces a block the network rejects as {@code KESAfterEndOCERT} (CONS-7), so the loop must
   * stop here.
   */
  public ForgeLoop(
      ChainDb chainDb,
      Vrf.KeyPair vrf,
      byte[] issuerColdVkey,
      OperationalCert opcert,
      Sum6Kes.SignKey initialKesKey,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      int protocolMajor,
      int protocolMinor) {
    this.chainDb = chainDb;
    this.vrf = vrf;
    this.issuerColdVkey = issuerColdVkey;
    this.opcert = opcert;
    this.slotsPerKesPeriod = slotsPerKesPeriod;
    this.maxKesEvolutions = Math.min(maxKesEvolutions, Sum6Kes.PERIODS);
    this.protocolMajor = protocolMajor;
    this.protocolMajorForForge = () -> protocolMajor;
    this.protocolMinor = protocolMinor;
    this.kesKey = initialKesKey;
    this.kesKeyPeriod = 0;
    this.poolLabel = poolLabel(issuerColdVkey);
  }

  /**
   * The pool-id label used in forge-decision logs: the first 8 hex of Blake2b-224(issuerColdVkey).
   */
  public static String poolLabel(byte[] issuerColdVkey) {
    return HexFormat.of().formatHex(Blake2b.hash224(issuerColdVkey)).substring(0, 8);
  }

  /** The ChainDB this loop forges onto. */
  public ChainDb chainDb() {
    return chainDb;
  }

  /** Forge an empty block (no transactions) for {@code slot}. */
  public Optional<Forged> forgeSlot(
      long slot, byte[] epochNonce, Ratio sigma, Ratio activeSlotCoeff) {
    return forgeSlot(slot, epochNonce, sigma, activeSlotCoeff, List.of());
  }

  /**
   * #137/#133: install the leader-only {@link ForgeableGate} (default: forge on the read tip). It
   * is consulted inside {@link #forgeSlot} <em>after</em> the leadership + KES checks — with the
   * ForgeLoop monitor released, so a blocking gate never stalls {@link #warmKesKey} or any other
   * synchronized entry — is handed the single tip read, and returns the tip to build on, so a gate
   * that blocks (the producer's event-driven late-spin) waits for a fresh tip and the forge builds
   * on the one it returns. {@code null} restores the default. Set once at wiring; never per slot.
   * See event-driven-forge-veto.md.
   */
  public void setForgeableGate(ForgeableGate gate) {
    this.forgeableGate = gate == null ? ForgeableGate.ALWAYS : gate;
  }

  /**
   * Install the "wall clock is still inside slot s" test that bounds the TIP_MOVED re-forge (see
   * {@link #forgeSlot}). {@code null} restores the default (never: no re-forge). Set once at
   * wiring.
   */
  public void setSlotStillOpen(java.util.function.LongPredicate open) {
    this.slotStillOpen = open == null ? s -> false : open;
  }

  /**
   * Install the nanoseconds-left-in-slot source bounding the re-forge. {@code null} = unbounded.
   */
  public void setSlotRemainingNanos(java.util.function.LongUnaryOperator remaining) {
    this.slotRemainingNanos = remaining == null ? s -> Long.MAX_VALUE : remaining;
  }

  /** Install the sink told how long each build+append attempt took. {@code null} = none. */
  public void setBuildNanosSink(java.util.function.LongConsumer sink) {
    this.buildNanosSink = sink == null ? n -> {} : sink;
  }

  /** Install the chain-level check re-run before each re-forge. {@code null} = always yes. */
  public void setRetryRecheck(BooleanSupplier recheck) {
    this.retryRecheck = recheck == null ? () -> true : recheck;
  }

  /**
   * #141 (P0.3): install the fire-and-forget {@link ForgeTelemetrySink} the post-append forge log
   * is pushed to, so the stdout write leaves the block-producer thread. {@code null} restores
   * {@link ForgeTelemetrySink#DIRECT} (inline, synchronous — the un-wired default). Set once at
   * wiring; never per slot. Purely telemetry — the forged bytes are identical whatever this is.
   */
  public void setTelemetrySink(ForgeTelemetrySink sink) {
    this.telemetrySink = sink == null ? ForgeTelemetrySink.DIRECT : sink;
  }

  /**
   * #169 (Lat-1): install the opportunistic-announce {@link PendingHeaderBuffer}. Once installed,
   * {@link #forgeSlot} publishes each forged block's {@code ns8Header} + {@code cardanoBlock} bytes
   * to it right after the block is confirmed on-chain, so the ChainSync responders serve the header
   * to a parked peer at forge-time via the lock-free fast path. {@code null} disables it (the
   * default — behaviour byte-for-byte unchanged). Set once at wiring; never per slot. Purely a
   * diffusion accelerator — never a correctness input to the forged bytes.
   */
  public void setAnnounceBuffer(PendingHeaderBuffer buffer) {
    this.announceBuffer = buffer;
  }

  /**
   * #172 (SW-2): the trusted-block-PUSH sink — where the confirmed-on-chain forge offers each
   * block's era-wrapped {@code ns8Header} + {@code cardanoBlock} union-arm bytes (the same bytes
   * the ChainDB stored and {@link #setAnnounceBuffer the #169 buffer} publishes), so the producer's
   * relay-push initiator can push it downstream at forge-time. A plain functional type, so
   * consensus stays free of the node's relay wiring. {@link #NONE} (the default) is a no-op.
   */
  @FunctionalInterface
  public interface BlockPushSink {
    /** Offer a forged block's ns8Header + cardanoBlock bytes for the forge-time relay push. */
    void offer(byte[] ns8Header, byte[] cardanoBlock);

    /** The default: nothing is pushed (the forge path is byte-for-byte unchanged). */
    BlockPushSink NONE = (ns8Header, cardanoBlock) -> {};
  }

  /**
   * #172 (SW-2): install the {@link BlockPushSink} the forge offers each confirmed-on-chain block
   * to (the forge-time source for the producer→relay block PUSH). {@code null} restores {@link
   * BlockPushSink#NONE}, so the forge is byte-for-byte unchanged when no push is wired (the
   * default, and whenever the SW-2 flag is off). Set once at wiring; never per slot. Purely a
   * diffusion accelerator — never a correctness input to the forged bytes.
   */
  public void setBlockPushSink(BlockPushSink sink) {
    this.blockPushSink = sink == null ? BlockPushSink.NONE : sink;
  }

  /**
   * Install the forge-clock listener. {@code null} restores {@link ForgeTrace#NONE}. Set once at
   * wiring. The {@code TIP_MOVED} retry inside {@link #forgeSlotFor} does not start a second check.
   */
  public void setForgeTrace(ForgeTrace trace) {
    this.forgeTrace = trace == null ? ForgeTrace.NONE : trace;
  }

  /**
   * Install the live mempool sync-point source the {@code ForgingMempoolSnapshot} trace reads: the
   * tip the held set was reconciled with and the slot it was judged for. {@code null} restores the
   * default (empty — unwired loops and tests emit no snapshot trace). Set once at wiring; never per
   * slot. Read once per forge attempt, before the ticked trace, so the trace names the state the
   * attempt packed from (the snapshot itself is acquired just below).
   */
  public void setMempoolSyncPointSupplier(
      java.util.function.Supplier<Optional<ForgeTrace.MempoolSyncPoint>> sync) {
    this.mempoolSyncPoint = sync == null ? Optional::empty : sync;
  }

  /**
   * #164: enable/disable the per-slot 🎲 forge-decision log for THIS loop (default: the {@code
   * -Dbean.forge.log.decisions} system property). Diagnostic only — never a correctness input; the
   * emit is routed through the {@link ForgeTelemetrySink} off the forge critical path and is
   * sampled AFTER the vrf-stage timing, so enabling it perturbs neither the forged bytes nor the
   * measured {@code vrf_ms}. Kept per-loop so a single never-forging producer can be traced without
   * turning the verbose log on fleet-wide.
   */
  public void setLogDecisions(boolean enabled) {
    this.logDecisions = enabled;
  }

  /**
   * Install the optional {@link LeaderVrfCache} the forge consults for the slot's leader VRF cert
   * before recomputing it (the #75 leadership schedule's already-proved cert). Set once at wiring;
   * null restores the default (never cached ⇒ always recompute), so the forge is unchanged when no
   * schedule is wired (the single-pool / sole-producer path).
   */
  public void setLeaderVrfCache(LeaderVrfCache cache) {
    this.leaderVrfCache = cache == null ? LeaderVrfCache.NONE : cache;
  }

  /**
   * M9 T2.6: install the Leios-certificate source consulted on each Dijkstra forge. Given the slot
   * being forged, it returns the encoded {@code leios_certificate} bytes to embed as body segment 4
   * (when a quorum cert for an earlier EB is ready and still within its inclusion deadline), or
   * empty for a CBOR-null segment (the pre-Leios behaviour). The body hash binds the chosen segment
   * either way. Set once at wiring; default always-empty.
   */
  public void setLeiosCertSource(java.util.function.LongFunction<Optional<byte[]>> source) {
    this.leiosCertForSlot = source;
  }

  /**
   * Peras Wave P5: install the Peras-certificate source consulted on each Dijkstra forge. Given
   * the slot being forged, it returns the encoded {@code PerasCert} CBOR bytes to embed as the
   * body's third field when the inclusion rules fire (cooldown entry/continuation), or empty for
   * the canonical CBOR-null segment (steady state, and the default with {@code --peras} off).
   * The body hash binds the chosen segment either way. {@code null} restores the always-empty
   * default. A source that throws costs only the cert slot (the forge proceeds certless), never
   * the slot.
   */
  public void setPerasCertSource(java.util.function.LongFunction<Optional<byte[]>> source) {
    this.perasCertForSlot = source == null ? slot -> Optional.empty() : source;
  }

  /**
   * Install the respin {@link LeiosCertifySource} consulted on each v2 (12-field-header) Dijkstra
   * forge — the one-shot certify rule (see the interface doc). {@code null} restores {@link
   * LeiosCertifySource#NONE} (never certify). Set once at wiring; never per slot. Only the v2 path
   * consults it; the legacy segwit path keeps {@link #setLeiosCertSource} unchanged.
   */
  public void setLeiosCertifySource(LeiosCertifySource source) {
    this.leiosCertifySource = source == null ? LeiosCertifySource.NONE : source;
  }

  /**
   * Install the respin {@link LeiosAnnounceSource} consulted on each v2 Dijkstra forge (see the
   * interface doc). {@code null} restores {@link LeiosAnnounceSource#NONE} (never announce). Set
   * once at wiring; never per slot. Only the v2 path consults it.
   */
  public void setLeiosAnnounceSource(LeiosAnnounceSource source) {
    this.leiosAnnounceSource = source == null ? LeiosAnnounceSource.NONE : source;
  }

  /**
   * #168 (LX2): set the Dijkstra Leios header-format mode ({@code --leios-header-mode}). {@link
   * LeiosHeaderMode#AUTO} (the default) follows the network-format detector wired via {@link
   * #setLeiosHeaderAutoVerdict}; {@link LeiosHeaderMode#V1}/{@link LeiosHeaderMode#V2} force the
   * 10-/12-field {@code header_body}. Only affects the Dijkstra (arm-8) path; Conway forges are
   * unchanged either way. Set once at wiring. {@code null} restores {@code AUTO}.
   */
  public void setLeiosHeaderMode(LeiosHeaderMode mode) {
    this.leiosHeaderMode = mode == null ? LeiosHeaderMode.AUTO : mode;
  }

  /**
   * #168 (LX2): install the {@link LeiosHeaderMode#AUTO}-mode verdict source — {@code true} ⇒ forge
   * the 12-field header. Wired to the shared {@link LeiosHeaderFormatDetector}'s {@code
   * shouldForgeV2} (which the follow path feeds with the format of each canonical adopt), so bean
   * auto-switches its forge the instant the detector confirms the network is on the 12-field
   * format, with no operator action. Consulted only in {@code AUTO} mode. {@code null} restores the
   * deploy-safe default {@code () -> false} (never auto-switch ⇒ the 10-field header). Set once at
   * wiring.
   */
  public void setLeiosHeaderAutoVerdict(BooleanSupplier verdict) {
    this.leiosHeaderAutoVerdict = verdict == null ? () -> false : verdict;
  }

  /**
   * #167 (LX1) back-compat: the legacy {@code --leios-header-v2} boolean gate, expressed over the
   * #168 mode. {@code true} maps to {@link LeiosHeaderMode#V2} (force 12-field); {@code false} maps
   * to {@link LeiosHeaderMode#AUTO} (the deploy-safe default — the detector, which yields 10-field
   * until the network definitively moves), NOT a hard 10-field pin. Prefer {@link
   * #setLeiosHeaderMode}.
   *
   * @deprecated use {@link #setLeiosHeaderMode(LeiosHeaderMode)} — {@code auto|v1|v2}.
   */
  @Deprecated
  public void setLeiosHeaderV2(boolean enabled) {
    setLeiosHeaderMode(enabled ? LeiosHeaderMode.V2 : LeiosHeaderMode.AUTO);
  }

  /**
   * The live per-forge verdict: whether the next Dijkstra forge emits the 12-field Leios {@code
   * header_body}. Up to w36, {@link LeiosHeaderMode#AUTO} reads the detector verdict and {@code
   * V1}/{@code V2} force it; under rc-2026w41 the era decides (always 12) and {@code V1} throws
   * ({@link LeiosHeaderMode#dijkstraForgeIsTwelveFields}). Read once per Dijkstra forge (a volatile
   * read of the mode + a supplier call), so a mid-run auto-switch or an override takes effect on
   * the very next forged block.
   */
  private boolean forgeLeiosHeaderV2() {
    return leiosHeaderMode.dijkstraForgeIsTwelveFields(
        leiosPrototype.get(), leiosHeaderAutoVerdict);
  }

  /**
   * Which Leios prototype generation this forge writes its non-segregated body in. Defaults to
   * {@link LeiosPrototype#active()} — read per forge, not captured at construction, so the boot
   * sequence's arming is picked up whenever it happens. Overridable for tests the way {@code
   * setLeiosHeaderMode} is.
   */
  private java.util.function.Supplier<LeiosPrototype> leiosPrototype = LeiosPrototype::active;

  /** Force the prototype generation this forge writes. {@code null} restores the armed default. */
  public void setLeiosPrototype(LeiosPrototype prototype) {
    this.leiosPrototype = prototype == null ? LeiosPrototype::active : () -> prototype;
  }

  /** Install the live block-body size limit used as a final fail-closed forge guard. */
  public void setMaxBlockBodySizeSupplier(java.util.function.LongSupplier source) {
    this.maxBlockBodySize = source == null ? () -> 0 : source;
  }

  /** Install the live enacted protocol major stamped into each forged header. */
  public void setProtocolMajorSupplier(IntSupplier source) {
    this.protocolMajorForForge = source == null ? () -> protocolMajor : source;
  }

  /**
   * Install the ledger's enacted protocol major ({@code null} restores "unknown"). It lifts the
   * forged era above a scheduled birth era whose config has no trigger for the newer era.
   */
  public void setLedgerMajorSupplier(IntSupplier source) {
    this.ledgerMajorForEra = source == null ? () -> 0 : source;
  }

  /**
   * Install the schedule's birth era ({@code Optional.empty()} when no fork schedule is
   * configured). On a fork-scheduled boot the forged block's era comes from the birth era, NOT the
   * stamped ledger major: a Conway-born chain stamps major 8 (the ledger version upstream keeps
   * across its epoch-0 transitions) while forging Conway blocks. Without a birth era the legacy
   * rule judges the stamped major alone. {@code null} restores the absent default.
   */
  public void setBirthEra(java.util.function.Supplier<java.util.Optional<Era>> source) {
    this.birthEra = source == null ? java.util.Optional::empty : source;
  }

  /**
   * Forge for {@code slot} if the pool leads it and the KES key can sign that slot's period,
   * including {@code bodyTxs} (e.g. {@code mempool.bodyTxs()}; empty ⇒ an empty block). On success
   * the block is appended to the ChainDB (chained onto the current tip) and returned; otherwise the
   * result is empty and the chain is left untouched.
   *
   * <p>Eager overload — kept for callers/tests that already hold the body list. It delegates to the
   * {@link Supplier} form (below), which materialises the body <em>only after</em> leadership is
   * confirmed; wrapping an already-computed list is byte-identical (the supplier is called
   * unconditionally on the forge path).
   */
  public Optional<Forged> forgeSlot(
      long slot, byte[] epochNonce, Ratio sigma, Ratio activeSlotCoeff, List<RawTx> bodyTxs) {
    return forgeSlot(slot, epochNonce, sigma, activeSlotCoeff, () -> bodyTxs);
  }

  /**
   * As above, but the body is drawn <b>lazily</b> from {@code bodyTxsSupplier} (P0.3 / task #141).
   * The snapshot (e.g. {@code mempool.bodyTxs()}) is materialised <em>only after</em> the
   * leadership (and KES + forgeable-gate) checks pass — never on a slot the pool does not lead — so
   * a non-leader slot wastes no block-body construction and body building is no longer coupled to
   * the leadership check. The forged bytes are identical to passing the same list eagerly; only
   * <em>when</em> the snapshot is taken changes.
   */
  public Optional<Forged> forgeSlot(
      long slot,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      Supplier<List<RawTx>> bodyTxsSupplier) {
    return forgeSlotFor(slot, epochNonce, sigma, activeSlotCoeff, parent -> bodyTxsSupplier.get());
  }

  /**
   * The body of a block, chosen by the parent it will be appended to (null at genesis): the
   * authoritative path hands the parent the gate settled on, so a body prepared for another parent
   * can be refused there instead of trusted.
   */
  @FunctionalInterface
  public interface ParentBody {
    List<RawTx> bodyOn(byte[] parentHash);
  }

  /**
   * A body prepared off the forge thread for ONE parent (plan item 3, I3/I4): {@code body} is used
   * only when the block is built on exactly {@code parentHash}; a block on any other parent takes
   * the fresh body instead.
   */
  public record PreparedBody(byte[] parentHash, Supplier<List<RawTx>> body) {
    public PreparedBody {
      parentHash = parentHash.clone();
    }

    @Override
    public byte[] parentHash() {
      return parentHash.clone();
    }
  }

  /**
   * Forge {@code slot} with a prepared body (plan item 3, {@code appendPrepared}). This IS the
   * authoritative path: leadership, the KES window, the forgeable gate, the era, {@code certifyFor}
   * at the slot, the body hash, the KES signature, the size check and the append (with the I2
   * latch) all run exactly as in {@link #forgeSlot}, under the same monitor. The prepared body
   * replaces only the body supplier, and only when the gate's parent equals the one it was prepared
   * on; otherwise {@code fresh} builds the body, as today. Nothing prepared reaches a sink except
   * through the successful append (I1).
   */
  public Optional<Forged> appendPrepared(
      long slot,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      PreparedBody prepared,
      Supplier<List<RawTx>> fresh) {
    return forgeSlotFor(
        slot,
        epochNonce,
        sigma,
        activeSlotCoeff,
        parent ->
            parent != null && java.util.Arrays.equals(parent, prepared.parentHash())
                ? prepared.body().get()
                : fresh.get());
  }

  private Optional<Forged> forgeSlotFor(
      long slot,
      byte[] epochNonce,
      Ratio sigma,
      Ratio activeSlotCoeff,
      ParentBody bodyTxsSupplier) {
    long t0 = System.nanoTime(); // forge-stage telemetry: split slot→bytes into vrf/kes/enc/append
    // One check per entry. The TIP_MOVED loop below re-enters evolveBuildSignAppend only, so it
    // does not emit another StartLeadershipCheck (that would overwrite locli's mvStarted).
    forgeTrace.leadershipCheckStarted(slot);
    // Phase A (synchronized): leadership + the KES-window check. Empty ⇒ the slot is already
    // decided (NOT_LED / KES_EXPIRED), with lastDecision and the logs emitted exactly as before
    // the 2026-08-24 split.
    Optional<LeaderPlan> planned = decideLeadershipAndKes(slot, epochNonce, sigma, activeSlotCoeff);
    if (planned.isEmpty()) {
      return Optional.empty();
    }
    LeaderPlan plan = planned.get();

    // Phase B (UNsynchronized) — 2b. #137/#133 forgeable gate (leader-only: we are past the
    // leadership + KES checks). Read the chain tip ONCE here and hand it to the gate; the producer
    // installs its event-driven late-spin as this gate: if the adopted tip is momentarily stale it
    // waits briefly for the follow to deliver a fresh one (woken via TipEvents) and returns THAT
    // tip to build on, else it skips a born-orphan. Run AFTER KES (no point waiting for a fresh
    // tip if we cannot sign). The gate returns the tip phase C builds on (#133 — one read shared
    // across the gate + the build; phase C never re-reads the tip). Default: forge on the tip we
    // read.
    // INVARIANT (DEF-6b, restructured 2026-08-24): this consult runs with the ForgeLoop monitor
    // RELEASED. The ENFORCE gate may block up to forgeLateSpinMillis (the TipEvents-woken
    // late-forge spin); holding the monitor across that wait was a latent fragility — every other
    // synchronized entry (warmKesKey) stalled behind the spin, and any future adoption/TipEvents-
    // side path acquiring a ForgeLoop monitor would have deadlocked against it. The A→C
    // interleaving with warmKesKey is benign: the warm evolves to the current wall slot's period,
    // the same period this forge targets in steady state (same verdict); if a KES-period boundary
    // does land inside the wait, phase C's window re-check refuses the slot (KES_EXPIRED) rather
    // than sign with a wrong-period key. Lock order stays strictly ForgeLoop→ChainDb.
    Optional<StoredBlock> tip = chainDb.tip();
    Verdict verdict = forgeableGate.decide(slot, tip);
    if (!verdict.forge()) {
      String reason =
          String.format(
              "⏭️  [forge] pool=%s slot=%d LED but skipped: forgeable gate (stale tip / veto)",
              poolLabel, slot);
      LOG.log(System.Logger.Level.INFO, reason);
      forgeTrace.cannotForge(slot, reason);
      lastDecision = new ForgeDecision(slot, OutcomeReason.FORGE_VETO);
      return Optional.empty();
    }
    long tGate = System.nanoTime(); // WP3b: forge_gate = tip read + forgeableGate.decide(slot, tip)

    // Phase C (synchronized): re-check the KES window, evolve, build, sign, append, publish.
    Optional<Forged> forged =
        evolveBuildSignAppend(slot, bodyTxsSupplier, plan, verdict, t0, tGate);
    long buildNanos = System.nanoTime() - tGate; // how long one full build+append attempt took
    buildNanosSink.accept(buildNanos);

    // TIP_MOVED re-forge: a newer block arrived while we built, so the append refused (nothing left
    // the node: push, announcement commit and the reservation all sit behind a successful append).
    // We still lead this slot and the leader proof does not depend on the parent, so build again on
    // the new tip through the FULL path (gate, certify decision, mempool snapshot, announcement
    // reservation, append) - never reusing the first attempt's body/header/announcement. Bounded
    // by MAX_TIP_MOVED_RETRIES, by the wall clock still being inside the slot with at least one
    // build's worth of time left, by the new tip being a strictly earlier slot than the led one
    // (a child must be in a later slot than its parent), and by the chain-level recheck. Every
    // way out of a retry that does not forge leaves the slot recorded as TIP_MOVED: the slot was
    // lost to the moved tip.
    Optional<StoredBlock> builtOn = verdict.tip();
    for (int attempt = 1;
        forged.isEmpty()
            && attempt <= MAX_TIP_MOVED_RETRIES
            && lastDecision.slot() == slot
            && lastDecision.reason() == OutcomeReason.TIP_MOVED
            && slotStillOpen.test(slot);
        attempt++) {
      Optional<StoredBlock> newTip = chainDb.tip();
      if (newTip.isEmpty() || sameBlock(newTip, builtOn)) {
        break; // not actually a different parent: nothing to gain
      }
      if (newTip.get().slotNo() >= slot) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⏭️  [forge] pool=%s slot=%d no re-forge: new tip is at slot %d (a child needs a"
                    + " later slot than its parent)",
                poolLabel, slot, newTip.get().slotNo()));
        break;
      }
      long remaining = slotRemainingNanos.applyAsLong(slot);
      if (remaining < buildNanos) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⏭️  [forge] pool=%s slot=%d no re-forge: %d ms left in the slot, a build took"
                    + " %d ms",
                poolLabel, slot, remaining / 1_000_000L, buildNanos / 1_000_000L));
        break;
      }
      if (!retryRecheck.getAsBoolean()) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⏭️  [forge] pool=%s slot=%d no re-forge: the chain-level forge check refuses the"
                    + " new tip",
                poolLabel, slot));
        break;
      }
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  [forge] pool=%s slot=%d tip moved under us; re-forging on tip slot %d"
                  + " (attempt %d)",
              poolLabel, slot, newTip.get().slotNo(), attempt));
      long r0 = System.nanoTime();
      Verdict v = forgeableGate.decide(slot, newTip);
      if (!v.forge()) {
        // Not the early forgeable-gate veto: the lottery already ran, and this attempt built
        // nothing, so there is no second leadership line and no NodeCannotForge.
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⏭️  [forge] pool=%s slot=%d re-forge skipped: forgeable gate vetoed the new tip"
                    + " (stale tip / partition veto / mempool not reconciled)",
                poolLabel, slot));
        lastDecision = new ForgeDecision(slot, OutcomeReason.TIP_MOVED);
        break;
      }
      builtOn = v.tip();
      // Phase A's samples belong to the FIRST attempt: rebase them to r0 so the re-forge's stage
      // timing starts at r0 (vrf 0 - the cert is reused - and a gate bucket of just this decide),
      // instead of a negative vrf bucket (tVrf - r0, ZD112) and an inflated gate bucket.
      LeaderPlan replan =
          new LeaderPlan(plan.cert(), plan.vrfCacheStatus(), plan.keyPeriod(), r0, r0);
      forged = evolveBuildSignAppend(slot, bodyTxsSupplier, replan, v, r0, System.nanoTime());
      buildNanos = System.nanoTime() - r0;
      buildNanosSink.accept(buildNanos);
      if (forged.isEmpty() && lastDecision.reason() != OutcomeReason.TIP_MOVED) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⏭️  [forge] pool=%s slot=%d re-forge refused: %s",
                poolLabel, slot, lastDecision.reason()));
        // A retry refused for a reason of its own (the KES window closed, the era is not
        // forgeable, the body is over the limit) keeps that label: calling it TIP_MOVED hides the
        // real cause of the lost slot (E14 d). Any other refusal stays the slot lost to the moved
        // tip.
        if (!retryRefusalKeepsLabel(lastDecision.reason())) {
          lastDecision = new ForgeDecision(slot, OutcomeReason.TIP_MOVED);
        }
        break;
      }
    }
    if (forged.isEmpty()
        && lastDecision.slot() == slot
        && lastDecision.reason() == OutcomeReason.TIP_MOVED) {
      // One line per led slot, whatever number of attempts it took.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⏭️  [forge] pool=%s slot=%d LED+built but tip moved under us", poolLabel, slot));
    }
    return forged;
  }

  private static boolean sameBlock(Optional<StoredBlock> a, Optional<StoredBlock> b) {
    return a.isPresent()
        && b.isPresent()
        && java.util.Arrays.equals(a.get().hash(), b.get().hash());
  }

  /**
   * Phase-A output, carried across the unsynchronized gate consult into the signing phase: the
   * slot's leader VRF cert (+ its telemetry classification), the slot's relative KES period, and
   * the phase-A timing samples the {@link StageTiming} assembly needs.
   */
  private record LeaderPlan(
      BlockForge.VrfCert cert,
      VrfCacheStatus vrfCacheStatus,
      long keyPeriod,
      long tVrf,
      long tKesCheck) {}

  /**
   * Phase A of {@link #forgeSlot} ({@code synchronized}): leadership — the slot's VRF cert against
   * the stake threshold — and the KES-window check. Returns the {@link LeaderPlan} phase C signs
   * with, or empty when the slot is already decided (NOT_LED / KES_EXPIRED; {@link #lastDecision}
   * and the logs are emitted here, byte-identical to the pre-split forge). Deliberately does NOT
   * evolve the KES key: evolution is needed only before SIGNING, so it lives in phase C — a
   * forgeable-gate veto therefore leaves the key untouched (pre-split, a veto in a later period had
   * already evolved it).
   */
  private synchronized Optional<LeaderPlan> decideLeadershipAndKes(
      long slot, byte[] epochNonce, Ratio sigma, Ratio activeSlotCoeff) {
    // 1. Leadership: the slot's VRF cert, then test its leader value against the stake threshold.
    //    Reuse the #75 leadership schedule's already-proved cert when it matches this exact (slot,
    //    epochNonce, VRF key) — the schedule computed the identical prove when it decided this
    //    slot's leadership, so re-proving here is pure waste on the announce path. Any miss (no
    //    schedule / η rolled / cache disabled) falls back to a fresh evaluateVrf: byte-identical,
    //    never wrong.
    byte[] vrfSecretKey = vrf.secretKey();
    java.util.Optional<BlockForge.VrfCert> cached =
        leaderVrfCache.lookup(slot, epochNonce, vrfSecretKey);
    BlockForge.VrfCert cert =
        cached.orElseGet(() -> BlockForge.evaluateVrf(slot, epochNonce, vrfSecretKey));
    // Cheap cache-status classification (telemetry only — the cert above is byte-identical
    // regardless): a hit is HIT directly (no second call); a miss consults the cache's cheap probe
    // to say WHY it fell back to a fresh prove (the preprod diagnostic). A probe that now reports
    // HIT on a real miss is a benign η-settled race — record UNKNOWN rather than claim a false hit.
    VrfCacheStatus vrfCacheStatus;
    boolean led;
    if (cached.isPresent()) {
      vrfCacheStatus = VrfCacheStatus.HIT;
      // #129 (L1): a cache HIT is PROOF of leadership, so skip the redundant isLeader recompute.
      // The
      // leader-VRF cache (the #75 LeadershipScheduleProvider) hands back this pool's cert for
      // exactly
      // this (slot, epochNonce, vrfKey) ONLY because the schedule ELECTED the pool at this slot —
      // and
      // it decided that with the identical isLeader(evaluateVrf(...)) over the SAME frozen σ + f
      // the
      // forge passes here. So isLeader(cert, sigma, activeSlotCoeff) is provably true; recomputing
      // it
      // (the fixed-point leader-value comparison — the residual vrf-stage cost once the native
      // prove
      // is already cache-skipped) on ~100 % of live forges is pure waste. The forged header is
      // byte-identical either way (Regression_129_isleader_skip_on_cache_hit).
      // ZD15: sound only for the σ the schedule decided with. If the σ held here differs (or the
      // schedule is gone), re-run isLeader on the cached cert — byte-identical cert, live σ.
      led =
          leaderVrfCache.sigmaAgrees(slot, sigma)
              || BlockForge.isLeader(cert, sigma, activeSlotCoeff);
    } else {
      VrfCacheStatus probed = leaderVrfCache.status(slot, epochNonce, vrfSecretKey);
      vrfCacheStatus = probed == VrfCacheStatus.HIT ? VrfCacheStatus.UNKNOWN : probed;
      // Miss / cache disabled: recompute leadership live from the freshly-proved cert (the
      // pre-cache
      // behaviour) — byte-identical, never wrong.
      led = BlockForge.isLeader(cert, sigma, activeSlotCoeff);
    }
    // The vrf stage ENDS here — sampled BEFORE the (optional) decision log so vrf_ms is the true
    // leadership cost (a #129 cache hit is ~0.03 ms), never the sigmaStr (BigDecimal divide) +
    // leaderFraction (BigInteger→double over the 64-byte VRF output) + synchronized printf the
    // decision log runs. Those were MEASURED inside t0→tVrf when -Dbean.forge.log.decisions=true,
    // inflating preprod/preview vrf_ms to ~0.4–2.7 ms — an observer effect, not a cache miss
    // (#164).
    long tVrf = System.nanoTime();
    // After both arms, including a cache hit that never called isLeader, and before the KES window.
    forgeTrace.leadershipDecided(slot, led);
    if (logDecisions) {
      // Verbose, every slot (gated): the live σ + VRF draw + verdict. σ=0 ⇒ never leads (preprod
      // no-forge suspect); a led=false at a scheduled leader slot ⇒ live σ/η disagrees with the
      // schedule emitter. #164: route it through the async telemetry drain (like the ⚒️ forge log
      // below) and compute sigmaStr/leaderFraction INSIDE the task, so both the
      // BigDecimal/BigInteger
      // formatting and the synchronized printf leave the forge critical path entirely — tVrf is
      // already sampled, so none of this counts against the vrf stage.
      final boolean ledForLog = led;
      telemetrySink.submit(
          () ->
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "🎲 [forge] pool=%s slot=%d σ=%s leaderFrac=%.4f led=%b",
                      poolLabel, slot, sigmaStr(sigma), leaderFraction(cert.output()), ledForLog)));
    }
    if (!led) {
      lastDecision = new ForgeDecision(slot, OutcomeReason.NOT_LED);
      return Optional.empty();
    }

    // 2. KES window: the slot's period must lie within the opcert's evolution window — [0,
    //    maxKesEvolutions), the genesis bound the network enforces (CONS-7), not the KES scheme's
    //    structural [0, Sum6Kes.PERIODS) — and at or after the key's current period (a spent period
    //    cannot be re-signed). Forging at period ≥ maxKesEvolutions would produce a block the
    //    network rejects as KESAfterEndOCERT.
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long keyPeriod = blockKesPeriod - opcert.kesPeriod();
    if (keyPeriod < kesKeyPeriod || keyPeriod >= maxKesEvolutions) {
      String reason =
          String.format(
              "⏭️  [forge] pool=%s slot=%d LED but skipped: KES keyPeriod=%d outside [%d,%d)",
              poolLabel, slot, keyPeriod, kesKeyPeriod, maxKesEvolutions);
      LOG.log(System.Logger.Level.INFO, reason);
      forgeTrace.cannotForge(slot, reason);
      lastDecision = new ForgeDecision(slot, OutcomeReason.KES_EXPIRED);
      return Optional.empty();
    }
    long tKesCheck =
        System.nanoTime(); // WP3b: kes_evolve, first half — the window check (evolveTo is C's)
    return Optional.of(new LeaderPlan(cert, vrfCacheStatus, keyPeriod, tVrf, tKesCheck));
  }

  /**
   * The identity hash of a freshly forged {@code [header_body, kes_signature]}: Blake2b-256 over
   * the whole header — except a Dijkstra header forged under W49, which hashes body-and-signature
   * (cardano-ledger {@code 40ab7c15}), the same distinction {@link BlockHeader#headerHash} makes
   * for followed headers.
   */
  private static byte[] hashForgedHeader(byte[] header, boolean forgeDijkstra) {
    if (forgeDijkstra && LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
      PraosHeaderCodec.Header full =
          PraosHeaderCodec.read(
              new CborReader(MemorySegment.ofArray(header)),
              BlockHeader.DIJKSTRA_ERA,
              PraosHeaderCodec.Rules.W49);
      return PraosHeaderCodec.w49DijkstraHeaderHash(full.bodyBytes(), full.kesSignature());
    }
    return Blake2b.hash256(header);
  }

  /**
   * Phase C of {@link #forgeSlot} ({@code synchronized}): re-check the KES window, evolve the key,
   * build the body, sign the header, append to the ChainDB, and publish — everything that ran after
   * the gate before the 2026-08-24 split, unchanged. The window RE-check is the one addition:
   * between phase A and here the monitor was released for the (possibly blocking) gate consult, so
   * {@link #warmKesKey} may have evolved the key — normally to exactly this slot's period (the warm
   * targets the current wall slot; the evolveTo below is then a no-op), but a KES-period boundary
   * landing inside the gate wait leaves the key PAST this slot's period, and signing then would
   * stamp a wrong-period signature the network rejects (and forward security forbids re-signing the
   * spent period). Refusing here ({@code KES_EXPIRED}) is the verdict the phase-A check would have
   * produced over the same state.
   */
  private synchronized Optional<Forged> evolveBuildSignAppend(
      long slot,
      ParentBody bodyTxsSupplier,
      LeaderPlan plan,
      Verdict verdict,
      long t0,
      long tGate) {
    BlockForge.VrfCert cert = plan.cert();
    VrfCacheStatus vrfCacheStatus = plan.vrfCacheStatus();
    long keyPeriod = plan.keyPeriod();
    long tVrf = plan.tVrf();
    // 2b. Which era do we forge? On a fork-scheduled boot the schedule's birth era decides —
    //     always (bean models no transition past the birth era); otherwise resolve the protocol
    //     major we are about to stamp through the Era registry, ONCE, before anything
    //     irreversible (the KES evolve below). bean forges only the forge-implemented eras
    //     (Conway 9-11, Dijkstra 12). A major no era covers (e.g. 13, the era after Dijkstra)
    //     or a pre-Conway major (0-8, owner decision 2026-09-26) refuses: the old `.orElse(false)`
    //     read either as "not Dijkstra" and forged a Conway block every peer rejects (A-ERA-FORGE).
    //     On a scheduled boot the birth era always wins and a stamp naming no era at all
    //     refuses (see below); a stamp naming a NEWER era only moves the stamped header
    //     version, never the forged arm. The producer-spine gate refuses a too-new ENACTED
    //     major only when served
    //     pparams exist; this check covers every path, because it judges the major actually
    //     signed.
    //     LF1: Dijkstra (12) is forgeable only in a process that runs the Dijkstra era
    //     (--leios); without it the forge ceiling is Conway's 11 (Era#forgeable).
    int protocolMajor = protocolMajorForForge.getAsInt();
    // WB-11: a fork-scheduled boot forges the birth era's blocks (the schedule, not the stamp,
    // decides the shape); otherwise the stamped major alone decides, as before. The stamp itself
    // stays the enacted ledger major (8 on a Conway-born workbench chain): cardano-node stamps
    // the node's configured version instead (12 from LastKnownBlockVersion-Major, verified on
    // the workbench plutus reference headers at consensus Shelley/Ledger/Forge.hs: protocolVersion
    // = shelleyProtocolVersion $ configBlock), but both stamps validate on testnets — upstream
    // skips HeaderProtVerTooHigh unless mainnet or the ledger is already at 12, and bean carries
    // no Conway TooHigh check — so bean follows cardano-node's 12-stamped headers on a major-8
    // chain while stamping its own blocks 8.
    Optional<Era> scheduledBirth = birthEra.get();
    Optional<Era> stampEra = Era.forProtocolMajor(protocolMajor);
    // The schedule decides the SHAPE: bean models no transition past the birth era, so on a
    // scheduled boot the forged era is always the birth era and an override never moves it
    // (an explicit newer stamp does not forge a newer arm: a block's era is the HFC era at
    // its slot, never the header version). The stamp stays the resolved major: a Conway-born
    // chain stamping 12 forges Conway arm-7 blocks stamped 12 — exactly what cardano-node
    // emits on these chains (reference headers: wire era tag 7, header version [12, 0]) —
    // and both sides accept that shape (peers validate the body by era; bean's follow path
    // only observes higher header versions, CONS-10). A stamp naming NO era at all (e.g. 13)
    // still refuses fail-closed, keeping the A-ERA-FORGE hole the old `.orElse(false)` closed.
    // The forgeable filter then refuses what this process cannot run (Dijkstra without
    // --leios).
    if (scheduledBirth.isPresent() && stampEra.isEmpty()) {
      String reason =
          String.format(
              "⏭️  [forge] pool=%s slot=%d LED but refused: protocol major %d names no known"
                  + " era (scheduled birth era %s) — refusing rather than stamping a version"
                  + " no era covers",
              poolLabel, slot, protocolMajor, scheduledBirth.get().displayName());
      LOG.log(System.Logger.Level.WARNING, reason);
      forgeTrace.cannotForge(slot, reason);
      lastDecision = new ForgeDecision(slot, OutcomeReason.ERA_NOT_FORGEABLE);
      return Optional.empty();
    }
    // The birth era is a FLOOR, not a ceiling: when the ledger itself has enacted a newer era's
    // protocol version (a governance HardForkInitiation, e.g. Conway PV11 -> Dijkstra PV12 on a
    // chain whose config schedules Conway at epoch 0 and has no Dijkstra trigger), the forged era
    // is that era, whatever the stamp or an operator --protocol-major says. A ledger major below
    // the birth era (a Conway-born workbench chain at ledger major 8) lifts nothing.
    int ledgerMajor = ledgerMajorForEra.getAsInt();
    Optional<Era> ledgerEra =
        ledgerMajor > 0 ? Era.forProtocolMajor(ledgerMajor) : Optional.empty();
    Optional<Era> chosenEra =
        scheduledBirth
            .map(b -> ledgerEra.filter(l -> l.compareTo(b) > 0).orElse(b))
            .or(() -> stampEra);
    Optional<Era> forgeEra = chosenEra.filter(Era::forgeable);
    if (forgeEra.isEmpty()) {
      String eraDetail =
          chosenEra
              .map(
                  e ->
                      (scheduledBirth.isPresent() ? "birth era " : "")
                          + e.displayName()
                          + (e.forgeImplemented() ? ", which needs --leios" : ""))
              .orElse("no known era");
      String reason =
          String.format(
              "⏭️  [forge] pool=%s slot=%d LED but refused: protocol major %d is not a forgeable"
                  + " era (%s) — refusing rather than forging a block of the wrong era",
              poolLabel, slot, protocolMajor, eraDetail);
      LOG.log(System.Logger.Level.WARNING, reason);
      forgeTrace.cannotForge(slot, reason);
      lastDecision = new ForgeDecision(slot, OutcomeReason.ERA_NOT_FORGEABLE);
      return Optional.empty();
    }

    // 2c. RE-CHECK the KES window under the re-acquired monitor (see the method javadoc), then
    //     evolve. keyPeriod is slot-determined and cannot have changed; only kesKeyPeriod can have
    //     moved (monotonically forward), so a failure here is precisely "the key evolved past this
    //     slot's period during the gate wait".
    if (keyPeriod < kesKeyPeriod || keyPeriod >= maxKesEvolutions) {
      String reason =
          String.format(
              "⏭️  [forge] pool=%s slot=%d LED but skipped: KES keyPeriod=%d outside [%d,%d)",
              poolLabel, slot, keyPeriod, kesKeyPeriod, maxKesEvolutions);
      LOG.log(System.Logger.Level.INFO, reason);
      forgeTrace.cannotForge(slot, reason);
      lastDecision = new ForgeDecision(slot, OutcomeReason.KES_EXPIRED);
      return Optional.empty();
    }
    evolveTo((int) keyPeriod);
    long tEvolve = System.nanoTime(); // WP3b: kes_evolve, second half — the re-check + evolveTo

    // 3. Chain position from the tip the gate decided to build on — the ONE read in forgeSlot's
    //    unsynchronized bridge, or the fresher tip the enforce late-spin waited for (#133: no
    //    second chainDb.tip() read here).
    //    Next block number, and the parent's hash as prev_hash (null at genesis, empty ChainDB).
    Optional<StoredBlock> tip = verdict.tip();
    long blockNo = tip.map(b -> b.blockNo() + 1).orElse(0L);
    byte[] parentHash = tip.map(StoredBlock::hash).orElse(null);
    // The ledger is fixed for this attempt (upstream's post-tick trace point): the predecessor
    // the new block connects to. The mempool sync point is read first: when it is unknown the
    // value cannot be computed exactly, so BOTH traces are skipped for the attempt — never
    // half-emitted. The snapshot trace itself follows once the body is acquired below.
    Optional<ForgeTrace.MempoolSyncPoint> syncPoint = mempoolSyncPoint.get();
    if (syncPoint.isPresent()) {
      forgeTrace.tickedLedgerState(slot, tip);
    }
    // Tip-gap: slots between our adopted tip and this (led) slot. A large gap ⇒ we are forging on a
    // stale tip (our chainDb trails the canonical chain) ⇒ the block is born on a losing fork and
    // is
    // reorged away — the forge-on-stale-tip orphan. Logged on every forge below.
    long tipSlot = tip.map(StoredBlock::slotNo).orElse(-1L);
    long tipGap = tipSlot < 0 ? slot : slot - tipSlot;
    long tTip = System.nanoTime(); // WP3b: tip_read = chain-position extraction (the read is B's)

    // The era resolved at 2b (never a hard-coded major): a Dijkstra major (12) forges the arm-8
    // Leios ranking block while every Conway major (9..11) keeps the unchanged arm-7 path, so the
    // forged bytes always match the major we stamp into the header. Resolved BEFORE the body build
    // because the Leios respin (prototype-2026w27) ties the BODY format to the same verdict as the
    // header: a 12-field (v2) Leios header pairs with the 4-element NON-SEGWIT block_body, a
    // 10-field header keeps the deployed 6-segment segwit body.
    boolean forgeDijkstra = forgeEra.get() == Era.DIJKSTRA;
    boolean forgeLeiosHeader = forgeDijkstra && forgeLeiosHeaderV2();

    // 4. Body from the supplied transactions (empty list ⇒ empty block). On the legacy paths
    //    BlockForge.body assembles the four parallel Conway segwit segments byte-exactly from each
    //    tx's preserved raw CBOR (shared by Conway arm-7 and the pre-respin Dijkstra arm-8); on the
    //    respin v2 path the txs are carried WHOLE (non-segregated), so no segwit split is built.
    //    #141 (P0.3): materialise the body snapshot HERE — only now that leadership + KES + the
    //    forgeable gate have all passed (we are certainly forging), never on a non-leader slot.
    //    Respin certify rule (one-shot): consult the certify source BEFORE the snapshot — a
    //    certifying RB carries an EMPTY tx list on the wire (its txs come from the certified EB's
    //    closure at apply time), so the mempool is not even snapshotted then.
    Optional<byte[]> respinCert =
        (forgeLeiosHeader && parentHash != null)
            ? leiosCertifySource.certFor(slot, parentHash, tipSlot)
            : Optional.empty();
    // One-shot certify: the direct child is the only block that can carry the certificate. A plain
    // child, adopted, replaces the parent's announcement with its own (or with nothing). When the
    // closure is already held and no cert will be embedded, decline the slot instead. The mempool
    // is not snapshotted and no announcement is reserved. A ready cert does not reach this branch.
    if (forgeLeiosHeader
        && parentHash != null
        && respinCert.isEmpty()
        && leiosCertifySource.declinePlainRb(slot, parentHash, tipSlot)) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⏭️  [leios] pool=%s slot=%d LED but skipped: plain RB would end the open EB"
                  + " (parent announced, closure held, no certificate)",
              poolLabel, slot));
      lastDecision = new ForgeDecision(slot, OutcomeReason.FORGE_VETO);
      // Plain-RB decline is also FORGE_VETO, but it is not the forgeable gate: no NodeCannotForge,
      // and no block was built so there is no DidntAdoptBlock.
      return Optional.empty();
    }
    // An empty body is forced when the gate said so: the chain is settled but the mempool cannot
    // safely supply transactions for THIS tip, and a block is worth more than the fees in it.
    List<RawTx> bodyTxs =
        (respinCert.isPresent() || verdict.emptyBody())
            ? List.of()
            : bodyTxsSupplier.bodyOn(parentHash);
    // Upstream's post-snapshot trace point: the snapshot was acquired above (bean's snapshot and
    // pack are one call). Fires on every forge attempt with a known sync point, whatever the
    // body holds — even empty — exactly like upstream.
    syncPoint.ifPresent(sync -> forgeTrace.mempoolSnapshot(slot, tip, sync));
    BlockBody body = forgeLeiosHeader ? null : BlockForge.body(bodyTxs);
    // Respin announce: every v2 forge asks the announce source for this slot's EB announcement —
    // consulted AFTER the body snapshot. A non-certifying RB carries a FULL body and its EB the
    // mempool overflow the body packing left behind (the wiring computes that split in the body
    // supplier). A certifying RB carries the certificate and no transactions, and its EB is drawn
    // from the mempool rebased onto the certified closure (announcementForCertifying), as upstream
    // does. A forced empty body announces nothing on either path. Present ⇒ header field 11
    // carries [announced_eb, announced_eb_size]; empty (no EB / not wired) ⇒ nil.
    Optional<LeiosAnnouncement> announcementReservation = Optional.empty();
    Optional<byte[]> leiosAnnouncement;
    if (forgeLeiosHeader && respinCert.isEmpty()) {
      LeiosAnnounceSource source = leiosAnnounceSource;
      if (source instanceof TransactionalLeiosAnnounceSource transactional) {
        announcementReservation = transactional.reserveFor(slot);
        leiosAnnouncement = announcementReservation.map(LeiosAnnouncement::encoded);
      } else {
        leiosAnnouncement = source.announcementFor(slot);
      }
    } else if (forgeLeiosHeader && !verdict.emptyBody()) {
      // The certificate is one-shot: only this child can carry it. A failure to build the new EB
      // must cost that EB, never the certifying RB, so it forges cert-only with a nil announcement.
      LeiosAnnounceSource source = leiosAnnounceSource;
      try {
        if (source instanceof TransactionalLeiosAnnounceSource transactional) {
          announcementReservation = transactional.reserveForCertifying(slot, parentHash);
          leiosAnnouncement = announcementReservation.map(LeiosAnnouncement::encoded);
        } else {
          leiosAnnouncement = source.announcementForCertifying(slot, parentHash);
        }
      } catch (RuntimeException ebFailed) {
        // A node-wide failure (storage) still halts the node; anything else costs only the EB.
        com.zw3rk.bean.network.mux.NodeFatal.failIfNodeWide("certifying EB build", ebFailed);
        announcementReservation = Optional.empty();
        leiosAnnouncement = Optional.empty();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🏅 [leios] pool=%s slot=%d certifying RB announces no EB: building it failed"
                    + " (%s); forging the certificate alone",
                poolLabel, slot, ebFailed),
            ebFailed);
      }
    } else {
      leiosAnnouncement = Optional.empty();
    }
    long tBody = System.nanoTime(); // WP3b: body_build = supplier snapshot + BlockForge.body

    try {

      // 5. Body hash + block assembly, era-specific. The header_body (step 6) is identical for all
      //    paths — it just commits to whichever block_body_hash this path computes.
      byte[] bodyHash;
      long bodySize;
      // Respin v2 (12-field header ⟺ non-segwit body): block_body = [invalid_transactions/ nil,
      // transactions, leios_certificate/ nil, peras_certificate/ nil] with each transaction carried
      // whole as [body, wits, aux/ nil] (is_valid dropped; an invalid tx is indexed instead), and
      // block_body_hash = Blake2b256(raw body bytes) — the MemoBytes hash, NOT the segwit merkle.
      // See lode/research/leios/respin-wire-2026-07.md.
      byte[] nonSegBody = null;
      // The legacy segwit path's resolved leios_cert segment — retained so the assembled block
      // (step 7) splices the SAME bytes the body hash committed to.
      byte[] legacyLeiosCertSegment = null;
      // Peras P5: resolve the peras_certificate slot ONCE per Dijkstra forge (both body shapes
      // splice the same segment the hash commits to). Consulted only on Dijkstra forges; a
      // throwing source costs only the cert slot, never the forge.
      byte[] legacyPerasCertSegment = null;
      Optional<byte[]> perasCert = Optional.empty();
      if (forgeDijkstra) {
        try {
          perasCert = perasCertForSlot.apply(slot);
          if (perasCert == null) {
            perasCert = Optional.empty();
          }
        } catch (RuntimeException sourceFailure) {
          LOG.log(
              System.Logger.Level.WARNING,
              "Peras cert source failed at slot " + slot + " (forging certless): " + sourceFailure);
          perasCert = Optional.empty();
        }
        legacyPerasCertSegment =
            perasCert.orElse(DijkstraBlock.absentPerasCertSegment());
      }
      if (forgeLeiosHeader) {
        // Which generation's body to WRITE has no wire to read it off — this side IS the wire — so
        // it comes from LeiosPrototype, whose value came from the network's dijkstra-genesis.json.
        // Getting it wrong does not misparse anything: it commits a block_body_hash over the wrong
        // array, and every peer rejects the block.
        boolean w42 = leiosPrototype.get().atLeast(LeiosPrototype.W42);
        List<byte[]> wholeTxs = new java.util.ArrayList<>(bodyTxs.size());
        List<Integer> invalidIndices = new java.util.ArrayList<>();
        for (int i = 0; i < bodyTxs.size(); i++) {
          RawTx tx = bodyTxs.get(i);
          wholeTxs.add(
              w42
                  ? NonSegregatedBlockBody.blockTransaction(
                      tx.body(), tx.witnessSet(), tx.auxiliaryData(), tx.valid())
                  : NonSegregatedBlockBody.transaction(
                      tx.body(), tx.witnessSet(), tx.auxiliaryData()));
          if (!tx.valid()) {
            invalidIndices.add(i);
          }
        }
        nonSegBody =
            w42
                ? NonSegregatedBlockBody.assembleW36(wholeTxs, respinCert, perasCert)
                : NonSegregatedBlockBody.assemble(
                    NonSegregatedBlockBody.invalidTransactionsSet(invalidIndices),
                    wholeTxs,
                    respinCert,
                    perasCert);
        bodyHash = Blake2b.hash256(nonSegBody);
        bodySize = nonSegBody.length;
      } else if (forgeDijkstra) {
        // Pre-respin Dijkstra arm-8 ranking block (paired with the 10-field header — the deployed
        // default until the format detector flips): the four Conway segwit body segments + two
        // certificate segments (leios_cert, peras_cert). A no-cert block carries the canonical nil
        // (0xf6) for leios_cert; a CertRB carries the encoded LeiosCertificate. peras_cert is
        // nil unless the Peras inclusion source fires (Wave P5, --peras only). The
        // block_body_hash binds over all six segments (DijkstraBlock.bodyHash).
        // The no-cert leios_cert form is the dijkstra.cddl `leios_certificate/ nil`: CBOR null
        // (0xf6), the form every real magic-164 SPO emits (encodeNullStrictMaybe) and
        // an explorer reads as has_leios_cert=false. Emitting the empty array [] (0x80) is a wire
        // divergence (#158) — explorers mis-flag it as a present cert, and a decodeNullStrictMaybe
        // decoder rejects [] as an invalid leios_certificate. Both absent forms come from
        // DijkstraBlock so the forge and the decoder agree on the shape.
        byte[] leiosCertSegment =
            leiosCertForSlot.apply(slot).orElse(DijkstraBlock.absentLeiosCertSegment());
        List<byte[]> segments =
            List.of(
                body.transactionBodies(),
                body.transactionWitnessSets(),
                body.auxiliaryDataSet(),
                body.invalidTransactions(),
                leiosCertSegment,
                legacyPerasCertSegment);
        bodyHash = DijkstraBlock.bodyHash(segments);
        bodySize = 0;
        for (byte[] seg : segments) {
          bodySize += seg.length;
        }
        legacyLeiosCertSegment = leiosCertSegment;
      } else {
        // Conway arm-7 block: the four-segment hashAlonzoTxSeq over the body's own segments.
        bodyHash = BlockForge.bodyHash(body);
        bodySize = body.size();
      }
      long maxBodySize = maxBlockBodySize.getAsLong();
      if (maxBodySize > 0 && bodySize > maxBodySize) {
        String reason =
            String.format(
                "⚒️  not forging slot %d: packed body is %d bytes but maxBlockBodySize is %d",
                slot, bodySize, maxBodySize);
        LOG.log(System.Logger.Level.WARNING, reason);
        forgeTrace.cannotForge(slot, reason);
        lastDecision = new ForgeDecision(slot, OutcomeReason.BLOCK_TOO_LARGE);
        return Optional.empty();
      }
      long tHashCert =
          System.nanoTime(); // WP3b: body_hash_or_cert = body hash + Dijkstra/cert select

      // 6. Assemble and KES-sign the header_body at the key's (now evolved) period, then the block.
      //    #167 (LX1) / #168 (LX2): on the Dijkstra path, the leios-header-mode selects the
      // 12-field
      //    Leios header_body (protocol_version + leios_certified + leios_announcement) vs the
      //    10-field one; the two extra fields are folded into these KES-signed bytes, so the header
      //    hash changes accordingly. In AUTO the network-format detector drives it (false=10-field
      //    until the network definitively moves to 12-field), so the deployed default forges
      //    byte-identical to today (Conway forges are never 12-field). Respin: leios_certified is
      //    true exactly when this block embeds the respin certificate (body element 3); field 11
      //    carries this block's own EB announcement, which a certifying block may carry too.
      byte[] headerBody =
          forgeLeiosHeader
              ? BlockForge.headerBodyV2(
                  blockNo,
                  slot,
                  parentHash,
                  issuerColdVkey,
                  vrf.verificationKey(),
                  cert,
                  bodySize,
                  bodyHash,
                  opcert,
                  protocolMajor,
                  protocolMinor,
                  respinCert.isPresent(), // leios_certified ⟺ the body carries the respin cert
                  leiosAnnouncement) // [announced_eb, size] when this RB announces an EB, else nil
              : BlockForge.headerBody(
                  blockNo,
                  slot,
                  parentHash,
                  issuerColdVkey,
                  vrf.verificationKey(),
                  cert,
                  bodySize,
                  bodyHash,
                  opcert,
                  protocolMajor,
                  protocolMinor);
      long tHeaderBody = System.nanoTime(); // WP3b: header_body = BlockForge.headerBody(...)
      byte[] header = BlockForge.forgeHeader(headerBody, kesKey, kesKeyPeriod);
      long tSign = System.nanoTime(); // WP3b: kes_sign = BlockForge.forgeHeader / Sum6Kes.sign

      // 7. The block's identity hash is Blake2b-256 over the *full* header CBOR ([header_body,
      // kes_signature]) — the same thing BlockHeader.headerHash computes and a peer's prev-hash
      // linkage expects (Praos Header.hs hashes the annotated header). Hashing only header_body
      // here
      // would keep our own chain self-consistent but trip a real node's UnexpectedPrevHash check.
      // Under W49 a Dijkstra header instead hashes body-and-signature (cardano-ledger 40ab7c15);
      // BlockHeader.headerHash makes the same distinction, so the forged hash keeps matching it.
      // Then wrap the header for ChainSync (ns8 telescope index for the forged era) and assemble
      // the
      // cardanoBlock union arm.
      byte[] hash = hashForgedHeader(header, forgeDijkstra);
      int telescopeIndex = (forgeDijkstra ? Era.DIJKSTRA : Era.CONWAY).telescopeIndex();
      byte[] ns8Header =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(telescopeIndex)
              .writeCborInCbor(header)
              .toByteArray();
      // On the wire the block is the cardanoBlock union arm — the HardFork era envelope a peer's
      // decoder expects around the era block; BlockFetch then wraps this in tag-24. For Conway it
      // is
      // [7, conway_block] (BlockView.CONWAY_BLOCK), the bare conway_block in forged.block(). For
      // pre-respin Dijkstra it is the arm-8 [8, [praos_header, 6 segments]] DijkstraBlock.encode
      // builds (decodable straight back by DijkstraBlock.decode); for the respin v2 forge it is
      // [8, [praos_header, block_body]] — the header + ONE nested 4-element body (the dijkstra.cddl
      // `block = [header, block_body]` shape BlockView.isNonSegregatedDijkstra decodes). Either way
      // forged.block() carries the bare arm-8 form.
      byte[] cardanoBlock;
      byte[] block;
      if (forgeLeiosHeader) {
        // Respin non-segwit block: splice the SAME raw body bytes the block_body_hash committed to.
        cardanoBlock =
            new CborWriter(3 + header.length + nonSegBody.length)
                .writeArrayHeader(2)
                .writeUInt(Era.DIJKSTRA.blockArm())
                .writeArrayHeader(2)
                .writeEncoded(header)
                .writeEncoded(nonSegBody)
                .toByteArray();
        block = cardanoBlock; // the arm-8 block is its own bare form
      } else if (forgeDijkstra) {
        // Splice the SAME leios_cert segment the body-hash committed to above (T2.6), so the
        // assembled
        // block's recomputed body hash matches the forged header byte-for-byte.
        cardanoBlock =
            DijkstraBlock.encode(
                header,
                body.transactionBodies(),
                body.transactionWitnessSets(),
                body.auxiliaryDataSet(),
                body.invalidTransactions(),
                legacyLeiosCertSegment,
                legacyPerasCertSegment);
        block =
            cardanoBlock; // the arm-8 block is its own bare form (DijkstraBlock.decode accepts it)
      } else {
        block = BlockForge.assembleBlock(header, body);
        cardanoBlock =
            new CborWriter(2 + block.length)
                .writeArrayHeader(2)
                .writeUInt(Era.CONWAY.blockArm())
                .writeEncoded(block)
                .toByteArray();
      }
      long tEnc = System.nanoTime();
      // ChainDB links on prevHash == tip.hash(); at genesis (no tip) any value is accepted, so a
      // zero hash stands in for the absent predecessor.
      // Genesis blocks use a zero-hash predecessor. A real block hash being all-zeros is
      // cryptographically infeasible with Blake2b-256 (2^-256 probability).
      byte[] chainDbPrev = parentHash != null ? parentHash : new byte[32];
      long[] appendSplit = new long[ChainDb.TIMED_LEN];
      long gc0 = gcCollectionNanos();
      // The block object exists. Locli's forger record is this line, including when the append
      // below refuses it. Before the I2 latch return and before addBlockTimed.
      forgeTrace.blockForged(slot, hash, blockNo, parentHash);
      // I2: at most one block per (pool, slot). This loop is one pool's, so the latch is the slot.
      if (appendedSlot == slot) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⏭️  [forge] pool=%s slot=%d refused: a block for this slot was already appended"
                    + " (I2 latch)",
                poolLabel, slot));
        lastDecision = new ForgeDecision(slot, OutcomeReason.ALREADY_APPENDED);
        forgeTrace.didntAdopt(slot, hash);
        return Optional.empty();
      }
      if (!chainDb.addBlockTimed(
          new ChainDb.Block(blockNo, slot, hash, chainDbPrev, ns8Header, cardanoBlock),
          appendSplit)) {
        lastDecision = new ForgeDecision(slot, OutcomeReason.TIP_MOVED);
        forgeTrace.didntAdopt(slot, hash);
        return Optional.empty(); // the tip moved under us (forgeSlot logs it once per slot)
      }
      // I2: latched at once, before any callback below can throw. It survives a rollback of this
      // block within the slot (nothing resets it but a later slot).
      appendedSlot = slot;
      // The announcement's EB transactions remain in the mempool. Commit only converts the
      // pre-append reservation into a canonical-announcement reservation; the certification drain
      // is
      // the sole destructive point. Every return/throw before this line reaches the finally below
      // and releases the reservation.
      long tCommit0 = System.nanoTime();
      announcementReservation.ifPresent(LeiosAnnouncement::commit);
      long commitNanos = System.nanoTime() - tCommit0;
      long gcNanos = Math.max(0L, gcCollectionNanos() - gc0);
      // Forge-stage telemetry (perf D9): attribute the slot→bytes time so a slow forge is
      // diagnosable. vrf = leader VRF eval; the old broad `kes` bucket (tSign - tVrf) is now SPLIT
      // into its seven post-VRF, pre-encode sub-stages (WP3b) — kes_evolve, forge_gate, tip_read,
      // body_build, body_hash_or_cert, header_body, kes_sign — whose sum is byte-for-byte the old
      // aggregate (StageTiming.kesNanos()); enc = block assembly + hash + era wrapping; append =
      // ChainDB add. Rare (one per led slot), so recorded in full. The vrf-cache status is set in
      // the
      // SAME breath (twin side-channel) so it pairs with this forged block.
      long tAppend = System.nanoTime();
      // #169 (Lat-1) opportunistic announce: the block is now confirmed on-chain (addBlock linked
      // it
      // to our tip above and returned true, else we returned empty), so publish the SAME ns8Header
      // +
      // cardanoBlock bytes the ChainDB stored into the lock-free fast-path buffer. A ChainSync
      // responder parked at our tip then rolls this header forward reading the volatile buffer,
      // skipping the queue behind the ChainDB append's notifyAll herd. Byte-identical to the
      // ChainDB-served header/body (same bytes). Publish AFTER the append (variant a) so nothing is
      // ever announced for a block we abandoned — there is no tip-moved retract. A few microseconds
      // off the forge thread; measured OUTSIDE the append stage so append_ms keeps its meaning.
      // AdoptedBlock carries the header estimate and is emitted before announce and push, so a
      // parked peer served from the buffer still sees the forge line first. This host does not
      // also emit AddedToCurrentChain for the hash.
      forgeTrace.blockAdopted(
          slot, hash, BlockSizeEstimate.conwayOrDijkstra(header.length, bodySize));
      PendingHeaderBuffer buf = announceBuffer;
      if (buf != null) {
        buf.publish(parentHash, slot, hash, ns8Header, cardanoBlock);
      }
      // #172 (SW-2) trusted block PUSH: offer the SAME confirmed-on-chain bytes to the push sink,
      // so
      // the producer's relay-push initiator sends this forged block down its authenticated relay
      // duplex at forge-time (cutting the first hop to ~one-way). Default NONE ⇒ no-op
      // (byte-for-byte
      // unchanged). A few microseconds off the forge thread, outside the append stage — like the
      // #169
      // publish just above.
      blockPushSink.offer(ns8Header, cardanoBlock);
      lastStageTiming =
          new StageTiming(
              tVrf - t0,
              // kes_evolve spans the split: phase A's window check + phase C's re-check/evolveTo.
              // The two halves bracket the gate, so the seven sub-buckets still telescope to
              // exactly tSign - tVrf — the kesNanos() back-compat aggregate (the CSV kes_ms
              // column) keeps its meaning, gate wait included, as before the split.
              (plan.tKesCheck() - tVrf) + (tEvolve - tGate),
              tGate - plan.tKesCheck(),
              tTip - tEvolve,
              tBody - tTip,
              tHashCert - tBody,
              tHeaderBody - tHashCert,
              tSign - tHeaderBody,
              tEnc - tSign,
              tAppend - tEnc,
              appendSplit[ChainDb.TIMED_BACKLOG],
              appendSplit[ChainDb.TIMED_MONITOR],
              appendSplit[ChainDb.TIMED_LOCKED],
              commitNanos,
              gcNanos); // side-channel
      if (appendSplit[ChainDb.TIMED_MONITOR] > MONITOR_WAIT_WARN_NANOS) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚒️  forge pool=%s slot=%d waited %.1f ms for the ChainDb monitor; holder: %s",
                poolLabel,
                slot,
                appendSplit[ChainDb.TIMED_MONITOR] / 1e6,
                java.util.Objects.requireNonNullElse(
                    chainDb.monitorHolderDescription(),
                    "none seen at entry (released or unlabelled)")));
      }
      lastVrfCacheStatus = vrfCacheStatus; // twin side-channel (paired with lastStageTiming)
      // Run-up KES warning: each block forged within KES_WARN_PERIODS of the opcert's end carries
      // the
      // notice, so the LAST blocks before expiry can't be missed (the preprod failure was a SILENT
      // expiry). keyPeriod is the relative period computed for the KES window check above.
      int periodsLeft = maxKesEvolutions - (int) keyPeriod;
      String kesWarn =
          periodsLeft <= KES_WARN_PERIODS
              ? String.format(
                  "  ⚠ KES opcert expiring in %d period(s) (~%.0f days) — rotate soon",
                  periodsLeft, periodsLeft * 1.5)
              : "";
      // #141 (P0.3 announce-first): the block is already appended + notifyAll'd, so this
      // synchronized
      // PrintStream write must leave the block-producer thread — hand it to the async drain (DIRECT
      // ⇒
      // inline when un-wired). Byte-identical output; only WHEN it prints changes.
      telemetrySink.submit(
          () ->
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "⚒️  forge pool=%s slot=%d (tip slot %d, gap %d slots) stages: vrf=%.1f"
                          + " kes=%.1f enc=%.1f append=%.1f ms"
                          + " (backlog=%.1f monitor=%.1f locked=%.1f commit=%.1f gc=%.1f)%s",
                      poolLabel,
                      slot,
                      tipSlot,
                      tipGap,
                      (tVrf - t0) / 1e6,
                      (tSign - tVrf) / 1e6,
                      (tEnc - tSign) / 1e6,
                      (tAppend - tEnc) / 1e6,
                      appendSplit[ChainDb.TIMED_BACKLOG] / 1e6,
                      appendSplit[ChainDb.TIMED_MONITOR] / 1e6,
                      appendSplit[ChainDb.TIMED_LOCKED] / 1e6,
                      commitNanos / 1e6,
                      gcNanos / 1e6,
                      kesWarn)));
      lastDecision = new ForgeDecision(slot, OutcomeReason.FORGED);
      return Optional.of(
          new Forged(
              blockNo,
              slot,
              hash,
              header,
              block,
              cardanoBlock,
              cert.output(),
              parentHash,
              bodySize,
              bodyTxs.size()));
    } finally {
      announcementReservation.ifPresent(LeiosAnnouncement::abort);
    }
  }

  /** A monitor wait above this logs a WARNING naming the slow path that held the ChainDb. */
  private static final long MONITOR_WAIT_WARN_NANOS = 100_000_000L;

  /** Cached GC beans (a handful of objects; reading them is a few volatile reads). */
  private static final java.util.List<java.lang.management.GarbageCollectorMXBean> GC_BEANS =
      java.lang.management.ManagementFactory.getGarbageCollectorMXBeans();

  /** Total JVM GC collection time so far, in nanoseconds (beans report ms; -1 = unsupported). */
  private static long gcCollectionNanos() {
    long ms = 0;
    for (java.lang.management.GarbageCollectorMXBean bean : GC_BEANS) {
      long t = bean.getCollectionTime();
      if (t > 0) {
        ms += t;
      }
    }
    return ms * 1_000_000L;
  }

  /** σ formatted as a fixed-scale decimal for the forge-decision logs (0 if denominator is 0). */
  private static String sigmaStr(Ratio sigma) {
    if (sigma.denominator().signum() == 0) {
      return "0";
    }
    return new BigDecimal(sigma.numerator())
        .divide(new BigDecimal(sigma.denominator()), 8, RoundingMode.HALF_UP)
        .toPlainString();
  }

  /**
   * The VRF leader draw as a fraction {@code leaderValue / 2^256 ∈ [0,1)} — the value compared
   * against the φ(σ) threshold. Lower ⇒ more likely to lead. For logs only (double is lossy; the
   * real verdict is {@link LeaderElection#isLeader} in exact fixed-point).
   */
  private static double leaderFraction(byte[] vrfOutput) {
    return LeaderElection.leaderValue(vrfOutput).doubleValue()
        / LeaderElection.CERT_NAT_MAX.doubleValue();
  }

  /**
   * Evolve the cached KES key <em>forward</em> from its current period to {@code targetPeriod},
   * updating the cache — the read half of the per-period evolved-key cache (KE-1).
   *
   * <p>This is a genuine no-op when {@code targetPeriod <= kesKeyPeriod}: the loop retains the
   * last-evolved key ({@link #kesKey} at {@link #kesKeyPeriod}), so a forge in the same period
   * REUSES it and performs zero {@link Sum6Kes#update} steps. When the period has advanced it steps
   * forward by exactly the delta from the cached key — never re-deriving from a base seed (which
   * would be period-many hash-chain steps). Each step forward zeroizes the spent period's secret
   * material (Sum6Kes.update), so evolution is monotonic and forward-secure; a spent (earlier)
   * period can never be re-signed. Callers must guard against {@code targetPeriod} outside the
   * opcert window BEFORE calling (a backward target would loop zero times, but the KES-window check
   * in {@link #forgeSlot}/{@link #warmKesKey} already rejects it).
   */
  private void evolveTo(int targetPeriod) {
    while (kesKeyPeriod < targetPeriod) {
      kesKey = Sum6Kes.update(kesKey, kesKeyPeriod);
      kesKeyPeriod++;
      kesEvolutions++; // telemetry: one forward hash-chain step (never a from-base re-derivation)
    }
  }

  /**
   * The cached KES key's current internal (relative) period — 0 at the opcert's issue period,
   * advancing monotonically as the loop evolves the key forward. A forge whose slot maps to this
   * period signs the cached key with no evolution. Exposed for telemetry and tests (not a secret;
   * it is the position, not the key material).
   */
  public int kesKeyPeriod() {
    return kesKeyPeriod;
  }

  /**
   * The total number of forward KES-evolution ({@link Sum6Kes#update}) steps this loop has
   * performed — telemetry that makes the cache's "no from-base re-evolution" property observable:
   * it stays constant across forges within one KES period and rises by exactly one per period
   * boundary crossed. A production node reading a non-trivial jump on the forge path would know the
   * key was not pre-warmed; a test asserts it is unchanged across same-period forges (KE-1).
   */
  public long kesEvolutions() {
    return kesEvolutions;
  }

  /**
   * #73: pre-evolve the KES key to {@code slot}'s period <em>off the forge path</em>, so the FIRST
   * forge after startup does not pay the one-time catch-up. A fresh key is generated at internal
   * period 0 (= the opcert's issue period) on every producer start; the next {@code forgeSlot}
   * would otherwise call {@link #evolveTo} for every period elapsed since the opcert was issued —
   * the ~30 ms that dominated the {@code kes} stage on a just-restarted node. Warming does exactly
   * that evolution, earlier and not on the critical path.
   *
   * <p>{@code synchronized} on the same monitor as {@link #forgeSlot}'s two synchronized phases, so
   * a concurrent leadership check or signing phase just waits out the warm-up — never a torn key.
   * The forgeable-gate consult between those phases runs with the monitor released, so a blocking
   * ENFORCE gate never stalls this warm; a warm landing inside that window is benign — it evolves
   * to the current wall slot's period, the period the forge itself targets, and the rare
   * boundary-crossing case is refused by the forge's phase-C window re-check, never mis-signed.
   * Pure forward evolution and a no-op outside the valid window {@code (kesKeyPeriod,
   * maxKesEvolutions)}: it never evolves backwards (a spent period can't be re-signed) nor to/ past
   * the opcert's end (that key can't sign there, and over-evolving would burn the remaining
   * periods). No correctness change — only timing.
   *
   * @param slot the current wall-clock slot to warm the key up to
   * @return the number of periods evolved (0 if already current or the window forbids it)
   */
  public synchronized int warmKesKey(long slot) {
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long keyPeriod = blockKesPeriod - opcert.kesPeriod();
    if (keyPeriod <= kesKeyPeriod || keyPeriod >= maxKesEvolutions) {
      return 0;
    }
    int from = kesKeyPeriod;
    evolveTo((int) keyPeriod);
    return kesKeyPeriod - from;
  }

  /** KES periods below which the opcert is flagged "expiring soon" (~1.5 days per period). */
  public static final int KES_WARN_PERIODS = 5;

  /**
   * The KES key's standing at {@code slot}: evolution periods used, how many remain in the opcert's
   * window, and whether it has expired or is about to (CONS-7). The producer logs this at boot (and
   * periodically) so a stale opcert is visible BEFORE it silently stops forging — the preprod
   * failure mode, where every led slot skipped on {@code keyPeriod ≥ maxKesEvolutions} and nothing
   * surfaced until a led slot actually hit. {@code expired} also flags a future-dated opcert
   * ({@code keyPeriod < 0}, e.g. a preprod opcert mistakenly loaded by the lower-slot preview).
   *
   * <p>{@code keyPeriod}/{@code periodsRemaining} are <b>saturating</b> reports of a {@code long}
   * computation (see {@link #kesStatus}): the flags are always computed from the exact values, so
   * an absurd period difference reads as a clamped extreme rather than wrapping into the healthy
   * window.
   */
  public record KesStatus(
      int keyPeriod, int maxPeriods, int periodsRemaining, boolean expired, boolean expiringSoon) {}

  /**
   * Compute the {@link KesStatus} for {@code slot} from the opcert's KES window.
   *
   * <p>The period arithmetic is done in {@code long}, exactly as the forge path does it — this line
   * used to narrow {@code blockKesPeriod - opcert.kesPeriod()} with an unchecked {@code (int)}
   * cast, so a wildly mis-dated opcert (a wrong-network key, a corrupt {@code kesPeriod}) could
   * wrap the difference back into {@code [0, maxKesEvolutions)} and print "opcert ok" for a key
   * that cannot sign anything. The verdicts below are therefore computed from the un-narrowed
   * values; only the reported numbers are saturated into the record's {@code int} fields
   * (telemetry, and the record's shape is public API), so a wrapped period can never masquerade as
   * a healthy one.
   */
  public KesStatus kesStatus(long slot) {
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long keyPeriod = blockKesPeriod - opcert.kesPeriod();
    long remaining = maxKesEvolutions - keyPeriod;
    boolean expired = keyPeriod < 0 || keyPeriod >= maxKesEvolutions;
    boolean expiringSoon = !expired && remaining <= KES_WARN_PERIODS;
    return new KesStatus(
        Math.clamp(keyPeriod, Integer.MIN_VALUE, Integer.MAX_VALUE),
        maxKesEvolutions,
        Math.clamp(remaining, Integer.MIN_VALUE, Integer.MAX_VALUE),
        expired,
        expiringSoon);
  }
}
