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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.TxObserver;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.GovernanceBoot.RatifySeed;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.GenesisStakeDistribution;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import com.zw3rk.bean.node.leios.LeiosVoteClosureCheck;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.perf.jfr.BlockAdoptionEvents;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.LoggingChainReader;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.node.sync.ValidationTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * cardano-bean as a <b>full node</b>: connect to the network, follow the chain into the ChainDb,
 * <b>diffuse our mempool</b> to peers (N2N TxSubmission2 provider), and serve the Node-to-Client
 * socket — so a local {@code cardano-cli} can submit a transaction through us and it reaches the
 * network, and follow our chain (LocalChainSync). The single composition root that turns the
 * separate pieces (follow loop, mempool, N2N tx-diffusion, N2C server) into one node.
 *
 * <p>Usage: {@code FullNodeMain [--network preview|preprod|mainnet] [--socket <path>]
 * [--admission-mode strict|lenient]} (defaults Preview, {@code db/<network>/node.socket}, strict).
 * The mempool is relaxed (witness-only) until a ledger snapshot is loaded; LocalChainSync serves
 * the real followed chain. The shared {@link Mempool} is the hub: N2C {@code transaction submit} →
 * admit → N2N TxSubmission2 → the network. {@code --admission-mode lenient} additionally surfaces
 * invalid submissions to an observer rather than dropping them (still never forging them).
 */
public final class FullNodeMain {

  /**
   * Default live stall before conceding an EB closure ({@code -Dcardano.bean.leios.closure
   * .stallMillis}). 45 s — chosen against {@code
   * MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS}, and long enough to outlast the transient
   * upstream miss that cost 2026-08-25 (the closure was servable again well inside a minute). 0
   * disables the stall.
   *
   * <p><b>This bounds the STALL PHASE only, not the fold.</b> The fold also spends the ordinary
   * fetch budget before it stalls — {@code CLOSURE_FETCH_ATTEMPTS} rounds of (multi-source sweep +
   * bounded await), each source serial at {@code LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS} —
   * and the σ half then runs its own await rounds afterwards. A worst-case hold on a slow
   * multi-source sweep therefore still exceeds both {@code STALL_PEER_AHEAD_RECOVERY_MILLIS} and
   * {@code ADOPT_STUCK_WINDOW_MILLIS}, and can trip a force-reconnect. That is the accepted trade:
   * a reconnect is recoverable, a body-only fold is not.
   */
  static final long DEFAULT_CLOSURE_STALL_MILLIS = 45_000L;

  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private FullNodeMain() {}

  /** Total ada supply in lovelace (45e9 ADA) — the reward calculation's {@code maxSupply}. */
  static final long MAX_LOVELACE_SUPPLY = 45_000_000_000_000_000L;

  /**
   * The stock node's {@code fixedBlockBodyOverhead}: the bytes of a block body that carry no
   * transaction, taken off {@code maxBlockBodySize} to get a block's transaction capacity
   * (ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0} {@code
   * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:174-175},
   * used by {@code txsMaxBytes} at {@code :384-394}).
   */
  static final long FIXED_BLOCK_BODY_OVERHEAD = 1024;

  /**
   * LF1: the stock node's default mempool capacity in bytes, {@code 2 × (maxBlockBodySize − 1024)}
   * — "2x the current ledger's maximum transaction capacity of a block" ({@code
   * computeMempoolCapacity}, {@code Mempool/Capacity.hs:54-82} at {@code
   * release-ouroboros-consensus-3.0.1.0}, the version cardano-node 11.0.1 builds against). On
   * today's public networks ({@code maxBlockBodySize = 90 112}) that is 178 176 bytes.
   *
   * <p>Differences from the stock node, all on the side of admitting more: bean's mempool bounds
   * bytes only, so the stock node's two other dimensions (twice {@code maxBlockExUnits} and twice
   * {@code maxRefScriptSizePerBlock}, {@code Mempool.hs:566-577, 732-747}) are not applied; bean
   * counts a transaction's own size, without the stock node's 4-byte {@code perTxOverhead}; and the
   * capacity is, since w45a, recomputed like the stock node's whenever the ledger's parameters
   * change ({@code Mempool/Impl/Common.hs:214, 439}); see {@link DynamicMempoolCapacity}.
   */
  static long stockMempoolCapacityBytes(long maxBlockBodySize) {
    // CN47 (WONTFIX_GUARD, owner ruling 2026-12-06): the reference wraps this Word32 subtraction
    // and boots with a wrapped or empty mempool. Bean keeps the fail-fast: a block body size at
    // or below the overhead is a configuration error, and booting a node whose mempool silently
    // admits nothing is not a behaviour to copy. The operator's way out is an explicit
    // --mempool-capacity-bytes.
    if (maxBlockBodySize <= FIXED_BLOCK_BODY_OVERHEAD) {
      throw new IllegalArgumentException(
          "maxBlockBodySize "
              + maxBlockBodySize
              + " leaves no room for a transaction after the "
              + FIXED_BLOCK_BODY_OVERHEAD
              + "-byte block body overhead, so the stock mempool capacity is empty — set"
              + " --mempool-capacity-bytes");
    }
    return 2L * (maxBlockBodySize - FIXED_BLOCK_BODY_OVERHEAD);
  }

  /**
   * LF1: the mempool byte budget when the operator set none — the Leios sizing ({@link
   * #leiosMempoolBytes}) for a {@code --leios} node on a Leios wire, so the testnet producer does
   * not change, else the stock node's default ({@link #stockMempoolCapacityBytes}). {@code
   * maxBlockBodySize} is read only on the stock path: on a snapshot boot it walks the snapshot.
   */
  static long defaultMempoolBytes(
      NodeConfig cfg, LeiosParams leiosParams, java.util.function.LongSupplier maxBlockBodySize) {
    if (cfg.leios() && cfg.leiosWire() != NodeConfig.LeiosWire.NONE) {
      long bytes = leiosMempoolBytes(leiosParams);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌿 mempool capacity default: %d bytes (source: upstream dynamic sizing, Leios 2 ×"
                  + " ((sizeRb %d − %d) + sizeEbTx %d), recomputed on parameter/quorum"
                  + " change; override with --mempool-capacity-bytes)",
              bytes, leiosParams.sizeRb(), FIXED_BLOCK_BODY_OVERHEAD, leiosParams.sizeEbTx()));
      return bytes;
    }
    long body = maxBlockBodySize.getAsLong();
    long bytes = stockMempoolCapacityBytes(body);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 mempool capacity default: %d bytes (source: upstream dynamic sizing, 2 ×"
                + " (maxBlockBodySize %d − %d), recomputed on parameter change)",
            bytes, body, FIXED_BLOCK_BODY_OVERHEAD));
    return bytes;
  }

  /**
   * w45a: whether the operator fixed the mempool byte budget ({@code --mempool-capacity-bytes} or
   * {@code -Dcardano.bean.mempool.bytes}). If so the budget stays fixed; otherwise it follows
   * upstream's dynamic sizing.
   */
  static boolean mempoolBytesOverridden(long cliBytes) {
    String property = System.getProperty(MEMPOOL_BYTES_PROP);
    return cliBytes > 0 || (property != null && !property.isBlank());
  }

  /**
   * LF1: the mempool byte budget in force — {@code --mempool-capacity-bytes} when given, else
   * {@code -Dcardano.bean.mempool.bytes} (its older form, {@link #overriddenMempoolBytes}), else
   * {@code defaultBytes}. Both explicit forms are rounded up to a whole number of blocks like the
   * stock node's {@code MempoolCapacityBytesOverride} ({@code Mempool/Capacity.hs:73-76}, CN48; see
   * {@link #roundUpToWholeBlocks}). Given together they must agree, rather than one silently
   * winning.
   *
   * @param cliBytes {@link NodeConfig#mempoolCapacityBytes()}, 0 when not given
   */
  static long mempoolCapacityBytes(long cliBytes, java.util.function.LongSupplier defaultBytes) {
    if (cliBytes <= 0) {
      long def = defaultBytes.getAsLong();
      return roundUpToWholeBlocks(overriddenMempoolBytes(def), def);
    }
    String property = System.getProperty(MEMPOOL_BYTES_PROP);
    if (property != null && !property.isBlank() && Long.parseLong(property.trim()) != cliBytes) {
      throw new IllegalArgumentException(
          "--mempool-capacity-bytes "
              + cliBytes
              + " disagrees with -D"
              + MEMPOOL_BYTES_PROP
              + "="
              + property.trim()
              + " — give one of them");
    }
    long def;
    try {
      def = defaultBytes.getAsLong();
    } catch (IllegalArgumentException noStockCapacity) {
      def = 0; // CN47 guard: the pparams give no block size to round to — keep the exact override
    }
    long rounded = roundUpToWholeBlocks(cliBytes, def);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 mempool capacity OVERRIDE: %d bytes requested (--mempool-capacity-bytes), %d bytes"
                + " after rounding up to whole blocks of %d: fixed, the dynamic upstream sizing is"
                + " not applied",
            cliBytes, rounded, def / 2));
    return rounded;
  }

  /**
   * CN48: round an operator capacity override up to a whole number of blocks, as the stock node
   * does ({@code Capacity.hs:73-76}: {@code MempoolCapacityBytesOverride} becomes {@code
   * ceiling(override / blockBytes)} blocks). One block's byte capacity is half the default, which
   * is two blocks' worth ({@link #stockMempoolCapacityBytes}, {@link #leiosMempoolBytes}). Returns
   * {@code override} unchanged when the block size is unknown ({@code defaultBytes <= 1}).
   */
  static long roundUpToWholeBlocks(long override, long defaultBytes) {
    long block = defaultBytes / 2;
    if (block <= 0 || override <= 0) {
      return override;
    }
    return Math.multiplyExact(Math.floorDiv(override + block - 1, block), block);
  }

  /**
   * The former Leios mempool byte budget (M9.2 P3, §7): 24,090,112 B. No longer the default for a
   * {@code --leios} node (see {@link #leiosMempoolBytes}); kept as the figure an operator may pin
   * explicitly. Linear Leios needs a mempool ≥ {@code 2·(S_RB + S_EB-tx)} so a producer can hold
   * both a Ranking Block's and its Endorser Block's transactions in flight (CIP-0164 §9); the
   * deployed magic-164 prototype pins {@code leiosMempoolSize = 24,090,112 B} ({@code
   * lode/research/leios/respin-wire-2026-07.md} §certify-rule 2). Every other node takes the stock
   * node's default ({@link #stockMempoolCapacityBytes}, LF1).
   *
   * <p>Historical: until this change it was a floor under {@link #leiosMempoolBytes}. It is now
   * only an explicit-override value (and a fixture size).
   */
  static final long LEIOS_MEMPOOL_BYTES = 24_090_112L;

  /**
   * The default Leios mempool byte budget for these protocol parameters: the Leios prototype's own
   * default, {@code 2 × (block capacity + endorser-block reservation)} = {@code 2 ×
   * ((maxBlockBodySize − 1024) + maxEndorserBlockTxsSize)}. Upstream recomputes it from the ledger
   * state ({@code Mempool/Capacity.hs:41-93}, {@code computeMempoolCapacity}: "2x what one forging
   * opportunity can take from the mempool: the current ledger's maximum transaction capacity of a
   * block plus, under Leios, of an endorser block"). On today's magic-164 parameters that is
   * 2 178 176 B. The owner ruled (b140/LF1) "default = what stock cardano-node does", so the old
   * 24 MiB floor ({@link #LEIOS_MEMPOOL_BYTES}) is no longer applied here: an operator who wants a
   * larger budget sets it explicitly ({@code --mempool-capacity-bytes} or {@code
   * -Dcardano.bean.mempool.bytes}, which win over this default). The live Leios producer on
   * darwin-2 runs exactly such an explicit override ({@code mempool.bytes=134217728}), so this
   * default does not touch it. This is the boot value; w45a recomputes it on a parameter or quorum
   * change ({@link DynamicMempoolCapacity}), with the EB reservation only while a quorum is
   * reachable.
   */
  static long leiosMempoolBytes(LeiosParams params) {
    long capacity = 2L * ((params.sizeRb() - FIXED_BLOCK_BODY_OVERHEAD) + params.sizeEbTx());
    // AD14: the same fail-fast as stockMempoolCapacityBytes (CN47). LeiosParams only requires
    // sizeRb > 0, so a genesis with 0 < sizeRb <= the block body overhead and a small EB-tx size
    // would yield a zero or negative budget, and a node whose mempool rejects every transaction.
    if (capacity <= 0) {
      throw new IllegalArgumentException(
          "Leios sizeRb "
              + params.sizeRb()
              + " and sizeEbTx "
              + params.sizeEbTx()
              + " leave no room for a transaction after the "
              + FIXED_BLOCK_BODY_OVERHEAD
              + "-byte block body overhead, so the Leios mempool capacity is empty — set"
              + " --mempool-capacity-bytes");
    }
    return capacity;
  }

  /** System property (ops/stress-test knob) that overrides the mempool byte budget. */
  static final String MEMPOOL_BYTES_PROP = "cardano.bean.mempool.bytes";

  /**
   * Resolve the mempool byte budget, honoring the {@link #MEMPOOL_BYTES_PROP} override. Returns
   * {@code pinned} when the property is unset/blank (the normal path); otherwise parses it as a
   * positive long. The older form of {@code --mempool-capacity-bytes} (LF1), kept working; see
   * {@link #mempoolCapacityBytes}.
   */
  static long overriddenMempoolBytes(long pinned) {
    String override = System.getProperty(MEMPOOL_BYTES_PROP);
    if (override == null || override.isBlank()) {
      return pinned;
    }
    long v = Long.parseLong(override.trim());
    if (v <= 0) {
      throw new IllegalArgumentException(MEMPOOL_BYTES_PROP + " must be positive, got " + v);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🧪 mempool byte budget OVERRIDE %d (was %d by default) via -D%s: fixed, the dynamic"
                + " upstream sizing is not applied",
            v, pinned, MEMPOOL_BYTES_PROP));
    return v;
  }

  /**
   * System property (ops/stress-test knob) that sets a hard tx-COUNT shed-cap on the mempool —
   * independent of, and additional to, {@link #MEMPOOL_BYTES_PROP}. Fix 2 (RCA {@code
   * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md} §6): under a sustained
   * flood the mempool reached 90,325 tx / ~20 MiB without ever tripping a 128 MiB byte cap, so
   * every {@code O(mempool)} admit/prune/revalidate pass grew unbounded with tx count, not bytes.
   */
  static final String MEMPOOL_TXCOUNT_PROP = "cardano.bean.mempool.txcount";

  /**
   * Resolve the mempool tx-count shed-cap, honoring {@link #MEMPOOL_TXCOUNT_PROP}. Returns {@code
   * 0} (disabled — unbounded by count, the unchanged pre-Fix-2 behaviour, bounded only by the byte
   * cap) when the property is unset/blank; otherwise parses it as a positive long. See {@link
   * com.zw3rk.bean.ledger.conway.Mempool#setMaxTxCount} for the shed policy (oldest non-local
   * first; a local-origin transaction is never shed to make room).
   */
  static long overriddenMempoolTxCount() {
    String override = System.getProperty(MEMPOOL_TXCOUNT_PROP);
    if (override == null || override.isBlank()) {
      return 0;
    }
    long v = Long.parseLong(override.trim());
    if (v <= 0) {
      throw new IllegalArgumentException(MEMPOOL_TXCOUNT_PROP + " must be positive, got " + v);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🧪 mempool tx-count shed-cap enabled: %d via -D%s", v, MEMPOOL_TXCOUNT_PROP));
    return v;
  }

  /**
   * System property (ops backstop) bounding how many slots a transaction may sit in the mempool
   * before the age check drops it — the escape hatch the tx-count shed-cap does not provide.
   *
   * <p>Measured on magic-164, 2026-08-29: {@link #MEMPOOL_TXCOUNT_PROP}'s shed policy evicts only
   * NON-local transactions ("a local-origin transaction is never shed to make room"). Under an
   * all-local submission flood the pool filled to its 10,000 cap with nothing but local
   * transactions, so every later admit found no eligible victim and was rejected — {@code "mempool
   * tx-count budget exceeded (10000); no non-local transaction available to shed"} at ~420/s,
   * 181,330 rejects and 0 accepts in one window. RELAYED transactions were rejected by the same
   * rule, so the node stopped accepting anything at all and stopped pulling over N2N. With {@link
   * com.zw3rk.bean.ledger.conway.Mempool#setMaxAgeSlots(long)} defaulting to 0 (disabled —
   * "keeps all") nothing aged out either: the pool sat at {@code kept=10000 dropped=0}
   * indefinitely, drainable only by the node forging its own blocks.
   *
   * <p>This wires that existing setter, which had no production caller. It is a BACKSTOP against
   * the wedge, not a fix for the shed policy itself.
   */
  static final String MEMPOOL_MAX_AGE_SLOTS_PROP = "cardano.bean.mempool.maxAgeSlots";

  /**
   * Resolve the mempool age backstop, honoring {@link #MEMPOOL_MAX_AGE_SLOTS_PROP}. Returns {@code
   * 0} (disabled — transactions never age out, the unchanged default) when the property is
   * unset/blank; otherwise parses it as a positive long. Kept default-off deliberately: enabling it
   * everywhere would silently start dropping transactions on existing deployments.
   */
  static long overriddenMempoolMaxAgeSlots() {
    String override = System.getProperty(MEMPOOL_MAX_AGE_SLOTS_PROP);
    if (override == null || override.isBlank()) {
      return 0;
    }
    long v = Long.parseLong(override.trim());
    if (v <= 0) {
      throw new IllegalArgumentException(
          MEMPOOL_MAX_AGE_SLOTS_PROP + " must be positive, got " + v);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🧪 mempool age backstop enabled: %d slots via -D%s", v, MEMPOOL_MAX_AGE_SLOTS_PROP));
    return v;
  }

  /**
   * F4 system property (opt-in admission back-pressure): when {@code true} a full mempool never
   * evicts and never refuses for space — an admission that would exceed capacity waits until
   * space frees (block drain or revalidation removal) and then re-judges. Default OFF
   * (today's evict/refuse behaviour byte for byte). Wired into the mempool at boot (see {@code
   * MempoolBoot}); the N2N ingest gate ({@link
   * com.zw3rk.bean.node.relay.MempoolTxConsumer#configuredCapacityBackpressure()}) and the
   * N2C submit path both honour it by waiting rather than shedding.
   */
  static final String MEMPOOL_CAPACITY_BACKPRESSURE_PROP =
      "cardano.bean.mempool.capacityBackpressure";

  /**
   * Resolve the F4 capacity-back-pressure flag, honoring {@link
   * #MEMPOOL_CAPACITY_BACKPRESSURE_PROP}. Returns {@code false} (today's evict/refuse behaviour,
   * byte for byte) when the property is unset/blank; otherwise parses it as a boolean. Pure
   * (no logging): the single resolver both the boot path and the per-tx N2N ingest gate call —
   * L2 — with the boot log owned by {@code MempoolBoot}.
   */
  public static boolean overriddenMempoolCapacityBackpressure() {
    String override = System.getProperty(MEMPOOL_CAPACITY_BACKPRESSURE_PROP);
    if (override == null || override.isBlank()) {
      return false;
    }
    return Boolean.parseBoolean(override.trim());
  }

  /**
   * M3 system property (back-pressure park budget): how long one parked admission waits for
   * space in total, across wakes. {@code 0} (the default: unset, blank, or explicit) means no
   * time limit — the park ends only on a wake (re-judge) or shutdown, which matches upstream's
   * blocking {@code addTxs}. Wired into the mempool at boot (see {@code MempoolBoot}); a set
   * budget ends the park with a {@code RESOURCE} reject naming the timeout.
   */
  static final String MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP =
      "cardano.bean.mempool.backpressureWaitMillis";

  /**
   * Resolve the F4 back-pressure park budget, honoring {@link
   * #MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP}. Returns {@code 0} (no time limit) when the property
   * is unset/blank or explicitly {@code 0}; otherwise parses it as millis, failing loudly on a
   * negative or non-numeric value.
   */
  static long overriddenMempoolBackpressureWaitMillis() {
    String override = System.getProperty(MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP);
    if (override == null || override.isBlank()) {
      return 0;
    }
    long v = Long.parseLong(override.trim());
    if (v < 0) {
      throw new IllegalArgumentException(
          MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP + " must be non-negative, got " + v);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🧪 mempool back-pressure park budget: %d ms via -D%s",
            v, MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP));
    return v;
  }

  /** {@code -Dcardano.bean.leios.vote.validate}: selects the vote-time closure check's mode. */
  static final String VOTE_VALIDATE_PROP = "cardano.bean.leios.vote.validate";

  /**
   * Parse {@link #VOTE_VALIDATE_PROP}: {@code off} disables the vote-time closure check entirely
   * ({@code null}); {@code enforce} selects the owner-gated {@link
   * LeiosVoteClosureCheck.Mode#ENFORCE}; anything else — unset, blank, or a typo — falls back to
   * {@link LeiosVoteClosureCheck.Mode#MONITOR}, the shipped default that can never reduce
   * participation (see {@link LeiosVoteClosureCheck}'s class doc). A mis-set flag must never fail
   * startup, so an unrecognized non-blank value is logged rather than rejected.
   */
  static LeiosVoteClosureCheck.Mode voteValidateMode(String prop) {
    if (prop == null || prop.isBlank()) {
      return LeiosVoteClosureCheck.Mode.MONITOR;
    }
    String trimmed = prop.trim();
    if ("off".equalsIgnoreCase(trimmed)) {
      return null;
    }
    if ("enforce".equalsIgnoreCase(trimmed)) {
      return LeiosVoteClosureCheck.Mode.ENFORCE;
    }
    if (!"monitor".equalsIgnoreCase(trimmed)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🗳 unrecognized -D%s=%s — falling back to monitor (never fails startup)",
              VOTE_VALIDATE_PROP, prop));
    }
    return LeiosVoteClosureCheck.Mode.MONITOR;
  }

  /** One named, failure-capable step of the ordered node shutdown (A-MED-22). */
  record ShutdownStep(String what, Runnable action) {}

  /**
   * Run the ordered shutdown steps with <b>per-step isolation</b> (A-MED-22): a failure in one step
   * is logged and can never skip the steps after it. The node's shutdown hook ran five
   * failure-capable steps unguarded, so a transient {@code persistUpTo} throw (which the periodic
   * checkpoint path explicitly guards and retries) killed the hook thread and left {@code
   * chainDb.close()}, {@code ebTxStore.close()} and {@code rawUtxo.close()} unrun — an unclean
   * ImmutableDb close, an unflushed last-k sidecar and #193 EB sidecar, and a staler resume next
   * boot. Order is preserved: the steps run exactly as listed, so the stores still close after the
   * final checkpoints.
   *
   * <p>{@code Error} is caught alongside {@code RuntimeException} deliberately — this is the last
   * code to run before the JVM exits, so even an unexpected {@code Error} in one step must not cost
   * us the remaining flushes and closes.
   *
   * @return the number of steps that failed (0 on a fully clean shutdown)
   */
  static int runIsolatedShutdownSteps(List<ShutdownStep> steps) {
    int failed = 0;
    for (ShutdownStep step : steps) {
      // Round-2 C: entry/exit with elapsed ms on every unbounded close step. On a mainnet
      // SIGINT that hangs past the 90 s checkpoint phase, the entry line without its exit names
      // the stuck close (ChainDb.close's settler close-drain included in its elapsed time).
      long startNanos = System.nanoTime();
      LOG.log(System.Logger.Level.INFO, "shutdown step starting (" + step.what() + ")");
      try {
        step.action().run();
      } catch (RuntimeException | Error e) {
        failed++;
        LOG.log(System.Logger.Level.WARNING, "shutdown step failed (" + step.what() + "): " + e);
      } finally {
        LOG.log(
            System.Logger.Level.INFO,
            "shutdown step done ("
                + step.what()
                + ") in "
                + ((System.nanoTime() - startNanos) / 1_000_000L)
                + " ms");
      }
    }
    return failed;
  }

  /**
   * The bound for one checkpoint step of the {@code node-shutdown} hook. Matches {@link
   * com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer#SHUTDOWN_WAIT}: long enough for
   * a periodic pass still folding to get out of the way, short enough that the checkpoint phase
   * cannot hold SIGINT past the grace window the way an unbounded monitor wait did after a full
   * ledger fold (180 s, then 600 s unhonoured, SIGKILL rc=137).
   */
  static final Duration SHUTDOWN_STEP_TIMEOUT = Duration.ofSeconds(30);

  /**
   * Run the ordered shutdown steps with per-step isolation <b>and</b> a per-step time bound: a step
   * that throws is counted like in {@link #runIsolatedShutdownSteps}, and a step still running past
   * {@code perStepTimeout} is interrupted, counted, and abandoned so the steps after it still run.
   * Abandoning is safe only for checkpoint steps — every checkpoint file is an atomic tmp+rename
   * publish, so a torn re-write is impossible and the bundle on disk stays the last complete one
   * (the same guarantee the ledger checkpointer's bounded wait documents). Never use this for the
   * store closes: those are durability, they run unbounded in {@link #runIsolatedShutdownSteps}.
   *
   * <p>A timed-out worker is interrupted exactly once, and the interrupt flag is its abandonment
   * signal: an interrupt does not free a worker parked on an intrinsic-monitor entry, so it lingers
   * as a daemon until the monitor frees. {@link SettledNonceCheckpointer#sealAtSettledTip} reads that
   * flag and abandons its late η write instead of rewriting the third file after the overlay/ledger
   * steps already ran past it (round-2 A). The hook thread itself never blocks past one bound, which
   * is what honours SIGINT.
   *
   * <p>Worst case against the 180 s grace (round-2 C): all six bounded steps can each take the
   * full 30 s bound — 6 × 30 s = 180 s in the pathological case where every step times out, before
   * the unbounded store closes even start. In practice the three checkpoint re-writes (seal,
   * overlay, ledger) are the ones that can take the full bound (90 s), while the signer/metrics
   * pre-steps are non-blocking stop/close calls that return at once. The unbounded store closes
   * follow: they are durability and the admitted residual risk — a mainnet SIGINT that hangs past
   * 90 s with no {@code shutdown step timed out} WARN is in the close phase (entry/exit lines from
   * {@link #runIsolatedShutdownSteps} name the stuck close), not the checkpoint phase, provided the
   * pre-steps returned at once as usual.
   *
   * @param perStepTimeout how long one step may run; must be positive.
   * @return the number of steps that failed or timed out (0 on a fully clean run).
   */
  static int runBoundedShutdownSteps(List<ShutdownStep> steps, Duration perStepTimeout) {
    if (perStepTimeout.isNegative() || perStepTimeout.isZero()) {
      throw new IllegalArgumentException("shutdown step bound must be positive");
    }
    int failed = 0;
    boolean hookInterrupted = false;
    for (ShutdownStep step : steps) {
      // Round-2 C-gap: entry line matching runIsolatedShutdownSteps, so a stuck bounded
      // step is named by its entry even when its exit never arrives.
      long stepStartNanos = System.nanoTime();
      LOG.log(System.Logger.Level.INFO, "shutdown step starting (" + step.what() + ")");
      AtomicReference<Throwable> thrown = new AtomicReference<>();
      Thread worker =
          new Thread(
              () -> {
                try {
                  step.action().run();
                } catch (RuntimeException | Error e) {
                  thrown.set(e);
                }
              },
              "shutdown-" + step.what());
      worker.setDaemon(true);
      long deadlineNanos = System.nanoTime() + perStepTimeout.toNanos();
      worker.start();
      boolean done = false;
      // Round-2 B: an interrupt of the hook thread re-joins with the REMAINING budget instead of
      // abandoning the step. The old code marked a running — or already finished — step failed on
      // the first interrupt and left the flag set so every later join threw at once.
      while (!done) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
          break;
        }
        try {
          worker.join(
              remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
          done = !worker.isAlive();
          // join returns when the worker died (done) or the remaining budget elapsed (still
          // alive: timed out). Either way the join did not throw, so there is nothing to re-join:
          // leave the loop and count below.
          break;
        } catch (InterruptedException interrupted) {
          hookInterrupted = true;
          Thread.interrupted(); // clear so the re-join below can block; re-asserted after the loop
        }
      }
      if (!done) {
        failed++;
        LOG.log(
            System.Logger.Level.WARNING,
            "shutdown step timed out ("
                + step.what()
                + ") after "
                + perStepTimeout.toMillis()
                + " ms; the stop goes on and the bundle on disk stays the last one written");
        worker.interrupt();
      } else if (thrown.get() != null) {
        failed++;
        LOG.log(
            System.Logger.Level.WARNING,
            "shutdown step failed (" + step.what() + "): " + thrown.get());
      }
      // Round-2 C-gap: exit line with elapsed ms on every bounded step, matching
      // runIsolatedShutdownSteps. Emitted for success, failure, and timeout alike (a
      // timeout already logged its WARN above); the entry without its exit names the
      // step the hook abandoned.
      LOG.log(
          System.Logger.Level.INFO,
          "shutdown step done ("
              + step.what()
              + ") in "
              + ((System.nanoTime() - stepStartNanos) / 1_000_000L)
              + " ms");
    }
    if (hookInterrupted) {
      Thread.currentThread().interrupt();
    }
    return failed;
  }

  /**
   * A passive observer for {@link AdmissionMode#LENIENT}: log every non-accepted submission (the
   * raw verdict, tx id when decodable, and reason) to stderr instead of dropping it silently. The
   * door a richer passive listener replaces with a persisting sink; the mempool still keeps these
   * txs out of the forge/diffuse set. Cheap and exception-free (the mempool ignores observer
   * failures).
   */
  static TxObserver rejectedTxLogObserver() {
    java.util.HexFormat hex = java.util.HexFormat.of();
    return obs -> {
      if (obs.verdict() != TxObserver.Verdict.ACCEPTED) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[observer] %-9s %s — %s",
                obs.verdict(),
                obs.txId().map(hex::formatHex).orElse("<undecodable>"),
                obs.reason()));
      }
    };
  }

  /**
   * True after {@link StorageStage} has attempted the locli install, before
   * {@code RelayClientWiring.startRelayClients}. Reset at the start of {@code run}. Stays true
   * when {@code BEAN_LOCLI_TRACE} is unset: that install no-ops, but the call has happened. A
   * boot test reads this at {@code onStage("serve")}, which is after that call.
   */
  static volatile boolean locliInstallAttemptedBeforeServers;

  /**
   * Forwards boot hooks. Production installs the locli emitter in {@link StorageStage}, before
   * authenticated relay clients dial; {@code onWired} calls {@link #maybeInstallLocliTrace} only
   * for a harness that never entered {@code run}, and that call no-ops while an emitter is live.
   * The harness hook runs first. When {@code BEAN_LOCLI_TRACE} is unset/blank/{@code off} the
   * install is a no-op returning {@code null}, so a default boot is behaviour-identical to the
   * former direct {@code hooks} pass-through. A harness hook that throws to unwind (the usual
   * shape) unwinds before the install, so throwing harnesses never install even with the env set.
   */
  static BootHooks tracedHooks(BootHooks hooks) {
    return new BootHooks() {
      @Override
      public void onWired(BootProbe probe) {
        hooks.onWired(probe);
        maybeInstallLocliTrace(probe);
      }

      @Override
      public void onStage(String stage) {
        hooks.onStage(stage);
      }
    };
  }

  /**
   * Env-gated locli trace install. Production calls {@link #maybeInstallLocliTrace(Mempool)} from
   * {@link StorageStage} before relay clients dial; {@code onWired} calls this overload only when
   * that has not already happened. The sink is {@code BEAN_LOCLI_TRACE}; the result is
   * {@code null} when the gate is off or an emitter is already live. Never throws: a bad sink logs
   * a warning and the boot continues without the trace, so enabling the trace can never fail
   * startup. Package-visible so the gated-off default is pinned by test.
   */
  static LocliTraceHookup.Installation maybeInstallLocliTrace(BootProbe probe) {
    return maybeInstallLocliTrace(probe == null ? null : probe.mempool());
  }

  /** As {@link #maybeInstallLocliTrace(BootProbe)} for the mempool already in hand. */
  static LocliTraceHookup.Installation maybeInstallLocliTrace(Mempool mempool) {
    try {
      return LocliTraceHookup.maybeInstall(mempool);
    } catch (java.io.IOException | RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING, "locli trace install failed, continuing without it: " + e);
      return null;
    }
  }

  public static void main(String[] args) throws Exception {
    // --help / -h as the only argument prints the registry-generated option list and exits. Any
    // other argument vector reaches NodeConfig.parse unchanged (where --help stays unknown).
    if (isHelpRequest(args)) {
      System.out.print(com.zw3rk.bean.node.cli.CliTools.NODE.helpText());
      System.exit(0);
    }
    // Timestamp every line FIRST, before anything can print (see StdioTimestamps: node.log had
    // none, so it could not be correlated with the relays' fly logs).
    StdioTimestamps.install();
    // WS78: arm the process halt. From here an unhandled failure on a node-wide thread logs one
    // FATAL line and halts the JVM with NodeFatal.EXIT_CODE, so the supervisor restarts the node.
    // Only main() arms it: run() is also driven in-process by the boot-harness tests.
    armNodeFatal(Runtime.getRuntime()::halt);
    runMain(() -> run(args, BootHooks.PRODUCTION), System::exit);
  }

  /** True for exactly {@code --help} or {@code -h} as the sole argument. */
  static boolean isHelpRequest(String[] args) {
    return args.length == 1 && (args[0].equals("--help") || args[0].equals("-h"));
  }

  /**
   * Arm the node-wide halt ({@link NodeFatal}) and register what is node-wide wherever it occurs: a
   * storage failure (WS81 item 3, {@link com.zw3rk.bean.storage.StorageFailures}), as
   * upstream's {@code consensusRethrowPolicy} shuts the node down for one even on a peer's thread
   * ({@code release-ouroboros-consensus-4.2.0.0} {@code Node/RethrowPolicy.hs:55-90}).
   * Package-visible so a test arms a recording halter through the same call {@code main} makes.
   */
  static void armNodeFatal(NodeFatal.Halter halter) {
    NodeFatal.classifyNodeWide(com.zw3rk.bean.storage.StorageFailures::isStorageFailure);
    NodeFatal.arm(halter);
  }

  /**
   * WS78: what ends {@code main}. An {@link Error} halts the node (NodeFatal). An exception is a
   * boot abort: it is logged and the JVM exits with 1, as before — but explicitly. A started
   * metrics server keeps a non-daemon thread (the JDK HttpServer dispatcher takes {@code main}'s
   * non-daemon status: JDK 25 {@code Thread.java:702}, {@code ServerImpl.java:190}), so {@code
   * main} ending alone left the JVM running with nothing to supervise
   * (logs/ws78-main-zombie-probe.log). An exception that escapes the follow has already halted the
   * node in {@link #followOnMain}.
   */
  static void runMain(FollowLoop node, java.util.function.IntConsumer exit) throws Exception {
    try {
      node.run();
    } catch (Error fatal) {
      NodeFatal.fail(Thread.currentThread().getName(), fatal);
      throw fatal;
    } catch (Exception aborted) {
      LOG.log(System.Logger.Level.ERROR, "the node stopped on an exception: " + aborted, aborted);
      exit.accept(1);
      throw aborted; // reached only when exit returns (a test)
    }
  }

  /**
   * The full node boot + follow. Extracted verbatim from {@link #main} so a test harness can drive
   * the real boot sequence via {@link BootHooks} and observe the wired {@link BootProbe} at the
   * follow seam — without starting the (blocking, network) follow loop. Production passes {@link
   * BootHooks#PRODUCTION} (a no-op), so this is behaviour-identical to the former inline {@code
   * main()}.
   */
  static void run(String[] args, BootHooks hooks) throws Exception {
    locliInstallAttemptedBeforeServers = false;
    installBootGuards();
    hooks.onStage("config");
    BootConfigStage.BootConfig bootConfig = BootConfigStage.resolve(args);
    final NodeConfig cfg = bootConfig.cfg();
    // A pruning node needs TRUST ledger checkpoints; set them before StorageStage reads them.
    HistoryRetention.implyAndLogLedgerCheckpoints(cfg.historyRetention());
    final NetworkTarget target = bootConfig.target();
    // Install before StorageStage opens relay clients; close even if boot aborts.
    // A peerless target has no host. List.of rejects null, and a null host is not an egress root.
    java.util.List<String> targetHosts =
        target.isPeerless() ? java.util.List.of() : java.util.List.of(target.host());
    try (com.zw3rk.bean.node.egress.EgressWiring egress =
        com.zw3rk.bean.node.egress.EgressWiring.start(
            com.zw3rk.bean.node.egress.EgressSettings.resolve(bootConfig.nodeConfig()),
            localRootSpecs(cfg),
            targetHosts,
            egressUncharged(cfg.leiosWire()))) {
      runWithEgress(bootConfig, hooks, egress);
    }
  }

  private static void runWithEgress(
      BootConfigStage.BootConfig bootConfig,
      BootHooks hooks,
      com.zw3rk.bean.node.egress.EgressWiring egress)
      throws Exception {
    final NodeConfig cfg = bootConfig.cfg();
    // LF1: the Dijkstra era runs only with --leios. Set before any header validator or forge loop
    // is built, so every ceiling they read is 11 without the flag and 12 with it (Era#forgeable).
    com.zw3rk.bean.network.protocols.era.Era.enableDijkstra(cfg.leios());
    final int listenPort = bootConfig.listenPort();
    final java.util.List<Path> poolKeysDirs = bootConfig.poolKeysDirs();
    final Path socket = bootConfig.socket();
    final NetworkTarget target = bootConfig.target();
    hooks.onStage("storage");
    StorageStage.BootStorage bootStorage = StorageStage.open(bootConfig);
    final ConsumerRegistry consumers = bootStorage.consumers();
    final DiffusionTracker diffusion = bootStorage.diffusion();
    final Mempool mempool = bootStorage.mempool();
    final ChainDbChainReader reader = bootStorage.reader();
    // N2N-only reader for the unauthenticated RelayServer below: on a
    // snapshot-less, unpruned (genesis-rooted) boot it answers ORIGIN for an
    // empty store, so a fresh peer can intersect at genesis and follow from
    // block 0. N2C keeps the shared strict reader (ADR-0020), and so does any
    // snapshot-based or pruned boot.
    final ChainDbChainReader n2nReader =
        bootStorage.snapshotStateBytes() == null && cfg.historyRetention() == null
            ? new ChainDbChainReader(
                bootStorage.chainDb(),
                false,
                bootStorage.announceBuffer(),
                bootStorage.tentativePipelining(),
                true)
            : reader;
    hooks.onStage("local-services");
    LocalServicesStage.LocalServices localServices =
        LocalServicesStage.start(bootConfig, bootStorage);
    final LocalStateQueryDispatcher queries = localServices.queries();
    final N2cCertRbStats n2cCertRbStats = N2cCertRbStats.exported();
    // Closed last, on every way out of the boot: see stopsTheBootOnExit.
    try (AutoCloseable bootStopped = stopsTheBootOnExit(localServices.running());
        NodeToClientServer localClient =
            new NodeToClientServer(
                socket,
                target.magic(),
                mempool,
                queries,
                reader,
                // rc-2026w44: a CertRB goes out with its certified EB's transactions inlined.
                N2cCertRbClosures.of(
                    bootStorage.chainDb(),
                    reader,
                    bootStorage.ebTxStore(),
                    localServices.certRbFoldProgress(),
                    n2cCertRbStats),
                n2cCertRbStats);
        // Stage 3 inbound: when --listen is set, accept inbound N2N peers and serve each our chain
        // (and pull their txs into the shared mempool), so the network syncs our forged blocks by
        // dialing us. A null resource is a no-op in try-with-resources (outbound-only otherwise).
        RelayServer relay =
            listenPort > 0
                ? new RelayServer(
                    listenPort,
                    target.magic(),
                    n2nReader,
                    mempool != null ? new MempoolTxConsumer(mempool) : null,
                    (base, peer) ->
                        new ConsumerTrackingChainReader(
                            new LoggingChainReader(base, peer, diffusion), peer, consumers),
                    consumers::register,
                    consumers::unregister,
                    // #63: scale the global inbound cap with the pool count so a multi-pool
                    // producer's many registered relays (all collapsed to one source IP behind the
                    // forwarder) are not squeezed out — 20 pools → 640.
                    Math.max(
                        256, Math.max(1, poolKeysDirs.size()) * RelayServer.MAX_CONNECTIONS_PER_IP),
                    // #63: when the inbound surface arrives behind a WG/SSH forwarder (one source
                    // IP), waive the per-IP eclipse cap (--inbound-forwarded).
                    cfg.inboundForwarded(),
                    cfg.expectProxyHeader())
                : null) {
      hooks.onStage("serve");
      // ZD82: armed BEFORE the socket starts accepting, so a client queued early cannot be
      // answered from the not-yet-bound (empty) ledger; ledger-backed queries wait for the bind.
      queries.ledgerBind().expect();
      ServeStage.Serving serving =
          ServeStage.start(bootConfig, bootStorage, localServices, localClient, relay);
      hooks.onStage("ledger-state");
      LedgerStage.LedgerContext ledgerContext =
          LedgerStage.build(bootConfig, bootStorage, localServices, serving);
      // w44 egress: the pool tier's address index follows the ledger's big-ledger pools.
      // S4c (fold-l0 §1.1: FullNodeMain:875 → atTip().readCore): the relay projection reads
      // the adopted tip through the LiveLedger — same tracker state, same monitor (M1).
      if (ledgerContext.ledgerStateTracker() != null) {
        final var egressTracker = ledgerContext.ledgerStateTracker();
        final var egressGate =
            com.zw3rk.bean.node.localclient.LedgerReadGate.overLive(
                ledgerContext.liveLedger()::get,
                com.zw3rk.bean.node.localclient.LedgerReadGate.over(
                    egressTracker, egressTracker::ledgerState));
        egress.startPoolRelays(
            () ->
                egressGate.read(com.zw3rk.bean.node.p2p.LedgerPeerSource::poolRelays),
            new com.zw3rk.bean.network.protocols.peerselection.SystemDnsResolver());
      }
      hooks.onStage("peer-selection");
      PeerSelectionStage.PeerSelection peerSelection =
          PeerSelectionStage.select(bootConfig, ledgerContext, relay);
      hooks.onStage("validation");
      ValidationStage.ArmedValidation armedValidation =
          ValidationStage.arm(bootConfig, bootStorage, ledgerContext, localServices);
      hooks.onStage("fold-sinks");
      FoldSinkStage.FoldSinks foldSinks =
          FoldSinkStage.build(bootConfig, bootStorage, ledgerContext, localServices);
      hooks.onStage("follow-sinks");
      FollowSinkStage.FollowSinks followSinks =
          FollowSinkStage.compose(
              bootConfig, bootStorage, ledgerContext, peerSelection, armedValidation, foldSinks);
      // HC21: past-point LocalStateQuery acquires (or their shadow) need every sink composed.
      PastPointWiring.bind(
          localServices.queries(),
          localServices.snapshotQueryState() != null
              ? localServices.snapshotQueryState()
              : localServices.chainQueryState(),
          bootStorage.reader(),
          ledgerContext.ledgerStateTracker(),
          ledgerContext.governanceTracker(),
          foldSinks.multiForkSink(),
          bootStorage.chainDb(),
          followSinks.localAdoptionSink(),
          bootConfig.securityParamK(),
          // S4c: the LiveLedger FollowSinkStage just built (read at acquire time).
          ledgerContext.liveLedger()::get);
      hooks.onStage("production");
      ProductionStage.Production production =
          ProductionStage.start(
              bootConfig,
              bootStorage,
              localServices,
              ledgerContext,
              peerSelection,
              foldSinks,
              followSinks,
              relay);
      // ZD82: stages 5 to 8 have bound what they bind (the ledger, the Leios committee schedule);
      // release the queries parked on it. A node with nothing to bind resolves here too.
      queries.ledgerBind().resolve();
      hooks.onStage("finish");
      FinishStage.finish(
          bootConfig,
          bootStorage,
          localServices,
          ledgerContext,
          peerSelection,
          foldSinks,
          followSinks,
          production,
          tracedHooks(hooks));
      hooks.onStage("follow");
      followOnMain(
          () ->
              FollowStage.follow(
                  bootConfig,
                  bootStorage,
                  localServices,
                  ledgerContext,
                  peerSelection,
                  foldSinks,
                  followSinks,
                  production),
          localServices.running()::get);
    }
  }

  /**
   * Clears {@code running} when the boot leaves {@link #runWithEgress}, by any path. Every loop the
   * boot starts runs on {@code running} (the forge loop, the σ-drift monitor, the status loops, the
   * follows). A normal return comes only after the node stopped ({@code running} is already false).
   * A boot that unwinds with an exception left it true: in production the JVM ends right after
   * ({@link #runMain} exits with 1, or {@link NodeFatal} halts), so nothing outlived it, but an
   * in-process driver kept every one of those loops running — the boot-harness JVM accumulated a
   * forge loop and a σ-drift monitor per boot (found by the t6 flake fix, {@code b4a5d9ed2}).
   */
  static AutoCloseable stopsTheBootOnExit(java.util.concurrent.atomic.AtomicBoolean running) {
    return () -> running.set(false);
  }

  /**
   * The configured peers egress treats as local roots: {@code --peers}, {@code --relay} and {@code
   * --relay-health} ({@code --target} is added by host). See {@link
   * com.zw3rk.bean.node.egress.EgressWiring}.
   */
  static java.util.List<String> localRootSpecs(NodeConfig cfg) {
    java.util.List<String> specs = new java.util.ArrayList<>(cfg.peers());
    specs.addAll(cfg.relays());
    specs.addAll(cfg.relayHealth());
    return specs;
  }

  /**
   * The protocols never charged to egress credit on this node's Leios wire: keep-alive and the
   * notifications, never the bulk fetch (whose number differs between the wires).
   */
  static java.util.Set<Integer> egressUncharged(NodeConfig.LeiosWire wire) {
    return switch (wire) {
      case DEMO -> com.zw3rk.bean.network.mux.EgressPolicy.UNCHARGED_DEMO_WIRE;
      case CIP -> com.zw3rk.bean.network.mux.EgressPolicy.UNCHARGED_CIP_WIRE;
      case NONE -> com.zw3rk.bean.network.mux.EgressPolicy.UNCHARGED_NO_LEIOS;
    };
  }

  /** Work run on {@code main}: the whole node, or its follow loop until the node stops. */
  @FunctionalInterface
  interface FollowLoop {
    void run() throws Exception;
  }

  /**
   * WS78: the follow is node-wide (multi-peer: the reconcile loop; single-peer: the only chain
   * source, which also applies blocks). It returns when the node stops; anything that escapes it
   * otherwise is unhandled by its contract, so it halts the node (NodeFatal) instead of ending
   * {@code main} while the other threads — the metrics server among them — keep the JVM up.
   */
  static void followOnMain(FollowLoop follow) throws Exception {
    try {
      follow.run();
    } catch (Throwable unhandled) {
      NodeFatal.fail(Thread.currentThread().getName() + " (follow)", unhandled);
      throw unhandled;
    }
  }

  /**
   * As {@link #followOnMain(FollowLoop)}, and a follow that RETURNS while {@code running} still
   * holds halts the node too. Every follow (multi-peer, single-peer, peerless) returns only once
   * {@code running} is false; returning earlier would end {@code main} while the metrics server's
   * non-daemon thread keeps an unsupervised JVM up with no follow (the stray-interrupt exits of
   * 2026-11-21 were exactly that). The follows now absorb a stray interrupt ({@link
   * StrayInterrupt}); this is the backstop for any other early return.
   */
  static void followOnMain(FollowLoop follow, java.util.function.BooleanSupplier running)
      throws Exception {
    followOnMain(follow);
    if (running.getAsBoolean()) {
      NodeFatal.fail(
          Thread.currentThread().getName() + " (follow)",
          new IllegalStateException("the follow returned while the node is still running"));
    }
  }

  /**
   * The governance wiring a boot assembles: seed, tracker, enactors, schedule and seeds.
   *
   * <p>Package-visible (with {@link #buildGovernance} / {@link #buildRatifyMonitor} / {@link
   * RatifySeed}) so a test can drive the real from-genesis boot wiring rather than a reconstruction
   * of it — K-ENACTSEED was a defect IN this wiring that every state-level test missed, because
   * they all fed the enacted ids to {@code LedgerState} directly.
   */
  record GovernanceWiring(
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      GovernanceTracker governanceTracker,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      EpochSchedule govEpochs,
      java.util.function.LongSupplier liveGovActionLifetime,
      VoteDelegationState seedVoteDelegation,
      RatifySeed ratifySeed) {}

  /**
   * BEAN-AR2-26: seed the mempool's phase-2 protocol major from the pparams a boot starts on (the
   * snapshot's served pparams, or the genesis version from genesis). Without it the mempool costs
   * scripts under the compiled-in PV11 until an enactment happens to reach it. Unreadable leaves
   * the default rather than guessing. Package-visible for the regression test.
   */
  static void seedMempoolProtocolMajor(Mempool mempool, int enactedMajor) {
    if (mempool != null && enactedMajor > 0) {
      mempool.setProtocolMajor(enactedMajor);
    }
  }

  /**
   * From-genesis DRep major. The same {@link ShelleyGenesis#protocolMajor()} value {@link
   * #armFromGenesisMempool} passes to {@link #seedMempoolProtocolMajor}. {@link
   * GovernanceTracker#seedProtocolMajor} does not run the major-10 migration. Call before any
   * certificate is folded. Conway genesis major 9 remains only when genesis is absent or the major
   * is not positive.
   *
   * <p>The ledger listener is attached later in {@link ValidationStage}. A seed that listener never
   * sees leaves the ledger index at 9, so this seeds that index directly.
   */
  static void seedFromGenesisDRepMajor(
      GovernanceTracker governanceTracker,
      LedgerStateTracker ledgerStateTracker,
      Optional<ShelleyGenesis> shelleyGenesis) {
    if (shelleyGenesis == null || shelleyGenesis.isEmpty()) {
      return;
    }
    int major = shelleyGenesis.get().protocolMajor();
    if (major <= 0) {
      return;
    }
    if (governanceTracker != null) {
      governanceTracker.seedProtocolMajor(major);
    }
    if (ledgerStateTracker != null) {
      ledgerStateTracker.seedDRepDelegationProtocolMajor(major);
    }
  }

  /**
   * L-RATFRZ — the constitutional committee as the monitor's own enacted chain has evolved it. The
   * seed (snapshot {@code ConwayGovState} or conway-genesis) describes the committee at the boot;
   * an enacted {@code UpdateCommittee} or {@code NoConfidence} replaces it (upstream {@code
   * Conway/Rules/Enact.hs:104-134}), and before this the recurring monitor kept tallying against
   * the boot committee for ever. Like the monitor's enacted {@code relation}, it is monitor-local:
   * it is not rolled back by a reorg (re-crossing a boundary re-applies the same outcome, which
   * leaves it unchanged) and restarts from the seed. WS48: each pulser freeze carries it ({@link
   * #membership}), and a TRUST resume puts back the one the checkpoint's freeze was taken with
   * ({@link #restore}), not the snapshot's.
   */
  static final class LiveCommittee {
    /** Adoptions kept for {@link #membersAt}: committee changes are rare (one per enactment). */
    private static final int HISTORY_LIMIT = 16;

    /** The members in force BEFORE the adoption made while folding the block at {@code slot}. */
    private record Adoption(long slot, Map<Credential, Long> before) {}

    private Map<Credential, Long> members;
    private com.zw3rk.bean.ledger.conway.Ratio quorum;
    private boolean present;

    /** Newest last. The membership changes only at an epoch boundary, when the monitor adopts. */
    private final java.util.ArrayDeque<Adoption> history = new java.util.ArrayDeque<>();

    /** The slot of the block whose fold is adopting, or -1 when none declared (no history kept). */
    private long adoptingSlot = -1L;

    /** Points before this slot are not answered by {@link #membersAt}: their adoptions dropped. */
    private long retainedFromSlot = Long.MIN_VALUE;

    /**
     * NDC-B18 fix4: the newest epoch the RATIFY monitor has entered, i.e. whose boundary work (this
     * committee's {@link #adopt} and the governance tracker's hot-key prune) is done. The members
     * and the hot keys describe a point only when its epoch is at most this. Volatile and never
     * read under the monitor's lock: admission reads it under the mempool monitor while {@code
     * RatifyMonitor.applyBlock} holds its own while it calls into the mempool.
     */
    private volatile long enteredEpoch = Long.MIN_VALUE;

    LiveCommittee(
        Map<Credential, Long> members,
        com.zw3rk.bean.ledger.conway.Ratio quorum,
        boolean present) {
      this.members = Map.copyOf(members);
      this.quorum = quorum;
      this.present = present;
    }

    /**
     * NDC fix5 (L2/R4): the first epoch whose boundary the RATIFY monitor SKIPPED (a missing prior
     * pulser, or a tally that threw) and no later tallied boundary, sidecar or rollback has
     * cleared; {@code Long.MAX_VALUE} when none. From that epoch on the members, the hot keys, the
     * proposal set and the roots may differ from the chain's, so the committee view of such a point
     * is not a committee state (see {@code CommitteeStateSource}). Volatile and never read under
     * the monitor's lock, like {@link #enteredEpoch}; the monitor is its only writer.
     */
    private volatile long staleFromEpoch = Long.MAX_VALUE;

    /** The seed of {@link #enteredEpoch()}: the last epoch the boot did NOT monitor. */
    LiveCommittee enteredEpochSeed(long bootstrapEpoch) {
      this.enteredEpoch = bootstrapEpoch;
      return this;
    }

    /** Published by the RATIFY monitor once an epoch's boundary work is done (or undone). */
    void enteredEpoch(long epoch) {
      this.enteredEpoch = epoch;
    }

    /** The newest epoch whose boundary work this committee has seen; see the field. */
    long enteredEpoch() {
      return enteredEpoch;
    }

    /** The boundary into {@code epoch} skipped its tally; see {@link #staleFromEpoch}. */
    void skipped(long epoch) {
      staleFromEpoch = Math.min(staleFromEpoch, epoch);
    }

    /** A tallied boundary (or a sidecar) at or after the stale epoch re-establishes the view. */
    void tallied(long epoch) {
      if (epoch >= staleFromEpoch) {
        staleFromEpoch = Long.MAX_VALUE;
      }
    }

    /** A rollback below the stale epoch: the re-crossing re-decides. */
    void rolledBack(long epoch) {
      if (epoch < staleFromEpoch) {
        staleFromEpoch = Long.MAX_VALUE;
      }
    }

    /** The first epoch whose boundary was skipped and not since repaired; see the field. */
    long staleFromEpoch() {
      return staleFromEpoch;
    }

    /**
     * NDC-B18: the next {@link #adopt} is made while folding the block at {@code slot} (the first
     * block of the epoch the enactment takes effect in), so {@link #membersAt} can answer for the
     * points before it. Not called: the change is applied and no history is kept.
     */
    synchronized void adoptingAt(long slot) {
      this.adoptingSlot = slot;
    }

    /**
     * NDC-B18: the members in force at {@code point}: the live ones, less every adoption made by a
     * block after it. Empty when {@code point} is older than the history kept. Monitor-local like
     * the committee itself: a reorg across a boundary does not roll the adoption back, so a point
     * on a competing branch below the adopting block gets the members before it, which is right for
     * the point and is what the branch's own fold re-derives.
     */
    synchronized Optional<Map<Credential, Long>> membersAt(
        com.zw3rk.bean.ledger.conway.LedgerPoint point) {
      if (point == null || point.slot() < retainedFromSlot) {
        return Optional.empty();
      }
      Map<Credential, Long> at = members;
      for (java.util.Iterator<Adoption> it = history.descendingIterator(); it.hasNext(); ) {
        Adoption adoption = it.next();
        if (point.slot() >= adoption.slot()) {
          break;
        }
        at = adoption.before();
      }
      return Optional.of(at);
    }

    /** Apply the committee half of an outcome's enacted actions, read from {@code gov}. */
    synchronized void adopt(GovState gov, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome o) {
      Map<Credential, Long> membersBefore = members;
      try {
        adoptEnacted(gov, o);
      } finally {
        if (adoptingSlot >= 0 && !members.equals(membersBefore)) {
          history.addLast(new Adoption(adoptingSlot, membersBefore));
          while (history.size() > HISTORY_LIMIT) {
            retainedFromSlot = Math.max(retainedFromSlot, history.removeFirst().slot());
          }
        }
        adoptingSlot = -1L;
      }
    }

    private void adoptEnacted(
        GovState gov, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome o) {
      for (com.zw3rk.bean.ledger.conway.Governance.GovActionId id : o.enactedIds()) {
        var action = gov.proposal(id).map(p -> p.action()).orElse(null);
        if (action instanceof com.zw3rk.bean.ledger.conway.Governance.GovAction.NoConfidence) {
          members = Map.of(); // ensCommittee .~ SNothing
          present = false;
        } else if (action
            instanceof com.zw3rk.bean.ledger.conway.Governance.GovAction.UpdateCommittee uc) {
          // updatedCommittee: Map.union added (current `withoutKeys` removed); from SNothing only
          // the added members.
          Map<Credential, Long> next = new java.util.LinkedHashMap<>(present ? members : Map.of());
          uc.removed().forEach(next::remove);
          uc.added().forEach(m -> next.put(m.coldCredential(), m.epoch()));
          members = Map.copyOf(next);
          quorum =
              new com.zw3rk.bean.ledger.conway.Ratio(
                  uc.quorum().numerator(), uc.quorum().denominator());
          present = true;
        }
      }
    }

    synchronized Map<Credential, Long> members() {
      return members;
    }

    /** WS48: this committee as a value, for a pulser freeze. */
    synchronized CommitteeMembership membership() {
      return new CommitteeMembership(members, quorum, present);
    }

    /** WS48: a TRUST resume puts back the committee the checkpoint's freeze was taken with. */
    synchronized void restore(CommitteeMembership committee) {
      members = Map.copyOf(committee.members());
      quorum = committee.quorum();
      present = committee.present();
      history
          .clear(); // the adoptions of the state this replaces say nothing about the restored one
      staleFromEpoch = Long.MAX_VALUE; // an exact committee from a sidecar repairs a skipped one
    }

    synchronized com.zw3rk.bean.ledger.conway.Ratio quorum() {
      return quorum;
    }

    synchronized boolean present() {
      return present;
    }
  }

  /**
   * Fail-loud boot guards installed before any config is parsed: a default uncaught-exception
   * handler (F1 — no thread dies silently) and the libsodium Ed25519 requirement (CRY-1/POOLCRY-1 —
   * refuse to run on the BouncyCastle accept set). Extracted verbatim from the boot sequence
   * (GOD-2); behaviour-identical.
   */
  private static void installBootGuards() {
    // F1 backstop: no thread should die silently. Per-protocol responders end cleanly on their own
    // (see Responders.endOnViolation), but a default handler guarantees that ANY unexpected
    // uncaught exception on ANY thread — a virtual mini-protocol thread, an accept loop — is at
    // least logged rather than vanishing without a trace.
    Thread.setDefaultUncaughtExceptionHandler(
        (t, e) ->
            System.err.printf(
                "[uncaught] thread %s died: %s%n",
                t.getName(),
                e.getMessage() != null
                    ? e.getClass().getName() + ": " + e.getMessage()
                    : e.toString()));
    NativeCrypto
        .requireLibsodiumEd25519(); // match cardano-node's Ed25519 accept set (CRY-1/POOLCRY-1)
    // Install the libsodium Blake2b before anything hashes: Blake2b latches its backend on first
    // use, so a later install would be ignored. Byte-identical to BouncyCastle, only faster, so
    // falling back is safe (installLibsodiumBlake2b logs the cause).
    boolean sodiumBlake2b = NativeCrypto.installLibsodiumBlake2b();
    LOG.log(
        sodiumBlake2b ? System.Logger.Level.INFO : System.Logger.Level.WARNING,
        sodiumBlake2b
            ? "Blake2b: libsodium backend installed"
            : "Blake2b: libsodium unavailable, using BouncyCastle fallback");
    // Arm the VRF and Leios BLS seams from the composition root (ADR-0008), the way Ed25519 and
    // Blake2b are armed. Best-effort on purpose: the facades would otherwise discover the same
    // backends on first use, so this only makes the choice explicit and moves any load failure to
    // startup instead of the first header. Neither has a pure-JVM fallback, so a failure here is
    // logged and then surfaces as an actionable error at the first VRF/BLS operation.
    NativeCrypto.installLibsodiumVrf();
    NativeCrypto.installLibsodiumBls();
    // Default-off from-genesis validation-cost split: when armed with
    // -Dcardano.bean.validation.timers=true, every header the follow path validates attributes
    // its VRF/KES/opcert/leader sub-checks to the timers' hdr.* phases. Off, setProbe(null) leaves
    // the validator paying one volatile read per header and no clock.
    HeaderValidator.setProbe(ValidationTimers.fromSystemProperty().headerProbe());
  }

  /**
   * Fail-closed integrity gate for the persisted last-k volatile suffix. The sidecar is local but
   * unauthenticated by consensus: bind every claimed store field to the decoded header, its exact
   * parent, and the body commitment before ChainDb publishes any recovered record.
   */
  static boolean validateRecoveredVolatileBlock(
      ImmutableDb.StoredBlock block, byte[] expectedParentHash) {
    // A decoder's refusal propagates: the reload logs its reason (WS77, as for the settled store).
    BlockHeader header = BlockHeader.decode(block.header());
    if (!header.isParsed()
        || header.blockNo() != block.blockNo()
        || header.slot() != block.slotNo()
        || !Arrays.equals(header.headerHash(), block.hash())
        || !Arrays.equals(header.prevHash(), expectedParentHash)) {
      return false;
    }
    FetchedBlockVerifier.verify(block.body(), header, Point.at(block.slotNo(), block.hash()));
    return true;
  }

  /**
   * Content integrity for one settled block read back from the {@link ImmutableDb} (S-IMM-CRC).
   *
   * <p>The settled store's framing carries no CRC and its index's stored hash was never checked
   * against the bytes it named, so a media-decay / torn-write bit flip inside a settled body was
   * served verbatim — folded into the live UTxO by {@link SettledSinkReplay} on restart, flushed
   * into a run, served over N2C, spent by the producer. This is the era-aware binding that closes
   * it, the settled-store sibling of {@link #validateRecoveredVolatileBlock}: it re-derives the
   * block's identity from the stored header and then runs the shared {@link FetchedBlockVerifier},
   * whose {@code block_body_hash} check is what actually covers the <em>body</em> — {@code
   * blake2b-256(header)} alone would not.
   *
   * <p>No parent-hash argument, unlike the volatile validator: the settled store's own open-time
   * scan already enforces contiguous block numbers, and a read serves one block in isolation with
   * no chain context to hand in.
   *
   * <p><b>Unparsed eras pass.</b> A from-genesis store holds Byron history, whose header is not
   * Praos-shaped, so no identity can be recomputed for it here and refusing would make every
   * pre-Shelley block unreadable. Those records keep the pre-fix posture (served as found); the
   * check covers Conway and Dijkstra, i.e. everything the store has written since Shelley.
   */
  /**
   * Content integrity for one settled header read back from the {@link ImmutableDb} (T100,
   * S3-R7-C1).
   *
   * <p>The header doors ({@code getHeader}, {@code nextHeader}, {@code atNumberHeader}, {@code
   * tipHeader}) used to serve the stored header bytes without binding them to the identity the
   * index names them under. This is the header-only sibling of {@link #verifySettledBlockContent}:
   * it re-derives the header's identity (block number, slot, header hash) from the decoded header.
   * Unparsed eras pass, as for bodies — Byron history carries no recomputable identity here.
   */
  static boolean verifySettledHeaderContent(ImmutableDb.StoredHeader block) {
    // A refusal by the decoder propagates: the store wraps it (WS77).
    BlockHeader header = BlockHeader.decode(block.header());
    if (!header.isParsed()) {
      return true; // Byron and other non-Praos eras carry no recomputable identity here
    }
    return header.blockNo() == block.blockNo()
        && header.slot() == block.slotNo()
        && Arrays.equals(header.headerHash(), block.hash());
  }

  /**
   * The production settled-store verifier: block and header content binding plus (CN68) the
   * chain-linkage check a scanning open runs through {@link SettledHeaderLinkage}.
   */
  static ImmutableDb.SettledContentVerifier settledContentVerifier() {
    return new ImmutableDb.SettledContentVerifier() {
      @Override
      public boolean verify(ImmutableDb.StoredBlock block) {
        return FullNodeMain.verifySettledBlockContent(block);
      }

      @Override
      public boolean verifyHeader(ImmutableDb.StoredHeader header) {
        return FullNodeMain.verifySettledHeaderContent(header);
      }

      @Override
      public boolean linksHeaders() {
        return true;
      }

      @Override
      public byte[] parentHashOf(byte[] header) {
        return SettledHeaderLinkage.parentHashOf(header);
      }
    };
  }

  static boolean verifySettledBlockContent(ImmutableDb.StoredBlock block) {
    // A refusal by a decoder propagates: the store wraps it, so the operator reads the decoder's
    // reason, not only "refused" (WS77). An earlier build may have stored a block this build's
    // decoder refuses (WS75-REVIEW F6).
    BlockHeader header = BlockHeader.decode(block.header());
    if (!header.isParsed()) {
      return true; // Byron and other non-Praos eras carry no recomputable identity here
    }
    if (header.blockNo() != block.blockNo()
        || header.slot() != block.slotNo()
        || !Arrays.equals(header.headerHash(), block.hash())) {
      return false;
    }
    FetchedBlockVerifier.verify(block.body(), header, Point.at(block.slotNo(), block.hash()));
    return true;
  }

  /**
   * Open the production chain store against the verified snapshot/origin parent.
   *
   * <p>This is the startup wiring seam used directly by {@link #main}. The bootstrap parent is
   * derived before {@link ChainDb} construction because that constructor reloads the durable
   * volatile suffix immediately. Supplying it later cannot safely recover a non-origin snapshot
   * suffix when the immutable store is still empty.
   *
   * @param securityParamK this network's Ouroboros k ({@link SecurityParam}) — the store's
   *     deep-rollback guard, and bean's only structural enforcement of the common-prefix bound
   */
  static ChainDb openChainDb(
      Path dbDir,
      String immutableChunk,
      NetworkTarget target,
      SnapshotBundleLoader.Bundle snapshot,
      boolean enforceExactChainExtensions,
      int securityParamK) {
    return openChainDb(
        dbDir,
        immutableChunk,
        target,
        snapshot,
        enforceExactChainExtensions,
        securityParamK,
        java.util.OptionalLong.empty());
  }

  /**
   * As above, sealing {@code epochs}-unit chunks on the loaded Shelley genesis' {@code epochLength}
   * when present (ZD104 follow-up); the per-magic table is the no-genesis fallback.
   */
  static ChainDb openChainDb(
      Path dbDir,
      String immutableChunk,
      NetworkTarget target,
      SnapshotBundleLoader.Bundle snapshot,
      boolean enforceExactChainExtensions,
      int securityParamK,
      java.util.OptionalLong genesisEpochLength) {
    java.util.Objects.requireNonNull(snapshot, "snapshot");
    SnapshotLoader.ChainTip snapshotChainTip =
        snapshot.stateBytes() == null ? null : SnapshotLoader.loadChainTip(snapshot.stateBytes());
    ChainExtension.Parent bootstrapParent =
        snapshotChainTip == null
            ? new ChainExtension.Parent(-1L, -1L, new byte[0])
            : new ChainExtension.Parent(
                snapshotChainTip.blockNo(),
                snapshotChainTip.point().slot(),
                snapshotChainTip.point().hash());
    ChainDb chainDb =
        new ChainDb(
            new ImmutableDb(
                dbDir.resolve("immutable"),
                HistoryRetention.sealPolicy(immutableChunk, target, genesisEpochLength),
                settledContentVerifier()),
            securityParamK,
            dbDir.resolve("volatile-fragment"),
            FullNodeMain::validateRecoveredVolatileBlock,
            bootstrapParent,
            enforceExactChainExtensions,
            NodeFatal.HANDLER); // WS78: the settler and the syncer are node-wide
    // The adoption seam: every path that adopts a block (single-/multi-peer follow, the settled
    // catch-up stage, fork switches, the forge) ends in this store, so bean.block.Adopted — and
    // with it bean_blocks_adopted_total / bean_last_adopted_slot — is emitted here, once per
    // block. Installed after construction: recovering the volatile suffix adopts nothing.
    chainDb.adoptionObserver(BlockAdoptionEvents.observer(target.magic()));
    return chainDb;
  }

  /**
   * Whether a persisted {@link PraosNonceCheckpoint} may seed this resume (#78) — extracted as a
   * pure, unit-testable seam over {@link ChainDb} so the honour predicate can be regression-tested
   * without a live node/db.
   *
   * <p>The checkpoint <em>carries</em> the settled η/epoch/op-cert state at its point by design
   * ({@link PraosNonceCheckpoint}), decoupling the resume η from the snapshot. So it is honoured
   * whenever it is on our chain and <b>not ahead of our tip</b> — <em>without</em> requiring {@link
   * ChainDb#get} to resolve the checkpoint's own block. On a resume the volatile fragment is empty
   * and {@code get} is an exact-hash lookup across the volatile+immutable stores; a checkpoint
   * at/just-behind the settled frontier (or below a history-retention floor) is not always
   * individually retrievable, yet its η is exactly the settled η the follow needs. The earlier
   * {@code get}-only filter discarded it — the resume then fell back to the snapshot and re-derived
   * a wrong η that VRF-false-rejects the canonical tip and wedges the follow (Bug B: #78's own
   * fast-path defeated).
   *
   * <p>Rejected: an empty store, and a checkpoint ahead of our tip (a stale sidecar for a
   * wiped/rolled-back store — never seed a phantom point). NB the network {@code findIntersect}
   * cannot substitute for the not-ahead check here: it is itself an exact-hash {@code get}, so it
   * would re-introduce the very discard we are removing.
   */
  static Optional<PraosNonceCheckpoint> resumableCheckpoint(
      ChainDb chainDb, PraosNonceCheckpoint checkpoint) {
    Optional<ImmutableDb.StoredBlock> tip = chainDb.tip();
    if (tip.isEmpty() || checkpoint.slot() > tip.get().slotNo()) {
      return Optional.empty(); // empty store, or the checkpoint is ahead of our tip → not resumable
    }
    // Definitive on-chain confirmation when the block is individually retrievable (a warm restart,
    // or the block still in range): its hash resolving proves it is on our chain.
    if (chainDb.get(checkpoint.hash()).isPresent()) {
      return Optional.of(checkpoint);
    }
    // Not individually retrievable — the resume case #78 targets. Honour it iff it lies within our
    // durable, never-rolled-back settled history (slot ≤ the settled tip): a checkpoint we wrote at
    // a settled point is trustworthy there, and its η is the settled η, so seed from it rather than
    // re-derive from the snapshot over a multi-epoch gap.
    return chainDb
        .settledTip()
        .filter(st -> checkpoint.slot() <= st.slotNo())
        .map(st -> checkpoint);
  }

  /**
   * Whether a {@link PraosNonceCheckpoint}'s carried state corresponds to the point it names — the
   * invariant {@link PeerHeaderValidator#fastForwardThrough} assumes of its seed, checked the one
   * way a checkpoint can be checked against itself: the epoch it records must be the epoch its slot
   * falls in.
   *
   * <p>The P4a outage was exactly this pairing broken. {@link SettledNonceCheckpointer} advanced
   * its cursor over every settled block but folded only Conway ones, so on the Dijkstra magic-164
   * chain it wrote "slot 2666222 (epoch 3)" for a slot in epoch 30; validators seeded from it
   * evolved η off a 27-epoch-stale base and rejected every header the network served
   * (HEADER_CRYPTO). The writer now folds every parsed era, but a poisoned file written by an
   * earlier bundle survives on disk — so refuse it at the read side too and fall back loudly.
   */
  static boolean checkpointStateMatchesPoint(
      EpochSchedule epochs, PraosNonceCheckpoint checkpoint) {
    return checkpoint.epoch() == epochs.epochOf(checkpoint.slot());
  }

  /**
   * The epoch schedule the follow path's per-peer {@link PeerHeaderValidator}s evolve η on —
   * extracted as a pure seam so the one decision that wedged the 2026-08-07 magic-164 respin is
   * unit-testable without standing up a node.
   *
   * <p>On a snapshot-less net the schedule MUST come from the loaded {@code shelley-genesis},
   * exactly like the forge seed (ProducerWiring {@code forgeEpochs}) and the leadership emitter
   * ({@code scheduleEpochs}). {@link EpochSchedule#forNetwork}'s named {@code leios} case is a
   * fixed table entry; a {@code create-testnet-data} net re-spins with a NEW {@code epochLength}
   * (the respin moved it 86400 → 21600), and a stale length puts every epoch boundary in the wrong
   * place. The symptom is exact and total: epoch 0 validates and adopts, then EVERY header from the
   * first slot of epoch 1 fails VRF, because η is never rolled at the real boundary — the follow
   * adopts to slot 21599 and stalls forever at 21601 ({@code HEADER_CRYPTO … failed
   * KES/VRF/op-cert}).
   *
   * <p>The guard is an AND: without a from-genesis seed (or without a loaded genesis) a named
   * network resolves through {@link EpochSchedule#forNetwork} unchanged, so preprod/preview/mainnet
   * keep their per-magic anchors (which carry a Byron prefix {@code fromGenesis} cannot express).
   *
   * <p><b>BEAN-ADR-20260817-18.</b> The guard keys off the boot mode, so nothing stopped a
   * snapshot-less producer on a <b>Byron-era</b> named network from taking the from-genesis branch:
   * {@code fromGenesis(432_000)} would answer {@code epochOf(4_492_800) = 10} where mainnet's real
   * schedule answers 208, η would never roll at a real boundary, and every followed header would
   * fail VRF. No launcher does this — the producer launchers live in the operations repository and
   * the Leios one runs {@code --network leios}, which has no Byron prefix — but nothing in {@code
   * NodeConfig} rejects the combination either, so it is reachable from the command line.
   *
   * <p>It is fixed here by <b>failing closed</b>, not by flipping this branch onto {@code
   * forNetwork}. A from-genesis boot has no Byron-prefix representation <em>anywhere</em>: {@code
   * FromGenesisEpochNonce}, the leadership emitter's {@code scheduleEpochs}, and {@code
   * ProducerWiring}'s {@code forgeEpochs} all derive {@code fromGenesis(epochLength)} under the
   * same guard. Sending only the follow path to the per-magic table would put the follow validators
   * on a different schedule from the chain the producer forges — reinstating exactly the
   * follow/forge skew {@code 8a19231de} removed. Refusing the boot keeps the two in agreement and
   * turns an unelectable node into a startup error. An <b>unrecognised</b> network name is
   * unaffected: it has no named anchor to contradict the genesis, and this seam must not introduce
   * a new crash for it — unless the genesis magic is public (see {@link
   * #refuseUnknownLabelOnPublicMagic}), which marks the label a mistyped public network name.
   */
  static EpochSchedule followEpochSchedule(
      boolean fromGenesisSeedPresent, Optional<ShelleyGenesis> shelleyGenesis, String network) {
    if (fromGenesisSeedPresent && shelleyGenesis.isPresent()) {
      requireNoByronPrefixForFromGenesis(network);
      refuseUnknownLabelOnPublicMagic(network, shelleyGenesis.get());
      return EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength());
    }
    if (shelleyGenesis.isPresent()) {
      try {
        return EpochSchedule.forNetwork(network);
      } catch (IllegalArgumentException unnamedNetwork) {
        // Custom (workbench) label with a loaded genesis and no named anchor to contradict it:
        // derive the schedule from the genesis, same as the from-genesis branch above. Named
        // networks keep the per-magic table. (No Byron-prefix guard is needed here: an
        // unrecognised label has no named anchor, so there is nothing to contradict.)
        refuseUnknownLabelOnPublicMagic(network, shelleyGenesis.get());
        return EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength());
      }
    }
    return EpochSchedule.forNetwork(network);
  }

  /**
   * Whether a loaded shelley genesis replaces the named-network clock. {@code --network leios} is a
   * create-testnet-data name whose table entries ({@link SlotTime#forNetwork}, {@link
   * EpochSchedule#forNetwork}, {@link ForecastHorizon.EraParams#LEIOS}) pin one respin and go stale
   * on the next. An unrecognised name has no table entry. Preview, preprod and mainnet keep the
   * table: their Byron prefix, where they have one, is not in the genesis.
   */
  static boolean genesisClockOverridesNamedTable(String network) {
    if ("leios".equals(network)) {
      return true;
    }
    try {
      EpochSchedule.forNetwork(network);
      return false;
    } catch (IllegalArgumentException unnamed) {
      return true;
    }
  }

  /**
   * The epoch schedule a boot should judge with. A snapshot-less boot derives it from the genesis
   * ({@link #followEpochSchedule}). A snapshot boot keeps the per-magic table, except {@code leios}
   * and any unnamed net, whose table cannot track a respin.
   */
  static EpochSchedule bootEpochSchedule(
      boolean snapshotPresent, Optional<ShelleyGenesis> shelleyGenesis, String network) {
    if (snapshotPresent && shelleyGenesis.isPresent() && genesisClockOverridesNamedTable(network)) {
      // The genesis clock path skips the schedule seam below, so the typo-label guard must run
      // here too: otherwise a snapshot boot on a mistyped public label reaches the overlay on a
      // Byron-prefix-less schedule before any seam refusal can fire.
      refuseUnknownLabelOnPublicMagic(network, shelleyGenesis.get());
      return EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength());
    }
    return followEpochSchedule(
        !snapshotPresent && shelleyGenesis.isPresent(), shelleyGenesis, network);
  }

  /**
   * Forecast-horizon era parameters for a Shelley-from-genesis net: epoch size and {@code
   * ceiling(3k/f)} from the loaded genesis. {@link ForecastHorizon.EraParams#LEIOS} stays the named
   * fallback ({@code epochLength 21600}, stability {@code 6480}) for a boot with no genesis.
   */
  static ForecastHorizon.EraParams eraParamsFromGenesis(ShelleyGenesis genesis) {
    return ForecastHorizon.EraParams.fromSecurityParam(
        0L, 0L, genesis.epochLength(), genesis.securityParam(), genesis.activeSlotCoeffRatio());
  }

  /**
   * The from-genesis {@link SlotTime}: genesis {@code systemStart}, Shelley from slot 0, the
   * genesis slot length, and {@link #eraParamsFromGenesis}. Not {@code
   * SlotTime.forNetwork("leios")} (system start {@code 2026-09-07}, era parameters of the
   * 21600-slot respin).
   */
  static SlotTime slotTimeFromGenesis(ShelleyGenesis genesis) {
    long slotMs = genesis.slotLengthMillis();
    if (slotMs <= 0L) {
      throw new IllegalArgumentException(
          "shelley-genesis slotLength must be positive, got " + genesis.slotLengthSeconds());
    }
    return new SlotTime(
        genesis.systemStartInstant().toEpochMilli(),
        0L,
        SlotTime.BYRON_SLOT_MS,
        slotMs,
        null,
        eraParamsFromGenesis(genesis));
  }

  /**
   * Refuse to derive a schedule for an unrecognised label paired with a public Cardano magic —
   * that combination is a mistyped public network name (e.g. {@code mainet} with the mainnet
   * genesis), never a workbench devnet (those use non-public magics). Deriving a Byron-prefix-less
   * schedule for it would silently boot the wrong posture instead of refusing fail-closed. Known
   * labels and non-public magics pass through untouched.
   */
  static void refuseUnknownLabelOnPublicMagic(String network, ShelleyGenesis genesis) {
    if (isUnknownNetwork(network) && NetworkTarget.isPublicCardanoMagic(genesis.networkMagic())) {
      throw new IllegalArgumentException(
          NetworkTarget.unknownLabelOnPublicMagicMessage(network, genesis.networkMagic()));
    }
  }

  /** Whether {@code network} names no schedule in the per-magic table. */
  private static boolean isUnknownNetwork(String network) {
    try {
      EpochSchedule.forNetwork(network);
      return false;
    } catch (IllegalArgumentException unknownLabel) {
      return true;
    }
  }

  /**
   * Refuse a from-genesis boot on a network whose own schedule carries a Byron prefix — the one
   * shape {@link EpochSchedule#fromGenesis} cannot express (BEAN-ADR-20260817-18). Unknown network
   * names have no anchor to contradict and pass through untouched.
   */
  private static void requireNoByronPrefixForFromGenesis(String network) {
    final EpochSchedule named;
    try {
      named = EpochSchedule.forNetwork(network);
    } catch (IllegalArgumentException unnamedNetwork) {
      return; // a create-testnet-data devnet with no per-magic anchor: nothing to contradict
    }
    if (named.hasByronPrefix()) {
      throw new IllegalStateException(
          "refusing a from-genesis boot on "
              + network
              + ": its schedule has a Byron prefix (Shelley starts at slot "
              + named.shelleyFirstSlot()
              + " = epoch "
              + named.shelleyFirstEpoch()
              + ") which the genesis-derived schedule cannot express, so every epoch boundary — and"
              + " therefore η and every followed header's VRF — would land in the wrong place."
              + " Boot it with --snapshot instead of --shelley-genesis");
    }
  }

  /**
   * The 1-second {@link SlotClock} anchor (UTC) for the networks bean forges on, chosen so a single
   * linear 1s segment yields the <em>absolute</em> Praos slot for the current (Shelley-onward) era.
   *
   * <p>Preview is Shelley-from-genesis, so its anchor is the genuine genesis (2022-10-25 = slot 0).
   * Preprod, like mainnet, has a <b>Byron prefix</b> (4 Byron epochs = 86,400 slots at 20s) before
   * Shelley, so its Shelley transition (2022-06-21) is absolute slot 86,400, not 0. This clock has
   * no Byron segment, so we anchor it 86,400 seconds (= the 86,400 prefix slots × 1s = exactly one
   * day) <em>earlier</em>, at 2022-06-20, making {@code slotAt(2022-06-21) == 86,400} and every
   * Shelley-era wall-clock slot the true absolute slot — matching {@link
   * com.zw3rk.bean.ledger.conway.SlotTime#forNetwork} (preprod shelleyFirstSlot=86,400) and
   * {@code EpochSchedule}. (A virtual pre-Shelley anchor, NOT preprod's real genesis 2022-06-01;
   * valid only for slots ≥ 86,400, which is all the forge/mempool/leadership loops ever evaluate.)
   * Mainnet folds its 208-epoch Byron prefix (208 × 21,600 = 4,492,800 slots at 20s) the same way:
   * the Shelley transition 2020-07-29T21:44:51Z (posix 1,596,059,091) is absolute slot 4,492,800,
   * so the virtual anchor is 1,596,059,091 − 4,492,800 = 1,591,566,291 (2020-06-07T21:44:51Z).
   * Unknown networks stay empty and keep the tip-slot fallback. See {@code
   * Regression_preprod_byron_slot_offset} and {@code Regression_mainnet_byron_slot_offset} (the
   * latter pins the anchor to a real cncli leadership schedule).
   */
  public static Optional<Instant> networkSystemStart(long magic) {
    return switch ((int) magic) {
      case 1 ->
          // Preprod: Shelley transition (2022-06-21 = abs slot 86,400) back-dated by the 86,400
          // Byron-prefix slots (× 1s = 1 day) so the linear 1s clock reports the absolute slot.
          Optional.of(LocalDate.of(2022, 6, 20).atStartOfDay(ZoneOffset.UTC).toInstant());
      case 2 ->
          Optional.of(
              LocalDate.of(2022, 10, 25).atStartOfDay(ZoneOffset.UTC).toInstant()); // Preview
      case 764_824_073 ->
          // Mainnet: Shelley transition (2020-07-29T21:44:51Z = abs slot 4,492,800) back-dated by
          // the 4,492,800 Byron-prefix slots (× 1s) so the linear 1s clock reports the absolute
          // slot. Valid for all Shelley-era slots — all the forge/mempool/leadership loops ever
          // evaluate — matching SlotTime.forNetwork("mainnet") and EpochSchedule.
          Optional.of(Instant.ofEpochSecond(1_591_566_291L));
      default -> Optional.empty(); // unknown networks: tip-slot fallback
    };
  }

  /**
   * As {@link #networkSystemStart(long)} but consulting a loaded {@code shelley-genesis.json}'s
   * {@code systemStart} for networks the magic table does NOT know — so a snapshot-less {@code
   * create-testnet-data} net (e.g. the magic-164 Leios devnet) gets its slot-0 wall-clock from the
   * genesis (T1.5 #51 — blocker 1); such nets run 1-second slots from genesis (no Byron prefix), so
   * the linear {@link SlotClock} mapping is exact. For the named public networks the table is
   * authoritative and the genesis must NOT override it: a <em>real</em> mainnet/preprod genesis
   * carries the Byron-era {@code systemStart} (mainnet: 2017-09-23), which fed into a 1s clock
   * would mis-map every Shelley slot by the 19s-per-Byron-slot difference. See {@code
   * MainnetSystemStartGuardTest}.
   */
  static Optional<Instant> networkSystemStart(long magic, Optional<ShelleyGenesis> genesis) {
    return networkSystemStart(magic).or(() -> genesis.map(ShelleyGenesis::systemStartInstant));
  }

  /**
   * SPO voting stake for the pulser: {@code ssStakeMarkPoolDistr} of the mark, served as the
   * distribution for {@code currentEpoch + 1}. That mark is the end-of-previous-epoch snapshot
   * (Conway freezes it before deposit returns; Dijkstra W36 freezes it after). Not the live UTxO,
   * and not the leader-schedule {@code set}. Keyed by {@code Credential.keyHash} to match the
   * snapshot's {@code poolStakes} keying. Empty when no snapshot is seeded.
   */
  static Map<Credential, Long> spoVotingPoolStakes(LedgerStateTracker tracker) {
    long current = tracker.ledgerState().currentEpoch();
    Optional<PoolDistribution> mark = tracker.poolDistributionForEpoch(current + 1);
    Optional<PoolDistribution> dist =
        mark.isPresent() ? mark : tracker.poolDistributionForEpoch(current);
    return dist.map(FullNodeMain::poolStakeMap).orElseGet(Map::of);
  }

  private static Map<Credential, Long> poolStakeMap(PoolDistribution pd) {
    Map<Credential, Long> m = new HashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      m.put(Credential.keyHash(p.poolId()), p.totalStake());
    }
    return m;
  }

  /**
   * WP6: arm a snapshot-less (from-genesis) node's mempool with full phase-1 validation — the
   * genesis-seeded {@link com.zw3rk.bean.ledger.conway.ProtocolParams} over the live folded
   * UTxO view, with {@link SlotTime} anchored at the loaded genesis {@code systemStart} (1 s slots,
   * no Byron prefix — the Leios-net shape). Public for the regression test (the regression package
   * sits outside this one); a no-op returning {@code false} when any collaborator is missing.
   */
  public static boolean armFromGenesisMempool(
      Mempool mempool,
      java.util.Map<
              com.zw3rk.bean.ledger.conway.Transaction.Input,
              com.zw3rk.bean.ledger.conway.UtxoEntry>
          liveUtxoView,
      ShelleyGenesis genesis,
      int networkId) {
    return armFromGenesisMempool(mempool, liveUtxoView, genesis, networkId, null);
  }

  /**
   * As above, with Dijkstra's governed reference-script caps from {@code refScriptCaps}
   * (DIJKSTRA-PP31-FROMGENESIS): the {@code dijkstra-genesis.json} values, which the shelley
   * genesis does not carry. {@code null} keeps Conway's constants. Enacted changes arrive later
   * through {@link RefScriptCapSchedule#mempoolSink}.
   */
  public static boolean armFromGenesisMempool(
      Mempool mempool,
      java.util.Map<
              com.zw3rk.bean.ledger.conway.Transaction.Input,
              com.zw3rk.bean.ledger.conway.UtxoEntry>
          liveUtxoView,
      ShelleyGenesis genesis,
      int networkId,
      RefScriptCapSchedule refScriptCaps) {
    if (mempool == null || liveUtxoView == null || genesis == null) {
      return false;
    }
    com.zw3rk.bean.ledger.conway.ProtocolParams pparams =
        refScriptCaps == null
            ? genesis.protocolParams()
            : refScriptCaps.applyGenesis(genesis.protocolParams());
    mempool.setFullValidation(liveUtxoView, pparams, networkId, slotTimeFromGenesis(genesis));
    // BEAN-AR2-26: the genesis protocol major. A later Dijkstra tip overrides it with 12 inside the
    // mempool (the Dijkstra era is exactly PV12), which is how a from-genesis magic-164 producer
    // reaches PV12 without a served pparams or a recurring-enact sink.
    seedMempoolProtocolMajor(mempool, genesis.protocolMajor());
    // BEAN-AR-20260818-23: these are only the ARMING parameters. On a chain born in the Dijkstra
    // era with its four genesis files, LedgerStage hands the mempool the network's parameters
    // (FromGenesisParamFollower) before the boot re-fold, and every enactment after; its
    // "PPARAMS-SOURCE" line names the source and the hash. Where it cannot, it logs that these
    // scalars stay frozen, and why.
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 from-genesis mempool ARMED: full phase-1 validation with the shelley-genesis"
                + " scalars until the PPARAMS-SOURCE line (minFee %d/%d, maxTxSize %d,"
                + " maxBlockBodySize %d, ref-script caps %d/block %d/tx) over the live UTxO view",
            pparams.minFeeA(),
            pparams.minFeeB(),
            pparams.maxTxSize(),
            pparams.maxBlockBodySize(),
            pparams.refScriptSizeCapPerBlock(),
            pparams.refScriptSizeCapPerTx()));
    return true;
  }

  /**
   * The point the forge may be armed at during startup, or {@code null} to stay gated — the whole
   * readiness-seed decision as a pure function, so every branch is testable without a chain store
   * (#204). {@link MempoolBoot#seedMempoolReadiness} only gathers the inputs, logs, and publishes
   * this.
   *
   * <ul>
   *   <li><b>Empty chain</b> ({@code chainTip == null}) → {@link Mempool#ORIGIN}, but only when
   *       every <em>present</em> derived component is also empty. A component sitting at {@link
   *       LedgerPoint#GENESIS} counts as empty: on a snapshot-less boot the live UTxO LSM reports
   *       its construction base (slot 0, zero hash) having folded nothing, while a resumed overlay
   *       that folded anything has advanced past that base. Derived state that has folded
   *       something the chain store does not have is a disagreement, not a fresh node. ORIGIN
   *       rather than {@code null} because the gate reads {@code null} as "unknown" and would keep
   *       a genesis producer gated forever.
   *   <li><b>Non-empty chain</b> → the tip, but only when every present component reports exactly
   *       that point (slot <em>and</em> hash), and at least one is present.
   * </ul>
   *
   * <p>Agreement is judged on component <b>presence</b>, never on point nullity. A wired component
   * reporting no point has folded nothing, which on a non-empty chain is the strongest possible
   * disagreement — reading it as "absent, therefore it agrees" would arm the forge on exactly the
   * stale state this gate exists to catch. A partial {@code ResumeUtxoReplay} is the concrete case:
   * it can leave the tracker at the tip while the live UTxO lags. Requiring at least one present
   * component stops a tip being "corroborated" by nothing at all.
   */
  static com.zw3rk.bean.ledger.conway.LedgerPoint startupReadinessSeed(
      com.zw3rk.bean.ledger.conway.LedgerPoint chainTip,
      boolean trackerPresent,
      com.zw3rk.bean.ledger.conway.LedgerPoint trackerPoint,
      boolean utxoPresent,
      com.zw3rk.bean.ledger.conway.LedgerPoint utxoPoint) {
    if (chainTip == null) {
      boolean trackerEmpty =
          !trackerPresent || trackerPoint == null || LedgerPoint.GENESIS.equals(trackerPoint);
      boolean utxoEmpty =
          !utxoPresent || utxoPoint == null || LedgerPoint.GENESIS.equals(utxoPoint);
      return trackerEmpty && utxoEmpty ? Mempool.ORIGIN : null;
    }
    boolean trackerAgrees = !trackerPresent || chainTip.equals(trackerPoint);
    boolean utxoAgrees = !utxoPresent || chainTip.equals(utxoPoint);
    boolean anyPresent = trackerPresent || utxoPresent;
    return anyPresent && trackerAgrees && utxoAgrees ? chainTip : null;
  }

  /**
   * Whether to open the real CIP-0164 Leios mini-protocols (ids 16/17/18/19) on a follow link: only
   * when a Leios producer is active AND the wire is {@code CIP}. Opening the CIP ids against a
   * demo-wire peer — the magic-164 prototype implements only ids 18/19 (demo semantics) — makes its
   * mux tear down the whole bearer on the first unassigned-id SDU (bean sends on id 16 right after
   * the handshake), which silently stops the follow so the staking ledger never advances and σ
   * stays 0 (#115). {@code NONE} ⇒ forge plain Dijkstra RBs with no Leios mini-protocol opened.
   */
  public static boolean shouldOpenCipLeios(NodeConfig.LeiosWire wire, boolean leiosProducerActive) {
    return leiosProducerActive && wire == NodeConfig.LeiosWire.CIP;
  }

  /**
   * Whether to open the magic-164 prototype's <b>demo</b> Leios wire (DemoLeiosNotify mux 18 /
   * DemoLeiosFetch mux 19) on a follow link (#116): only when a Leios producer is active AND the
   * wire is {@code DEMO}. On that wire bean diffuses its forged EBs to the prototype peer; the CIP
   * ids stay closed (this is mutually exclusive with {@link #shouldOpenCipLeios} — the demo wire
   * reuses ids 18/19 with different semantics). {@code NONE} ⇒ forge plain Dijkstra RBs with no
   * Leios mini-protocol opened.
   */
  public static boolean shouldOpenDemoLeios(
      NodeConfig.LeiosWire wire, boolean leiosProducerActive) {
    return leiosProducerActive && wire == NodeConfig.LeiosWire.DEMO;
  }

  /**
   * Operator override for the defer before the announcement-triggered closure ladder fires its
   * first dial, in milliseconds. See {@code LeiosClosurePuller#escalateAfter} and {@link
   * #announceClosureDeferMillis}.
   */
  static final String ANNOUNCE_CLOSURE_DEFER_PROPERTY =
      "cardano.bean.leios.closure.announceDeferMillis";

  /**
   * The announcement defer once the offer graph is armed: the measured dead zone.
   *
   * <p>An announcement says an EB was announced, not that any peer holds it — measured on
   * magic-164, a dial at announce+0..1 s is SERVED 0.3-12.8% of the time against 76-91% at +2..4 s.
   * With multi-peer offer intake live, that first two seconds is covered by something better than a
   * guess: if anyone in our subscription set actually has the EB that early they will OFFER it, and
   * the offer dials that peer directly. So the announcement stops paying for announce+0 blind dials
   * and becomes what it always was — the safety net behind the offer path.
   */
  static final long ANNOUNCE_CLOSURE_DEFER_ARMED_DEFAULT_MILLIS = 2_000L;

  /**
   * Resolve the announcement-triggered defer: an explicit, well-formed, non-negative property value
   * always wins; otherwise {@link #ANNOUNCE_CLOSURE_DEFER_ARMED_DEFAULT_MILLIS} when the offer
   * graph is armed and {@code 0} — today's behaviour — when it is not.
   *
   * <p>The default is conditional on purpose. Deferring the first dial is only an improvement when
   * something else covers the gap; with no offer intake there is nothing else, and a 2 s defer
   * would be a pure regression. Tying the two together means the flag that arms the offer graph is
   * the only decision an operator has to make.
   */
  static long announceClosureDeferMillis(String propertyValue, boolean offerGraphArmed) {
    if (propertyValue != null) {
      try {
        long parsed = Long.parseLong(propertyValue.trim());
        if (parsed >= 0) {
          return parsed;
        }
      } catch (NumberFormatException malformed) {
        // fall through to the default — a typo costs the override, never the node
      }
    }
    return offerGraphArmed ? ANNOUNCE_CLOSURE_DEFER_ARMED_DEFAULT_MILLIS : 0L;
  }

  /**
   * EP10: the reward parameters a from-genesis boot seeds, with the major-12 reward floors ({@code
   * ppMinPoolCost}, {@code ppMinPoolMargin}) of the genesis protocol parameters when the chain is
   * born at protocol major 12 or later. The shelley genesis alone gives rho/tau/a0/nOpt/d; the floors
   * come from the era-translated genesis array (B1's base: shelley {@code minPoolCost}, dijkstra
   * {@code minPoolMargin}), which {@link SnapshotLoader#rewardParamsFromArray} reads. Without the
   * array, or below major 12, {@code shelleyParams} is returned unchanged.
   */
  static com.zw3rk.bean.ledger.conway.RewardParams withGenesisRewardFloors(
      com.zw3rk.bean.ledger.conway.RewardParams shelleyParams, Optional<byte[]> genesisPParamsArray) {
    if (genesisPParamsArray.isEmpty()) {
      return shelleyParams;
    }
    com.zw3rk.bean.ledger.conway.RewardParams fromArray =
        com.zw3rk.bean.ledger.conway.SnapshotLoader.rewardParamsFromArray(
            genesisPParamsArray.get());
    return fromArray.hasRewardFloors() ? shelleyParams.withRewardFloorsOf(fromArray) : shelleyParams;
  }

  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      ShelleyGenesisInjection genesisInjection) {
    return buildLedgerStateTracker(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        magic,
        shelleyGenesis,
        genesisInjection,
        Optional.empty());
  }

  /**
   * As above, but on a #157 TRUST resume ({@code resume} present) restore the ledger state from the
   * checkpoint at its settled point instead of snapshot-seeding — {@link
   * LedgerState#restore(LedgerState.Snapshot)} + re-derive the incremental UTxO stake from the
   * resumed overlay ({@code snapshotUtxo::forEachLiveOutput}, the codec omits it) — then wrap it in
   * a tracker with the SAME epoch schedule + reward constants the snapshot path uses, so the boot
   * replay folds only {@code (settledPoint, tip]} on top. A restore failure fails closed (aborts
   * boot), never falling through to the snapshot seed or a null tracker on a producer.
   */
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      ShelleyGenesisInjection genesisInjection,
      Optional<LedgerCheckpointResume.Validated> resume) {
    return buildLedgerStateTracker(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        magic,
        shelleyGenesis,
        genesisInjection,
        resume,
        java.util.OptionalLong.empty(),
        // K-KPARAM: the composition root passes its already-resolved k; a caller that has not
        // resolved one gets the same pure function of the same (magic, genesis) inputs.
        SecurityParam.resolve(magic, shelleyGenesis));
  }

  /**
   * As above with the conway-genesis {@code govActionLifetime} (sigma-8b): seeded into the
   * from-genesis ledger so tabled proposal deposits are tracked and returned (expiry AND
   * enactment). Empty = the sibling conway-genesis.json was absent — tracking stays off, the prior
   * behaviour.
   *
   * @param undoDepthK this network's Ouroboros k ({@link SecurityParam}) — the depth of the
   *     tracker's per-block inverse log, which must cover every rollback the committed store admits
   *     (K-KPARAM: it used to be mainnet's 2160 on every network). NDC-B15: floored at {@link
   *     ConsensusConstants#MAINNET_SECURITY_PARAM_K}, the depth the governance tracker retains, so
   *     a candidate branch carrying pool retirements or pool votes never reads {@code
   *     STATE_UNAVAILABLE} at a depth the UTxO and governance history still cover.
   */
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      ShelleyGenesisInjection genesisInjection,
      Optional<LedgerCheckpointResume.Validated> resume,
      java.util.OptionalLong genesisGovActionLifetime,
      int undoDepthK) {
    return buildLedgerStateTracker(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        magic,
        shelleyGenesis,
        genesisInjection,
        resume,
        genesisGovActionLifetime,
        undoDepthK,
        null);
  }

  /**
   * As above, with the incremental-stake seed replaced by {@code incrementalStakeSeed} when it is
   * non-null (CKD: the settled checkpointer's tracker shares the live tracker's entries).
   */
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      ShelleyGenesisInjection genesisInjection,
      Optional<LedgerCheckpointResume.Validated> resume,
      java.util.OptionalLong genesisGovActionLifetime,
      int undoDepthK,
      java.util.function.Consumer<com.zw3rk.bean.ledger.conway.LedgerState> incrementalStakeSeed) {
    return buildLedgerStateTracker(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        magic,
        shelleyGenesis,
        genesisInjection,
        resume,
        genesisGovActionLifetime,
        undoDepthK,
        incrementalStakeSeed,
        Optional.empty());
  }

  /**
   * As above, with the genesis protocol-parameter array (B1's base, {@link
   * FromGenesisParamFollower}) a from-genesis seed reads its major-12 reward floors from (EP10,
   * {@link #withGenesisRewardFloors}). Empty on a snapshot boot and when B1 was not built.
   */
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      ShelleyGenesisInjection genesisInjection,
      Optional<LedgerCheckpointResume.Validated> resume,
      java.util.OptionalLong genesisGovActionLifetime,
      int undoDepthK,
      java.util.function.Consumer<com.zw3rk.bean.ledger.conway.LedgerState> incrementalStakeSeed,
      Optional<byte[]> genesisPParamsArray) {
    // NDC-B15: the undo log must be at least as deep as the governance tracker's history (2160 on
    // every network — on preview where k = 432 a retirement-only branch at depth (432, 2160]
    // otherwise loses its certificate history while governance and UTxO history are retained).
    // The genesis k is kept for every stability computation (leadership-settlement window
    // ceil(3k/f)): only the undo depth is floored. Raising the settlement window to 3*2160/f made
    // it longer than a preview/magic-164 epoch, so the settled frontier never reached epoch+1.
    final int genesisK = undoDepthK;
    undoDepthK = Math.max(undoDepthK, ConsensusConstants.MAINNET_SECURITY_PARAM_K);
    Optional<SnapshotLedgerStateFactory.GenesisBootstrap> genesisBootstrap =
        snapshotStateBytes == null && shelleyGenesis.isPresent() && genesisInjection != null
            ? Optional.of(
                new SnapshotLedgerStateFactory.GenesisBootstrap(
                    shelleyGenesis.orElseThrow().epochLength(),
                    shelleyGenesis.orElseThrow().slotCoeffInverse(),
                    shelleyGenesis.orElseThrow().maxLovelaceSupply(),
                    ledgerState -> {
                      ShelleyGenesis genesis = shelleyGenesis.orElseThrow();
                      BootTimers.global()
                          .runPhase(
                              "boot.stake-dist",
                              () ->
                                  GenesisStakeDistribution.seedInto(
                                      ledgerState, genesisInjection));
                      BootTimers.global()
                          .runPhase(
                              "boot.rewards-seed",
                              () ->
                                  GenesisStakeDistribution.seedRewards(
                                      ledgerState,
                                      genesisInjection,
                                      genesis.maxLovelaceSupply(),
                                      withGenesisRewardFloors(
                                          genesis.rewardParams(), genesisPParamsArray),
                                      genesis.poolDeposit()));
                      // sigma-8b: arm proposal-deposit tracking from genesis (see the
                      // conway-genesis sibling read in run()).
                      genesisGovActionLifetime.ifPresent(ledgerState::seedGovActionLifetime);
                    }))
            : Optional.empty();
    LedgerStateTracker tracker =
        SnapshotLedgerStateFactory.build(
            snapshotStateBytes,
            snapshotUtxo,
            network,
            networkSystemStart(magic).isPresent(),
            genesisBootstrap,
            resume,
            snapshotRewardSlotCoeffInverse(snapshotStateBytes, shelleyGenesis),
            MAX_LOVELACE_SUPPLY,
            undoDepthK,
            genesisK,
            incrementalStakeSeed);
    if (tracker != null && shelleyGenesis.isPresent()) {
      // HC18: the genesis k, not the floored undo depth above — an epoch whose last block lies
      // inside ceiling (4k / f) has no reward update.
      ShelleyGenesis genesis = shelleyGenesis.orElseThrow();
      tracker.setRandomnessStabilisationWindow(
          com.zw3rk.bean.ledger.conway.RewardsCalculator.randomnessStabilisationWindow(
              genesis.securityParam(), genesis.activeSlotCoeffRatio()));
      // CN71: the exact ceiling (3k / f) settlement window (rational f, not truncated 1/f).
      tracker.setStabilityWindow(
          LedgerStateTracker.exactStabilityWindow(
              genesis.securityParam(),
              genesis.activeSlotCoeffRatio().numerator().longValueExact(),
              genesis.activeSlotCoeffRatio().denominator().longValueExact()));
    }
    seedSnapshotDonation(tracker, snapshotStateBytes, resume.isPresent());
    return tracker;
  }

  /**
   * Seed a snapshot-built ledger state's pending treasury donation from the snapshot's {@code
   * utxosDonation} ({@link LedgerState#seedPendingTreasuryDonation}). Nothing else carries it: the
   * donating transactions are in blocks before the snapshot point, which the node does not fold.
   * The epoch-643 mainnet snapshot holds 3,141,592 lovelace there, and a node booted from it kept
   * its treasury that much below the chain's from the first boundary on.
   *
   * <p>Not on a checkpoint resume, whose state holds its own pending total, and not from genesis. A
   * snapshot whose {@code UTxOState} does not decode leaves the pot unseeded, with a WARNING: the
   * node must still boot. Package-visible for the regression test.
   */
  static void seedSnapshotDonation(
      LedgerStateTracker tracker, byte[] snapshotStateBytes, boolean checkpointResume) {
    if (tracker == null || snapshotStateBytes == null || checkpointResume) {
      return;
    }
    try {
      tracker
          .ledgerState()
          .seedPendingTreasuryDonation(
              com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.loadUtxosDonation(
                  snapshotStateBytes));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot utxosDonation unavailable (the treasury stays short by the donations made"
              + " between the last boundary and the snapshot): "
              + e);
    }
  }

  /**
   * The reward calculation's {@code 1/f} on the snapshot (and TRUST-resume) path, from the genesis
   * f (KGP-RESIDUE). It was a compiled 20. Zero when there is no snapshot: the factory then reads
   * the genesis bootstrap's own value and never looks at this one.
   *
   * @throws IllegalStateException on a snapshot boot without a genesis (K-KPARAM: no network has an
   *     assumable constant), or when the genesis f is not {@code 1/n}
   */
  static long snapshotRewardSlotCoeffInverse(
      byte[] snapshotStateBytes, Optional<ShelleyGenesis> shelleyGenesis) {
    if (snapshotStateBytes == null) {
      return 0L;
    }
    ShelleyGenesis genesis =
        shelleyGenesis.orElseThrow(
            () ->
                new IllegalStateException(
                    "no shelley genesis, so the reward calculation's active-slot coefficient is"
                        + " unknown (KGP-RESIDUE). Pass --shelley-genesis for this network."));
    return PraosParams.rewardSlotCoeffInverse(genesis.activeSlotCoeffRatio());
  }

  /**
   * Refuse an unsafe producer startup instead of conditionally omitting a stateful validation rule.
   * Follow-only monitors and relaxed producers do not sign fully validated mempool traffic, so
   * tracker absence remains non-fatal for those modes.
   */
  static void requireProducerValidationStateSource(
      boolean producerMode, boolean fullValidation, boolean available, String stateName) {
    if (producerMode && fullValidation && !available) {
      throw new IllegalStateException(
          "cannot start a full-validation producer: required "
              + stateName
              + " is unavailable; refusing to admit or sign stateful transactions unchecked");
    }
  }

  /** Delegates to {@link GovernanceBoot#buildRatifyMonitor} (ARCH-GOD); tests call it here. */
  static RatifyMonitor buildRatifyMonitor(
      RatifySeed ratifySeed,
      GovernanceTracker governanceTracker,
      LedgerStateTracker ledgerStateTracker,
      SnapshotNodeQueryState snapshotQueryState,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact) {
    return GovernanceBoot.buildRatifyMonitor(
        ratifySeed,
        governanceTracker,
        ledgerStateTracker,
        snapshotQueryState,
        blockValidatorForEnact,
        mempoolForEnact);
  }

  /** Delegates to {@link GovernanceBoot#buildGovernance} (ARCH-GOD); tests call it here. */
  static GovernanceWiring buildGovernance(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint,
      boolean sigmaResume,
      LiveUtxo snapshotUtxo,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.LongSupplier treasury,
      Optional<ConwayGenesis> conwayGenesis,
      Optional<ShelleyGenesis> shelleyGenesis) {
    return GovernanceBoot.buildGovernance(
        snapshotStateBytes,
        snapshotQueryState,
        network,
        basePoint,
        sigmaResume,
        snapshotUtxo,
        ledgerResume,
        blockValidator,
        mempool,
        treasury,
        conwayGenesis,
        shelleyGenesis);
  }

  /** Delegates to {@link GovernanceBoot#buildGovernance} (ARCH-GOD); tests call it here. */
  static GovernanceWiring buildGovernance(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint,
      boolean sigmaResume,
      LiveUtxo snapshotUtxo,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.LongSupplier treasury,
      Optional<ConwayGenesis> conwayGenesis,
      Optional<ShelleyGenesis> shelleyGenesis,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink) {
    return GovernanceBoot.buildGovernance(
        snapshotStateBytes,
        snapshotQueryState,
        network,
        basePoint,
        sigmaResume,
        snapshotUtxo,
        ledgerResume,
        blockValidator,
        mempool,
        treasury,
        conwayGenesis,
        shelleyGenesis,
        rewardParamsSink);
  }

  /** Delegates to {@link GovernanceBoot#oneShotEnactSink} (ARCH-GOD); tests call it here. */
  static java.util.function.BiConsumer<Long, byte[]> oneShotEnactSink(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      java.util.function.Consumer<byte[]> served) {
    return GovernanceBoot.oneShotEnactSink(blockValidator, mempool, rewardParamsSink, served);
  }

  /** Delegates to {@link GovernanceBoot#recurringRatifyInputs} (ARCH-GOD); tests call it here. */
  static com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs recurringRatifyInputs(
      LiveCommittee committee,
      GovernanceTracker governanceTracker,
      long committeeMinSize,
      long enteringEpoch,
      long treasury,
      java.util.function.ToLongFunction<com.zw3rk.bean.ledger.conway.Governance.GovActionId>
          seedExpiry,
      Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> seedProposedIn,
      long dRepActivity) {
    return GovernanceBoot.recurringRatifyInputs(
        committee,
        governanceTracker,
        committeeMinSize,
        enteringEpoch,
        treasury,
        seedExpiry,
        seedProposedIn,
        dRepActivity);
  }
}
