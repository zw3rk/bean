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

import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics;
import com.zw3rk.bean.diagnostics.checkpoint.CheckpointVerifyingBlockSink;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.TxObserver;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.forge.ProducerService;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.GenesisStakeDistribution;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosCommitteeRefresher;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.leios.LeiosCertObservation;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import com.zw3rk.bean.node.leios.LeiosParkFallbackTracker;
import com.zw3rk.bean.node.leios.LeiosPoolCredentials;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosSharedClosureBudget;
import com.zw3rk.bean.node.leios.LeiosSidecarClosures;
import com.zw3rk.bean.node.leios.LeiosVoteClosureCheck;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.mithril.MithrilSignerLoop;
import com.zw3rk.bean.node.mithril.MithrilSignerService;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.node.perf.PeersJson;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.LoggingChainReader;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.node.relay.RelayHealthCheck;
import com.zw3rk.bean.observability.tip.TipEventSinkContextV1;
import com.zw3rk.bean.observability.tip.TipEventSinkProviderV1;
import com.zw3rk.bean.observability.tip.TipEventSinkV1;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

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
  private static final long DEFAULT_CLOSURE_STALL_MILLIS = 45_000L;

  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private FullNodeMain() {}

  /** Total ada supply in lovelace (45e9 ADA) — the reward calculation's {@code maxSupply}. */
  private static final long MAX_LOVELACE_SUPPLY = 45_000_000_000_000_000L;

  /** Default mempool byte budget (4 MiB), matching cardano-node's default. */
  private static final long DEFAULT_MEMPOOL_BYTES = 4L << 20;

  /**
   * Leios mempool byte budget (M9.2 P3, §7): 24,090,112 B, selected when the Leios wire is active.
   * Linear Leios needs a mempool ≥ {@code 2·(S_RB + S_EB-tx)} so a producer can hold both a Ranking
   * Block's and its Endorser Block's transactions in flight (CIP-0164 §9); the deployed magic-164
   * prototype pins {@code leiosMempoolSize = 24,090,112 B} ({@code
   * lode/research/leios/respin-wire-2026-07.md} §certify-rule 2). Off-Leios keeps {@link
   * #DEFAULT_MEMPOOL_BYTES} (4 MiB) unchanged — the whole enlargement is gated on {@code leiosWire
   * != NONE}.
   *
   * <p>Since {@code prototype-2026w38} this is a <b>floor</b>, not the budget: {@link
   * #leiosMempoolBytes} raises it to whatever the protocol parameters require. See there for why
   * the floor is kept rather than sizing to the spec minimum exactly.
   */
  static final long LEIOS_MEMPOOL_BYTES = 24_090_112L;

  /**
   * The Leios mempool byte budget for these protocol parameters — {@code prototype-2026w38}'s "the
   * mempool is now sized from the protocol parameters, including the endorser block limits" ({@code
   * consensus#2280}).
   *
   * <p><b>Why a parameter and not a constant.</b> CIP-0164 §9 requires a producer to hold a Ranking
   * Block's <em>and</em> its Endorser Block's transactions in flight — {@code 2·(S_RB + S_EB-tx)},
   * {@link LeiosParams#minMempoolBytes()}. Since {@code prototype-2026w36} the endorser block
   * limits are GOVERNED, so {@code maxEndorserBlockTxsSize} can be raised without a node release. A
   * compiled budget silently becomes the binding constraint the moment governance raises the limit
   * past it, and the mempool starts bounding endorser block fill — the failure upstream removed in
   * w38, and the reason operators previously had to set {@code MempoolCapacityBytesOverride} by
   * hand.
   *
   * <p><b>Why the floor is kept.</b> bean runs many pools in one process (20 on magic-164), and on
   * the deployed parameters the spec minimum is {@code 2·(90 112 + 1 000 000) = 2 180 224 B} — an
   * order of magnitude BELOW {@link #LEIOS_MEMPOOL_BYTES}. Sizing to the minimum exactly would
   * shrink the live budget ~11×, a change w38 neither asks for nor implies: the spec figure is a
   * lower bound on correctness, not a target. So the parameters may only raise the budget, never
   * lower it, and today's magic-164 run is unaffected.
   */
  static long leiosMempoolBytes(LeiosParams params) {
    return Math.max(LEIOS_MEMPOOL_BYTES, params.minMempoolBytes());
  }

  /** System property (ops/stress-test knob) that overrides the mempool byte budget. */
  static final String MEMPOOL_BYTES_PROP = "cardano.bean.mempool.bytes";

  /**
   * Resolve the mempool byte budget, honoring the {@link #MEMPOOL_BYTES_PROP} override. Returns
   * {@code pinned} when the property is unset/blank (the normal path); otherwise parses it as a
   * positive long. A load-testing knob only — production runs leave it unset and keep the
   * CIP-0164-pinned {@link #LEIOS_MEMPOOL_BYTES}.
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
    if (v != pinned) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🧪 mempool byte budget overridden %d → %d via -D%s", pinned, v, MEMPOOL_BYTES_PROP));
    }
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
   * transactions, so every later admit found no eligible victim and was rejected — {@code
   * "mempool tx-count budget exceeded (10000); no non-local transaction available to shed"} at
   * ~420/s, 181,330 rejects and 0 accepts in one window. RELAYED transactions were rejected by the
   * same rule, so the node stopped accepting anything at all and stopped pulling over N2N. With
   * {@link com.zw3rk.bean.ledger.conway.Mempool#setMaxAgeSlots(long)} defaulting to 0
   * (disabled — "keeps all") nothing aged out either: the pool sat at {@code kept=10000 dropped=0}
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
            "🧪 mempool age backstop enabled: %d slots via -D%s",
            v, MEMPOOL_MAX_AGE_SLOTS_PROP));
    return v;
  }

  /** {@code -Dcardano.bean.leios.vote.validate}: selects the vote-time closure check's mode. */
  static final String VOTE_VALIDATE_PROP = "cardano.bean.leios.vote.validate";

  /**
   * Parse {@link #VOTE_VALIDATE_PROP}: {@code off} disables the vote-time closure check entirely
   * ({@code null}); {@code enforce} selects the owner-gated {@link
   * LeiosVoteClosureCheck.Mode#ENFORCE}; anything else — unset, blank, or a typo — falls back
   * to {@link LeiosVoteClosureCheck.Mode#MONITOR}, the shipped default that can never reduce
   * participation (see {@link LeiosVoteClosureCheck}'s class doc). A mis-set flag must never
   * fail startup, so an unrecognized non-blank value is logged rather than rejected.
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

  /** Origin point for a snapshot-less (from-genesis) net — the follow + UTxO start at slot 0. */
  private static final LedgerPoint GENESIS_POINT = new LedgerPoint(0, new byte[32]);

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
      try {
        step.action().run();
      } catch (RuntimeException | Error e) {
        failed++;
        LOG.log(System.Logger.Level.WARNING, "shutdown step failed (" + step.what() + "): " + e);
      }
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
  private static TxObserver rejectedTxLogObserver() {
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
   * #131: parse a governor {@code host:port} (a RESOLVED ledger-peer IP — v4 or v6) into a {@link
   * com.zw3rk.bean.network.protocols.peersharing.PeerAddress}, or {@code null} if unparseable.
   * {@code getByName} on an IP literal does NOT do DNS, so the peer-sharing query path never
   * blocks.
   */
  private static com.zw3rk.bean.network.protocols.peersharing.PeerAddress parsePeerAddress(
      String hostPort) {
    int c = hostPort.lastIndexOf(':');
    if (c <= 0) {
      return null;
    }
    String host = hostPort.substring(0, c);
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    try {
      return com.zw3rk.bean.network.protocols.peersharing.PeerAddress.of(
          java.net.InetAddress.getByName(host), Integer.parseInt(hostPort.substring(c + 1)));
    } catch (RuntimeException | java.net.UnknownHostException e) {
      return null; // unparseable / non-literal host → skip (never shared)
    }
  }

  /**
   * #100: parse a list of {@code host:port} into the set of routable {@link
   * com.zw3rk.bean.network.protocols.peersharing.PeerAddress}es (non-public / unparseable
   * dropped) — used to feed the PeerSharing-discovery component its established/known address sets.
   */
  private static java.util.Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress>
      parseAddressSet(List<String> hostPorts) {
    java.util.Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out =
        new java.util.LinkedHashSet<>();
    for (String hp : hostPorts) {
      var pa = parsePeerAddress(hp);
      if (pa != null
          && com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter.isPublic(pa)) {
        out.add(pa);
      }
    }
    return out;
  }

  public static void main(String[] args) throws Exception {
    // Timestamp every line FIRST, before anything can print (see StdioTimestamps: node.log had
    // none, so it could not be correlated with the relays' fly logs).
    StdioTimestamps.install();
    run(args, BootHooks.PRODUCTION);
  }

  /**
   * The full node boot + follow. Extracted verbatim from {@link #main} so a test harness can drive
   * the real boot sequence via {@link BootHooks} and observe the wired {@link BootProbe} at the
   * follow seam — without starting the (blocking, network) follow loop. Production passes {@link
   * BootHooks#PRODUCTION} (a no-op), so this is behaviour-identical to the former inline {@code
   * main()}.
   */
  static void run(String[] args, BootHooks hooks) throws Exception {
    installBootGuards();
    NodeConfig cfg = NodeConfig.parse(args);
    String network = cfg.network();
    Path socket = cfg.socket();
    Path snapshotState = cfg.snapshotState();
    Path shelleyGenesisFile = cfg.shelleyGenesis();
    // T1.5 (#51): parse the shelley-genesis once when given, so the producer can seed its consensus
    // state from it on a snapshot-less net (system-start, epoch schedule, and the per-pool σ from
    // staking) — the four blockers that previously disabled production on the magic-164 devnet. The
    // raw JSON is kept too: the staking block (pools/stake) is dropped by ShelleyGenesis (a clock/
    // consensus record), and GenesisStakeDistribution re-parses it from the JSON to derive σ.
    String shelleyGenesisJson =
        shelleyGenesisFile == null ? null : Files.readString(shelleyGenesisFile);
    // sigma-8b: govActionLifetime lives in the CONWAY genesis, which bean's CLI never took. Without
    // it the from-genesis path never tracks tabled proposal deposits (LedgerState gates tracking on
    // a seeded lifetime), so NO deposit is ever returned -- neither at expiry (sigma-4) nor at
    // enactment (sigma-8a) -- and every returned deposit the chain credits is missing from sigma.
    // Measured on musashi: two enacted actions' 1e11 deposits (2e11 total) missing from the
    // proposer's reward balance deflated bean's total active stake by 0.24%, which lowered EVERY
    // pool's apparent performance and under-paid every reward by the same fraction, every epoch --
    // eventually transposing weight-adjacent committee seats (the epoch-63 14/15 flip). Convention:
    // the conway genesis sits NEXT TO the shelley one as conway-genesis.json (true for the musashi
    // supervisor and the upstream testnet config); absent or unparsable leaves the lifetime
    // unseeded, the prior behaviour.
    // K-ENACTSEED widens that read from the single lifetime scalar to the WHOLE governance seed
    // (committee, voting thresholds, the governance scalars): from genesis this file is the only
    // source of everything RATIFY needs that is not folded off the chain, and without it the
    // recurring monitor -- and with it the ENACTMENT deposit return -- could never be armed.
    Optional<ConwayGenesis> conwayGenesis = loadConwayGenesis(shelleyGenesisFile);
    java.util.OptionalLong genesisGovActionLifetime =
        conwayGenesis
            .map(ConwayGenesis::govActionLifetimeIfPresent)
            .orElse(java.util.OptionalLong.empty());
    Optional<ShelleyGenesis> shelleyGenesis =
        shelleyGenesisJson == null
            ? Optional.empty()
            : Optional.of(ShelleyGenesis.parse(shelleyGenesisJson));
    // WHICH LEIOS WIRE THIS NODE SPEAKS, taken from the network's own configuration rather than
    // from a flag that can drift from it: dijkstra-genesis.json sits next to the shelley genesis
    // (the same sibling convention as conway-genesis.json above), it is part of the pinned config
    // set the supervisor fetches from the authoring repository, and prototype-2026w36 added nine
    // REQUIRED Leios parameters to it that w35 does not have. An explicit
    // -Dcardano.bean.leios.prototype outranks it, for the interval where a node must speak one
    // generation while the config still says the other.
    Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis =
        com.zw3rk.bean.node.genesis.DijkstraGenesis.readSibling(shelleyGenesisFile);
    LeiosPrototype leiosPrototype =
        LeiosPrototype.resolveOverride(System.getProperty(LeiosPrototype.PROPERTY))
            .orElseGet(
                () ->
                    dijkstraGenesis
                        .map(com.zw3rk.bean.node.genesis.DijkstraGenesis::prototype)
                        .orElse(LeiosPrototype.W35));
    LeiosPrototype.arm(leiosPrototype);
    // D-POP: the tag-19 proof-of-possession check every LedgerValidator in this process runs —
    // mempool admission, block apply, forge retention, dry-run — and every DijkstraLedgerValidator
    // without its own. ledger-conway cannot depend on the BLS binding, so the composition root
    // supplies it, once, before any validator is built. It resolves the PoP tag and probes the BLS
    // backend here, so a bad -Dcardano.bean.leios.pop.dst or a missing backend stops the boot
    // instead of escaping applyBlockTransaction on the first tag-19 certificate.
    final com.zw3rk.bean.crypto.BlsVote.PopDst leiosPopDst =
        com.zw3rk.bean.node.leios.LeiosPopVerifier.installProcessWide();
    // HOW THIS NODE FOLDS A TRANSACTION'S LEVELS. `consensus` and `ledger-dijkstra` are both
    // ADR-0009 layer 4, so a consensus fold may not call the Dijkstra decoder; it calls the
    // ledger-conway TxLevelProjection seam instead, and this is where the composition root supplies
    // the Dijkstra implementation. Armed unconditionally and for every network: the projection
    // claims ONLY bodies that actually carry sub_transactions (body key 23), which exist on no
    // pre-Dijkstra chain, so a Conway/preprod/preview follow is byte-identical either way. Without
    // this line a Dijkstra hierarchy is contained rather than folded — the follow survives, but σ
    // carries a counted hole and forging stays quarantined (the 2026-09-16 magic-164 posture).
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    // S_RB and the slot length have no Leios-genesis key: the maximum ranking-block body is the
    // shelley genesis maxBlockBodySize, and the period lengths are MILLISECONDS that only the
    // shelley genesis slotLength can turn into the slot counts LeiosParams holds.
    long slotLengthMs =
        shelleyGenesis.map(g -> g.slotLengthSeconds() * 1000L).orElse(DEFAULT_SLOT_LENGTH_MILLIS);
    long maxRankingBlockBodySize =
        shelleyGenesis
            .map(g -> g.pparamScalars().getOrDefault("maxBlockBodySize", DEFAULT_MAX_RB_BODY_SIZE))
            .orElse(DEFAULT_MAX_RB_BODY_SIZE);
    final LeiosParams leiosParams =
        resolveLeiosParams(leiosPrototype, dijkstraGenesis, slotLengthMs, maxRankingBlockBodySize);
    // L-GOVPARAM: from w36 the Leios parameters are governed, so the genesis file is only where
    // they START. The schedule overlays every enacted ParameterChange (keys 40-48) per entering
    // epoch; the RATIFY monitor feeds it and the producer reads through it. Under w35 there is
    // nothing governed and the compiled parameters stand (identity source).
    final java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch;
    final com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule =
        leiosScheduleFor(leiosPrototype, dijkstraGenesis, slotLengthMs, maxRankingBlockBodySize);
    leiosParamsForEpoch =
        leiosParamsSchedule != null ? leiosParamsSchedule::paramsFor : epoch -> leiosParams;
    LOG.log(
        System.Logger.Level.WARNING,
        "🌿 leios wire: "
            + leiosPrototype
            + " pop_dst="
            + leiosPopDst
            + " ("
            + dijkstraGenesis
                .map(g -> g.describe(slotLengthMs, maxRankingBlockBodySize))
                .orElse("no dijkstra-genesis beside the shelley genesis")
            + ")");
    Path leadershipIcal = cfg.leadershipIcal();
    boolean enforceValidation = cfg.enforceValidation();
    boolean enforceExactChainExtensions =
        EnforcementPosture.resolveExactChainExtensions(
            enforceValidation, System.getProperty("cardano.bean.chain-extension.enforce"));
    boolean enforcePinnedSnapshotRoots =
        EnforcementPosture.resolvePinnedSnapshotRoots(
            enforceValidation, System.getProperty("cardano.bean.snapshot-roots.enforce"));
    boolean enforceBootstrapWitnesses =
        EnforcementPosture.resolveBootstrapWitnesses(
            enforceValidation, System.getProperty("cardano.bean.bootstrap-witness.enforce"));
    List<String> peers = cfg.peers();
    // The configured --peers roots, captured before `peers` is reassigned to the governor sample
    // below (ledger-peer churn). The SHADOW-stage peer-governor treats these as local roots.
    final List<String> configuredRoots = cfg.peers();
    final NodeConfig.PeerGovernorMode peerGovernorMode = cfg.peerGovernorMode();
    // #64 warm/hot split: --warm-pool oversamples the ledger-peer set to ~1.5× the hot ceiling so a
    // hotTarget-sized HOT (consuming) set is the freshest slice of a wider WARM pool — the rest
    // hold
    // their session + diffuse our chain without consuming. hotTarget stays the configured
    // ledger-peer
    // count (the fixed hot ceiling); the supplier samples the wider warm target. OFF ⇒ unchanged.
    // The
    // single assignment keeps ledgerPeerTarget effectively final (captured by the supplier
    // lambdas).
    final boolean warmPool = cfg.warmPool();
    final int hotTarget = cfg.ledgerPeerTarget();
    int ledgerPeerTarget = resolveLedgerPeerTarget(warmPool, hotTarget);
    boolean insecureSnapshot = cfg.insecureSnapshot();
    Path ancillaryVkey = cfg.ancillaryVkey();
    boolean producerMode = cfg.producerMode();
    java.util.List<Path> poolKeysDirs = cfg.poolKeysDirs();
    int producerProtocolMajor = cfg.producerProtocolMajor();
    int listenPort = cfg.listenPort();
    int metricsPort = cfg.metricsPort();
    String targetSpec = cfg.targetSpec();
    AdmissionMode admissionMode = cfg.admissionMode();

    NetworkTarget target =
        targetSpec != null ? NetworkTarget.fromSpec(targetSpec) : NetworkTarget.resolve(network);
    // K-KPARAM: the Ouroboros security parameter k of the network we are ACTUALLY on. Read from
    // the supplied shelley-genesis, else from the published table for a public Cardano magic, else
    // the boot fails closed — see SecurityParam. It bounds the committed store's deep-rollback
    // guard, the multi-peer BAN-vs-re-anchor verdict + each candidate fragment's window, and the
    // ledger tracker's undo log; all three used to be mainnet's 2160 on every network.
    // K-FPARAM / C-KESGEN: the per-network Praos constants (k, f, the stabilisation window, the
    // KES bounds), resolved ONCE from the same genesis and threaded to the follow validators, the
    // forge and the schedule emitter — one value of each, never a compiled mainnet constant.
    final PraosParams praos = PraosParams.resolve(target.magic(), shelleyGenesis);
    final int securityParamK = praos.securityParam();
    LOG.log(
        System.Logger.Level.INFO,
        "⛓️  Praos constants from the supplied shelley-genesis: " + praos.describe());
    ProducerWiring.validateProtocolMajorOverride(
        producerProtocolMajor,
        producerMode,
        target.magic(),
        NodeConfig.isEnvTrue(System.getenv("BEAN_ALLOW_PUBLIC_PRODUCER_PROTOCOL_MAJOR_OVERRIDE")));
    // The per-node state directory. --db-dir overrides it (T1.3 #49 — N co-located instances on one
    // host); absent ⇒ the historical `db/<network>` default, so an unflagged deployment is
    // byte-identical. EVERYTHING this instance owns flows from here: ChainDb, the off-heap UTxO
    // base, the LSM overlay + its point file, the derived N2C socket, dumps.
    Path dbDir = cfg.dbDir() != null ? cfg.dbDir() : Path.of("db", network);
    Files.createDirectories(dbDir);
    if (socket == null) {
      socket = dbDir.resolve("node.socket");
    }
    if (socket.getParent() != null) {
      Files.createDirectories(socket.getParent());
    }

    MithrilSnapshotVerification.VerificationPolicy snapshotPolicy =
        snapshotVerificationPolicy(producerMode, target, insecureSnapshot, enforcePinnedSnapshotRoots);
    SnapshotBundleLoader.Bundle snap =
        loadVerifiedSnapshot(
            snapshotPolicy, target, enforcePinnedSnapshotRoots, snapshotState, ancillaryVkey);
    // F-SNAPWARN: name the resolved snapshot trust on the posture banner, not only in a log line.
    String snapshotPostureRow =
        EnforcementPosture.snapshotRow(
            snapshotPolicy,
            NetworkTarget.isPublicCardanoMagic(target.magic()),
            NodeBootstrap.pinnedSnapshotNetwork(target.magic(), enforcePinnedSnapshotRoots),
            snap.verifiedBundle() == null ? null : snap.verifiedBundle().authenticated());
    byte[] snapshotStateBytes = snap.stateBytes();
    Point snapshotPoint = snap.point();
    Path tablesFile = snap.tablesFile();
    LedgerPoint basePoint = snap.basePoint();

    // The verified snapshot parent must be available during construction. ChainDb reloads the
    // durable last-k sidecar in its constructor, before any later configuration call could affect
    // its anchor, first block number, or expected parent hash.
    ChainDb chainDb =
        openChainDb(
            dbDir, cfg.immutableChunk(), target, snap, enforceExactChainExtensions, securityParamK);
    // #193 (RCA #189): the durable Endorser-Block tx-body sidecar. On a Linear-Leios net an
    // EB-carried stake / pool / delegation cert lives only in an Endorser Block, whose tx bodies
    // are
    // otherwise held in memory only (LeiosProducerService.ebTxsFor / LeiosRelayStore.txsFor)
    // — so every from-genesis restart dropped them and each affected pool read delegators=0 / σ=0
    // (never VRF-elected). This sidecar persists each adopted RB's EB tx bodies (keyed by the EB's
    // announce slot AND hash) alongside the ChainDb, so the boot CertState re-fold below folds them
    // and they survive
    // a
    // restart. Opened only on a Leios net (leios-wire != NONE) — null off it, so preview/preprod
    // and
    // the snapshot path see byte-for-byte no change. Honors --db-dir (lives at db/<net>/eb-txs).
    final EbTxStore ebTxStore =
        cfg.leiosWire() != NodeConfig.LeiosWire.NONE
            ? new EbTxStore(dbDir.resolve("eb-txs"))
            : null;
    // Relaxed mempool (witness-only), sized + configured for this net; see assembleMempool.
    Mempool mempool =
        assembleMempool(cfg, enforceBootstrapWitnesses, admissionMode, chainDb, leiosParams);
    // #169 (Lat-1) opportunistic announce: ONE shared fast-path buffer. The producer's ForgeLoops
    // publish each just-forged block into it; every serve-path reader below (public/N2C, the
    // authenticated relay-egress backfill, the inbound RelayServer) consults it FIRST, so a peer
    // parked at our tip is rolled the forged header forward at forge-time — without queuing behind
    // the ChainDB append's notifyAll herd. A pure diffusion accelerator; the served bytes are
    // byte-identical to the ChainDB serve. See lode/plan/opportunistic-announce-169.md.
    PendingHeaderBuffer announceBuffer = new PendingHeaderBuffer();
    ChainDbChainReader reader = new ChainDbChainReader(chainDb, false, announceBuffer);
    // #172 (SW-2) trusted block PUSH: the forge-time bridge from every pool's ForgeLoop (which
    // offers each confirmed-on-chain block here, alongside the #169 announce publish) to the
    // authenticated relay-push clients. Cheap + always constructed; the bean.relay.blockPush flag
    // (default OFF) gates whether the push server/client threads actually run, so a flag-off node
    // behaves byte-for-byte as the pure pull path.
    com.zw3rk.bean.node.relay.RelayBlockPushFeed blockPushFeed =
        new com.zw3rk.bean.node.relay.RelayBlockPushFeed();
    // Consumer observability (#48) + diffusion timing (perf D10): construct the shared registry,
    // RTT
    // tracker and DiffusionTracker HERE — BEFORE startRelayClients (A2 ordering fix) — so the
    // tracker
    // (a DiffusionObserver) instruments the relay-egress serve path too, closing the measured blind
    // spot where a relay-only forge logged announce=blank,n_pulls=0 while the block LANDED. All
    // three
    // are shared instances used by every serve path below. See DiffusionWiring.
    DiffusionWiring.Telemetry telemetry = DiffusionWiring.build(network);
    ConsumerRegistry consumers = telemetry.consumers();
    com.zw3rk.bean.network.protocols.keepalive.RttTracker sharedRtt = telemetry.rtt();
    DiffusionTracker diffusion = telemetry.tracker();
    final java.util.concurrent.atomic.AtomicReference<CandidateRegistry> peerCandidates =
        new java.util.concurrent.atomic.AtomicReference<>();
    // Topology (i) (#58): if --relay is configured, dial our relays from behind NAT and serve our
    // chain over each authenticated connection (RelayUpstreamClient) — the producer→relay link.
    // Keep this after snapshot verification so a public producer never starts relay serving from an
    // unverified snapshot. It serves a BACKFILL reader (built from chainDb inside) so the relay can
    // fill its window from our recent settled chain even though we are snapshot-based (#33); the
    // strict `reader` above stays the public-serving / N2C reader (ADR-0020). A2: the tracker
    // instruments the egress so the relay's announce/pull of our forged blocks lands in
    // forge-diffusion's relay_* columns.
    // PLAN-RELAY-leios-carriage.md §2.1.A/§A8: a supplier over a reference set MUCH later (once
    // the real demoLeiosStore is built, ~2000 lines below) — the relay clients above start well
    // before that store exists, and each (re)connection re-reads the supplier, so it picks up the
    // votes-only layer the moment it becomes available. null until then ⇒ every relay link is
    // byte-for-byte unchanged (no responder registered) until both this AND the property are set.
    final java.util.concurrent.atomic.AtomicReference<LeiosServable> leiosVoteLayerRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    RelayClientWiring.startRelayClients(
        cfg, target, chainDb, mempool, diffusion, announceBuffer, blockPushFeed,
        leiosVoteLayerRef::get);
    int networkId = target.magic() == 764824073L ? 1 : 0; // mainnet = 1, testnets = 0
    // Build (or reuse) the off-heap live UTxO once at boot — the sorted mmap base index (ADR-0010)
    // plus the durable LSM overlay (ADR-0022), so the heap stays bounded to the volatile window.
    // Both
    // stores are null on a pure relay. See StorageWiring; the subsequent overlay resume/realign
    // reconciliation (which mutates the ChainDb + snapshotPoint) stays here.
    SnapshotUtxoStores.Stores stores =
        StorageWiring.buildLiveUtxo(
            dbDir, tablesFile, networkId, shelleyGenesisFile, basePoint, GENESIS_POINT);
    final RawUtxoStore rawUtxo = stores.rawUtxo();
    final LiveUtxo snapshotUtxo = stores.snapshotUtxo();
    // Whether the durable LSM overlay runs were reopened from a prior run's checkpoint (vs created
    // fresh). Drives the snapshot-less stale-overlay reset below. False when there is no overlay.
    boolean overlayResumed = stores.overlayResumed();
    // After a snapshot is loaded, upgrade the mempool from relaxed (witness-only) to full Conway
    // phase-1 validation. Validate against the SAME live view query-utxo serves — the snapshot UTxO
    // PLUS the follow loop's post-snapshot overlay (POOL-1/STOR-1) — so submit-validation, queries
    // and block application never diverge: a post-snapshot output is spendable, and a snapshot
    // output already spent on-chain is correctly rejected rather than admitted and diffused
    // forever.
    // CONS-2: a monitor that phase-1-validates each adopted block against the live UTxO. Monitor
    // mode (default) logs divergences without blocking adoption, so a soak can confirm bean's
    // phase-1 agrees with the network on real blocks before enforce mode is enabled (enforcing
    // before that risks halting on a valid block — see BlockValidator).
    BlockValidator blockValidator = null;
    HeaderMonitor headerMonitor = null;
    if (snapshotStateBytes != null && snapshotUtxo != null && rawUtxo != null) {
      Validators v =
          buildSnapshotValidators(
              snapshotStateBytes,
              snapshotUtxo,
              mempool,
              networkId,
              network,
              enforceValidation,
              enforceBootstrapWitnesses,
              basePoint,
              target,
              praos);
      blockValidator = v.blockValidator();
      headerMonitor = v.headerMonitor();
    } else if (cfg.leiosWire() != NodeConfig.LeiosWire.NONE
        && snapshotUtxo != null
        && shelleyGenesis.isPresent()) {
      // WP6 — the snapshot-less from-genesis Leios path: arm full Conway/Dijkstra phase-1
      // validation from the GENESIS-seeded pparams + the live folded UTxO view, mirroring the
      // snapshot path above. Without this the mempool stays relaxed forever and the EB producer
      // refuses to forge (LeiosProducerNotifier gates on isFullValidationEnabled). The pparams are
      // the shelley-genesis scalars (the deployed values on a fresh create-testnet-data net;
      // Babbage/Conway-era additions absent ⇒ those checks inert — see
      // ShelleyGenesis.protocolParams). The UTxO view is the SAME live folded view query-utxo
      // serves, which keeps folding as the node catches up — admission validates against the view
      // at submit time, exactly like the snapshot path. SlotTime derives from the LOADED genesis
      // systemStart (never the name-keyed constant), so a respin/restart cannot skew phase-2
      // validRange conversion.
      // M9.2 P3 (§7) — dual-state full-validation admission. snapshotUtxo.liveView() resolves each
      // input through the CURRENT selected fork the multi-fork follower publishes via
      // SnapshotUtxoLsm.adoptHandle. On a Leios net that fork is the certified-EB fold P2's
      // EbFoldingBlockSink applied (the RB txs THEN the certified EB's closure, gated by Gate B),
      // so
      // promoting the mempool to full validation over this view makes admission validate against
      // the
      // DUAL STATE (RB + EB-tx) — the same authoritative state the fold produces, not the bare RB
      // tip. A mempool tx spending an EB-produced output is admitted; one double-spending an
      // EB-consumed input is rejected (pinned by Regression_leios_mempool_dual_state_admission).
      // Off-Leios (leiosWire == NONE) this branch is not taken and the snapshot path arms the plain
      // tip view — unchanged. The live dual-state realization is the multi-fork sink's published
      // view (§6.3), not the D2 LeiosDualLedgerState unit, which stays the tested-only seam.
      armFromGenesisMempool(mempool, snapshotUtxo.liveView(), shelleyGenesis.get(), networkId);
    }

    // (The experimental mmap-backed LedgerDb / MmappedUtxo has been retired per ADR-0010 / STOR-9 —
    // it was lossy, and RawUtxoStore is the clean off-heap successor; storage is a ledger-free
    // leaf.)

    // #157 WP-C/D/F — consistent ledger-state checkpoint resume (default-OFF, fail-closed). Read
    // the
    // rollout mode once; when ON, load + validate any on-disk LedgerCheckpoint against the
    // overlay's
    // resumed frontier + the #78 η checkpoint + the settled chain (LedgerCheckpointResume.validate
    // —
    // fails CLOSED to empty on any mismatch/corruption). ledgerResume is present only when ALL four
    // predicates hold. TRUST mode resumes σ+gov+η in lockstep with the overlay; VERIFY mode still
    // fresh-folds for leadership and only cross-checks the resume (below), so a latent resume bug
    // can
    // NEVER reach forging (a wrong resumed σ is the #149 wedge on live mainnet).
    final LedgerCheckpointResume.Mode ledgerCheckpointMode = LedgerCheckpointResume.mode();
    Optional<LedgerCheckpointResume.Validated> ledgerResume = Optional.empty();
    if (ledgerCheckpointMode.enabled() && snapshotStateBytes != null && snapshotUtxo != null) {
      ledgerResume =
          LedgerCheckpointResume.validate(
              LedgerCheckpointStore.load(dbDir),
              chainDb,
              snapshotUtxo.currentPoint(),
              PraosNonceCheckpoint.readForResume(PraosNonceCheckpoint.defaultPath(dbDir)));
    }
    final boolean trustResume =
        ledgerCheckpointMode == LedgerCheckpointResume.Mode.TRUST && ledgerResume.isPresent();

    // A reloaded overlay may put us past the snapshot. Resuming from its checkpoint is safe ONLY
    // for a pure relay — OR a producer with a validated #157 checkpoint (σ+gov+η resume in
    // lockstep,
    // trustResume). Otherwise a live ledger state tracker (producer/leadership/σ) must fresh-fold
    // so
    // the σ state and the UTxO stay at the same point — its delegation/reward state is snapshot-
    // seeded and fold-advanced, so resuming the UTxO ahead of an un-persisted σ freezes σ at the
    // snapshot epoch and false-rejects canonical blocks on leadership (#157, the #149 wedge). See
    // OverlayResumePolicy.
    // OverlayResumePolicy outcome: the (possibly checkpoint-advanced) snapshotPoint, plus whether
    // σ/gov resume from the #157 checkpoint (TRUST mode with a validated checkpoint AND the overlay
    // kept) vs snapshot-seeded.
    OverlayResume overlayResume =
        resumeSnapshotOverlay(
            snapshotUtxo, basePoint, snapshotStateBytes, trustResume, chainDb, snapshotPoint);
    snapshotPoint = overlayResume.snapshotPoint();
    final boolean sigmaResume = overlayResume.sigmaResume();

    // Snapshot-less (from-genesis) net (e.g. magic-164): there is no snapshot base to rebuild over,
    // so the analogous reset returns the overlay to GENESIS and the follow re-advances it from slot
    // 0. We reset ONLY on a genuine divergence — a checkpoint that is NOT on the chain the local
    // store holds (an empty/wiped store under a non-genesis checkpoint, or an abandoned fork at the
    // checkpoint's slot). A benign checkpoint-lag — the overlay checkpoint trails the chain-store
    // tip but the store DOES hold a block at the checkpoint's (slot, hash) — must NOT reset: that
    // is
    // the normal non-clean-shutdown case (live: checkpoint slot 2330685 vs chain-store tip
    // 2331687),
    // and resetting on it forced a full from-genesis re-follow on EVERY restart that never
    // completed
    // before the next drop, so query utxo served almost nothing (magic-164, 2026-06-26). On a
    // benign
    // lag the follow instead resumes at the checkpoint and re-applies the small lag-gap forward
    // from
    // the local chain store (a fast catch-up). The overlay-AHEAD case is already reconciled by the
    // #74 realign heal on the first connection, so this is the rare genuine-divergence path only.
    // The reconcilability rule is the pure GenesisOverlayResume decision (unit-tested in
    // isolation),
    // with onChain wired to a chain-store membership lookup (slot + hash match a stored block).
    // (A never-flushed fresh overlay never enters this branch — overlayResumed is false.)
    if (snapshotUtxo != null && basePoint == null && overlayResumed) {
      reconcileFromGenesisOverlay(snapshotUtxo, chainDb, dbDir);
    }

    logUtxoOverlayHealth(snapshotUtxo, chainDb);
    // N2C query surface a cardano-cli talks to over the socket. See N2cWiring; the
    // NodeToClientServer
    // socket lifecycle stays below in the try-with-resources.
    Long n2cSystemStartMs = n2cSystemStartMillis(target, shelleyGenesis);
    N2cWiring.QueryDispatch n2c =
        N2cWiring.buildQueryDispatch(
            snapshotStateBytes, snapshotUtxo, reader, target.magic(), chainDb, n2cSystemStartMs);
    SnapshotNodeQueryState snapshotQueryState = n2c.snapshotQueryState();
    ChainNodeQueryState chainQueryState = n2c.chainQueryState();
    LocalStateQueryDispatcher queries = n2c.queries();
    // K-OBSOLETE: the single-peer header monitor refuses (enforce) every header once the ledger has
    // ENACTED a protocol major bean does not support — upstream's ObsoleteNode envelope check.
    if (headerMonitor != null && snapshotQueryState != null) {
      headerMonitor.setEnactedProtocolMajor(enactedProtocolMajor(snapshotQueryState));
    }

    AtomicBoolean running = new AtomicBoolean(true);
    AtomicBoolean relayHealthReady =
        RelayClientWiring.startRelayProducerHealthGate(cfg, target, reader, running);

    // The σ-fold census surface. The stake fold drops a transaction it cannot apply rather than
    // wedging the follow (LedgerStateTracker.recordFoldFailure) — a deliberate liveness choice, but
    // one whose cost (delegations / registrations / pool params / withdrawals permanently missing
    // from σ) used to leave nothing behind but a single stderr line. Publishing the tracker here
    // lets the ALWAYS-ON status loop below re-print the running count every 30s for as long as the
    // node runs, so a σ hole cannot scroll away. The tracker is built much later in the boot, hence
    // the holder; until then (and on a node with no σ tracker at all) the loop prints nothing
    // extra,
    // and a clean fold prints nothing either — the line only ever appears when σ is actually
    // diverging.
    java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> sigmaFoldReport =
        new java.util.concurrent.atomic.AtomicReference<>();
    // L-CERT observe-only: the certificate verdict counters ride the same 30s line, and the same
    // tick pre-builds the current epoch's committee so it is cached before the boundary.
    final java.util.concurrent.atomic.AtomicReference<LeiosCertObservation> certObservationReport =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicReference<Runnable> certCommitteeWarmer =
        new java.util.concurrent.atomic.AtomicReference<>();

    startMemoryReportLoop(running, sigmaFoldReport, certObservationReport, certCommitteeWarmer);

    // Periodic UTxO-overlay checkpoint: persist the live overlay on the follow cadence, not only at
    // shutdown. Without this the on-disk checkpoint trails the chain-store tip by however far the
    // overlay advanced since the last clean exit — so after a non-clean shutdown the lag-gap a
    // restart must re-apply grows unbounded (on a from-genesis net it could span the whole chain).
    // Checkpointing every minute keeps the lag (and hence any restart catch-up) small. persist() is
    // synchronized against apply(), so it serializes safely with the follow loop's block-apply; it
    // folds + flushes + compacts + checkpoints, which is why this runs on its own cadence rather
    // than per block. Skipped when there is no overlay (a pure relay with no UTxO view).
    // ADR-0023 A1: the multi-fork follow sink (set below, ~the followSink composition) owns the
    // volatile UTxO window in adoptHandle mode, so it — not the SnapshotUtxoLsm directly — drives
    // the
    // durable fold + checkpoint. The periodic + shutdown checkpoint persist through it when present
    // (else the legacy SnapshotUtxoLsm.persist for the non-SnapshotUtxoLsm / persist-only paths).
    final java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    // #157 WP-D: the settled σ+gov checkpointer, set below once the trackers are built. Read on the
    // 60s overlay-checkpoint cadence + the node-shutdown hook to (re)write the LedgerCheckpoint at
    // the
    // settled tip, alongside the UTxO Option-C + #78 η checkpoints. Null (no writes) when the
    // feature
    // is OFF or no snapshot/tracker is active.
    final java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer>
        ledgerCheckpointerRef = new java.util.concurrent.atomic.AtomicReference<>();
    startOverlayCheckpointLoop(
        snapshotUtxo, chainDb, multiForkSinkRef, ledgerCheckpointerRef, running);

    // Optional history truncation (ADR-0020): prune settled segments older than the retention
    // window
    // so the on-disk store stays bounded. Archival (the default) starts no pruner. The prune floor
    // is
    // our UTxO-overlay checkpoint slot, so we never prune the point a restart resumes from.
    final LiveUtxo overlayForPrune = snapshotUtxo;
    final java.util.function.LongSupplier foldFrontierSlot =
        () ->
            overlayForPrune != null && overlayForPrune.currentPoint() != null
                ? overlayForPrune.currentPoint().slot()
                : Long.MAX_VALUE;
    HistoryRetention.startPruner(
        HistoryRetention.policy(cfg.historyRetention(), target),
        chainDb,
        // The Leios EB tx sidecar shares the chain's retention horizon (null off a Leios net), so
        // a non-archival node drops certified and uncertified EB history with the blocks.
        ebTxStore,
        foldFrontierSlot,
        running::get);
    // S-EBTX-GROW: under ANY retention, including the archival default, collect the EBs no settled
    // CertRB certified — upstream's volatile LeiosDb partition. Certified closures stay, like
    // upstream's immutable partition and like the settled blocks that reference them. Inert off a
    // Leios net, and until the boot re-fold has rebuilt the certified set.
    if (ebTxStore != null) {
      HistoryRetention.startEbTxCollector(ebTxStore, chainDb, foldFrontierSlot, running::get);
    }
    // The shared ConsumerRegistry + DiffusionTracker are constructed EARLIER (before
    // startRelayClients, A2) so the relay-egress serve path is instrumented too — the serve paths
    // (RelayServer inbound + MultiPeerFollower outbound duplex + the producer→relay egress) feed
    // the
    // tracker announce/pull timings via LoggingChainReader → forge-diffusion.csv.
    // Periodic consumer summary (~30s): consumers=N parked=P fetched-last-window=F median
    // RequestNext interval=… — observability only, throttled, no behaviour change.
    ConsumerSummaryLogger.start(consumers, running::get);
    // A2.4 of the de-static plan: the process-wide tx-ingest registry, passed explicitly to every
    // owner that used to hardwire TxIngestActivity.shared() internally (RelayServer, MetricsServer)
    // — always shared() here, so behaviour is byte-identical; a fresh instance would split the
    // registry TxSubmission2Server's own defaults still report to, silently blinding /metrics.
    final TxIngestActivity ingest = TxIngestActivity.shared();
    try (NodeToClientServer localClient =
            new NodeToClientServer(socket, target.magic(), mempool, queries, reader);
        // Stage 3 inbound: when --listen is set, accept inbound N2N peers and serve each our chain
        // (and pull their txs into the shared mempool), so the network syncs our forged blocks by
        // dialing us. A null resource is a no-op in try-with-resources (outbound-only otherwise).
        RelayServer relay =
            listenPort > 0
                ? new RelayServer(
                    listenPort,
                    target.magic(),
                    reader,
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
      localClient.start();
      if (relay != null) {
        // Wired BEFORE start(): accepting connections before the registry is set would race one
        // connection onto the default (harmless here, since both resolve to shared(), but the
        // ordering is the one that matters once a caller ever wires a non-default registry).
        relay.ingestActivity(ingest);
        relay.start();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "📡 N2N relay listening on port %d — inbound peers sync our chain (forged blocks"
                    + " diffuse to whoever dials us)",
                relay.port()));
      }
      // Live performance metrics surface (opt-in via --metrics-port; lode/plan/live-performance-
      // framework.md §4 C8). LiveMetrics opens its own RecordingStream over the bean.block events
      // and
      // aggregates the propagation/adoption CDFs; MetricsServer exposes them on /metrics; a
      // periodic
      // thread logs the one-line summary. All null (and zero overhead) when the port is 0. Declared
      // final here so the shutdown hook can close them.
      final LiveMetrics liveMetrics = metricsPort > 0 ? new LiveMetrics(2048) : null;
      // A-MED-19: bind LOOPBACK unless --metrics-bind/BEAN_METRICS_BIND names an interface. The
      // endpoint is unauthenticated producer telemetry; it used to bind the wildcard address while
      // this line advertised `localhost`, inviting the operator to skip the firewall rule.
      final MetricsServer metricsServer =
          liveMetrics != null
              ? new MetricsServer(
                  metricsPort,
                  cfg.metricsBind(),
                  liveMetrics::snapshot,
                  ingest,
                  () -> MetricsServer.MempoolGauges.of(mempool),
                  () ->
                      PeersJson.render(consumers, sharedRtt, ingest, peerCandidates.get()),
                  // O-PEERS: /peers does NOT inherit --metrics-bind. Off-box it is withheld
                  // unless the operator opted in separately with --peers-expose.
                  cfg.peersExpose())
              : null;
      if (liveMetrics != null) {
        liveMetrics.start();
        metricsServer.start();
        NodeBootstrap.startSummaryLoop(liveMetrics, running::get);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "📈 live metrics on http://%s/metrics (one-line summary every 10s)",
                metricsServer.endpoint()));
        if (metricsServer.exposedOffBox()) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⚠ metrics endpoint %s is UNAUTHENTICATED and reachable off-box (--metrics-bind)"
                      + " — firewall it to the scraper%s",
                  metricsServer.endpoint(),
                  metricsServer.peersServed()
                      // O-PEERS: say which of the two is published, never assume the operator
                      // knows /peers rode along with the metrics bind.
                      ? ", and --peers-expose PUBLISHES this producer's peer topology there"
                      : " (/peers is withheld; --peers-expose publishes it)"));
        }
      }
      Path servedSocket = socket;
      // The Mithril signer stops FIRST, from inside this hook, instead of registering a second
      // unordered hook of its own — unordered hooks run CONCURRENTLY, so the signer could read a
      // closing ImmutableDb (A-MED-22, related Low). Set by the signer start-up below; a node
      // without the signer leaves it null and the step is a no-op.
      final java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop =
          new java.util.concurrent.atomic.AtomicReference<>();
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    running.set(false);
                    // A-MED-22: every step is ISOLATED. These are all failure-capable (persistUpTo
                    // throws transiently — the periodic checkpoint loop above guards and retries it
                    // for exactly that reason), and an unguarded throw killed the hook thread, so
                    // chainDb.close()/ebTxStore.close()/rawUtxo.close() never ran: an unclean
                    // ImmutableDb close, an unflushed last-k sidecar and #193 EB sidecar, and a
                    // staler resume on the next boot. A failure now logs; the rest still run.
                    runIsolatedShutdownSteps(
                        List.of(
                            new ShutdownStep(
                                "stop mithril signer",
                                () -> {
                                  Runnable stop = mithrilSignerStop.get();
                                  if (stop != null) {
                                    stop.run();
                                  }
                                }),
                            new ShutdownStep(
                                "close metrics server",
                                () -> {
                                  if (metricsServer != null) {
                                    metricsServer.close();
                                  }
                                }),
                            new ShutdownStep(
                                "close live metrics",
                                () -> {
                                  if (liveMetrics != null) {
                                    liveMetrics.close();
                                  }
                                }),
                            new ShutdownStep(
                                "final UTxO-overlay checkpoint",
                                () -> {
                                  // Option C: bound the shutdown checkpoint to the chain store's
                                  // DURABLE (immutable) tip too — even a clean close leaves the
                                  // ChainDb's < k volatile fragment unflushed (ChainDb.settleLoop
                                  // close-drain settles only beyond k), so a live-tip checkpoint
                                  // here would also realign on the next start. Read the durable tip
                                  // before chainDb.close() below.
                                  long durableSlot =
                                      chainDb.immutable().tipSlot().orElse(Long.MIN_VALUE);
                                  MultiForkUtxoSink finalSink = multiForkSinkRef.get();
                                  if (finalSink != null) {
                                    // ADR-0023 A1: fold + checkpoint via the multi-fork sink,
                                    // bounded to the tip.
                                    finalSink.persistUpTo(durableSlot);
                                  } else if (snapshotUtxo != null) {
                                    // checkpoint ≤ durable tip → RESUME
                                    snapshotUtxo.persistUpTo(durableSlot);
                                  }
                                }),
                            new ShutdownStep(
                                "final settled ledger checkpoint",
                                () -> {
                                  // #157 WP-D: final settled σ+gov checkpoint at the same durable
                                  // tip (best-effort; self-gated on the #78 η checkpoint, so
                                  // never a torn set). A SIGKILL/OOM that skips this hook just
                                  // leaves a stale/absent bundle ⇒ the next boot fresh-folds.
                                  SettledLedgerCheckpointer finalLedgerCk =
                                      ledgerCheckpointerRef.get();
                                  if (finalLedgerCk != null) {
                                    finalLedgerCk.advance(chainDb);
                                  }
                                }),
                            new ShutdownStep(
                                "close raw UTxO store",
                                () -> {
                                  if (rawUtxo != null) {
                                    rawUtxo.close(); // release the mmap'd off-heap UTxO segments
                                  }
                                }),
                            new ShutdownStep(
                                "close EB tx sidecar",
                                () -> {
                                  if (ebTxStore != null) {
                                    ebTxStore.close(); // #193: flush + close the EB tx-body sidecar
                                  }
                                }),
                            new ShutdownStep("close chain db", chainDb::close)));
                  },
                  "node-shutdown"));
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🫘 cardano-bean full node: following %s (%s:%d)%s, diffusing the mempool over N2N, "
                  + "serving N2C on %s — point `cardano-cli ... --socket-path %s` here",
              network,
              target.host(),
              target.port(),
              snapshotPoint != null
                  ? " from snapshot slot " + snapshotPoint.slotNo()
                  : " from genesis",
              servedSocket.toAbsolutePath(),
              servedSocket));

      // L-RAT: the governance enactor needs the live treasury pot, but the LedgerStateTracker that
      // owns it is built below. Hand the wiring a supplier over this holder and fill it once the
      // tracker exists; until then it reads 0, which stalls a treasury withdrawal instead of
      // enacting it against an unbounded pot.
      java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> treasurySource =
          new java.util.concurrent.atomic.AtomicReference<>();
      GovernanceWiring govWiring =
          buildGovernance(
              snapshotStateBytes,
              snapshotQueryState,
              network,
              basePoint,
              sigmaResume,
              snapshotUtxo,
              ledgerResume,
              blockValidator,
              mempool,
              () -> {
                LedgerStateTracker tracker = treasurySource.get();
                return tracker == null
                    ? 0L
                    : tracker.ledgerState().pots().map(Pots::treasury).orElse(0L);
              },
              conwayGenesis,
              shelleyGenesis,
              // L-RWPP: the one-shot enactor's pparams also carry rho/tau/a0/nOpt, which the reward
              // calculation must pick up. Late-bound through the same holder as the treasury: the
              // enactor fires on a followed block, long after the tracker is armed below.
              (effectiveEpoch, pp) -> {
                LedgerStateTracker tracker = treasurySource.get();
                if (tracker != null) {
                  tracker.stageEnactedRewardParams(effectiveEpoch, pp);
                }
              });
      SnapshotLedgerStateFactory.GovernanceSeed govSeed = govWiring.govSeed();
      GovernanceTracker governanceTracker = govWiring.governanceTracker();
      ProtocolVersionEnactor pvEnactor = govWiring.pvEnactor();
      GovernanceEnactor govEnactor = govWiring.govEnactor();
      final EpochSchedule govEpochs = govWiring.govEpochs();
      final java.util.function.LongSupplier liveGovActionLifetime =
          govWiring.liveGovActionLifetime();
      VoteDelegationState seedVoteDelegation = govWiring.seedVoteDelegation();
      // The RatifyMonitor block below still captures these copies in its enact/refresh lambdas;
      // blockValidator is reassigned above, so not effectively final — keep the final copies here
      // (the same values buildGovernance captured for its own enact consumer).
      final BlockValidator blockValidatorForEnact = blockValidator;
      final Mempool mempoolForEnact = mempool;

      // Plan 1b/1c: keep the live cert/stake/pool state, per-epoch pool distribution, and
      // pots/rewards current with the followed chain — seeded from the snapshot. This is the source
      // the Praos leadership validation will consume past the snapshot epoch (removing the header
      // monitor's epoch-boundary pause) and the epoch reward engine. Seeding the incremental stake
      // scans the snapshot UTxO once (O(n)); gated to Preview/Preprod (linear epoch schedule, f =
      // 1/20). Defensive: a SNAPSHOT seeding failure disables the tracker, never the node. A
      // from-genesis seeding failure does NOT (BEAN-ADR-20260817-06): --shelley-genesis was
      // supplied, so it throws — on a warm boot nothing else parses the genesis, and the
      // snapshot-less boot's relaxed mempool means requireProducerValidationStateSource below
      // cannot catch a null tracker either.
      LedgerStateTracker ledgerStateTracker =
          buildLedgerStateTracker(
              snapshotStateBytes,
              snapshotUtxo,
              network,
              target.magic(),
              shelleyGenesis,
              shelleyGenesisJson,
              // #157 WP-C: on a TRUST resume, restore σ from the checkpoint at settledPoint (+ re-
              // derive incremental stake from the resumed overlay) instead of snapshot-seeding; the
              // boot replay then folds only (settledPoint, tip]. Empty ⇒ the unchanged snapshot
              // seed.
              sigmaResume ? ledgerResume : Optional.empty(),
              genesisGovActionLifetime, // sigma-8b
              securityParamK); // K-KPARAM: the undo log covers exactly what the store admits
      // Stateful rules must never be conditionally left unarmed on a producer that can admit and
      // forge transactions. Abort explicitly before any source/require pair is wired: arming a
      // null source would fail every affected transaction, while silently skipping require would
      // admit transactions without the rule. Follow-only monitors retain their diagnostic posture,
      // and a relaxed producer remains governed by the existing forge-safe readiness gate.
      requireProducerValidationStateSource(
          producerMode,
          mempool.isFullValidationEnabled(),
          ledgerStateTracker != null,
          "certificate/reward ledger state");
      requireProducerValidationStateSource(
          producerMode,
          mempool.isFullValidationEnabled(),
          governanceTracker != null,
          "governance state");
      // Publish the live σ tracker to the always-on status loop (see sigmaFoldReport above) so the
      // σ-fold census — including any drop the boot replay already recorded on this same
      // LedgerState — is re-reported every 30s instead of scrolling away.
      treasurySource.set(ledgerStateTracker); // L-RAT: arm the governance enactor's treasury pot
      sigmaFoldReport.set(ledgerStateTracker);
      wireLedgerStateIntoMempool(ledgerStateTracker, mempool, blockValidator);

      // #204: the forge's mempool-readiness point is deliberately NOT seeded here. The boot replay
      // below has not run yet, so the chain tip at this instant is exactly the stale-derived-state
      // situation the gate exists to catch. It is seeded after every replay path completes — see
      // seedMempoolReadiness.

      // #157 WP-D: arm the INDEPENDENT settled-frontier σ+gov checkpointer (mirrors #78's
      // SettledNonceCheckpointer for η). It owns its OWN σ+gov trackers — seeded identically to the
      // live ones (restore-on-TRUST / snapshot-seed) but NOT shared (the live pair runs at the
      // volatile tip; these lag at the settled tip, the point the LedgerCheckpoint must key to).
      // The
      // 60s cadence + shutdown hook drive its advance() (set above via ledgerCheckpointerRef).
      // Cost:
      // a second σ+gov seed + fold — opt-in behind the default-OFF flag, owner-gated per network.
      if (ledgerCheckpointMode.enabled()
          && snapshotStateBytes != null
          && snapshotUtxo != null
          && ledgerStateTracker != null
          && governanceTracker != null) {
        try {
          LedgerStateTracker settledSigma =
              buildLedgerStateTracker(
                  snapshotStateBytes,
                  snapshotUtxo,
                  network,
                  target.magic(),
                  shelleyGenesis,
                  shelleyGenesisJson,
                  sigmaResume ? ledgerResume : Optional.empty(),
                  genesisGovActionLifetime, // sigma-8b
                  securityParamK); // K-KPARAM
          GovernanceTracker settledGov;
          if (sigmaResume) {
            var gc = LedgerCheckpointResume.restoreGovernance(ledgerResume.get());
            settledGov =
                new GovernanceTracker(
                    gc.gov(), gc.voteDelegation(), govEpochs::epochOf, liveGovActionLifetime);
          } else if (govSeed != null) {
            settledGov =
                new GovernanceTracker(
                    govSeed.seed().govState(),
                    seedVoteDelegation,
                    govEpochs::epochOf,
                    liveGovActionLifetime);
          } else {
            settledGov = new GovernanceTracker();
          }
          LedgerPoint settledSeedPoint =
              sigmaResume ? ledgerResume.get().settledPoint() : basePoint;
          if (settledSigma != null && settledSeedPoint != null) {
            ledgerCheckpointerRef.set(
                new SettledLedgerCheckpointer(settledSigma, settledGov, dbDir, settledSeedPoint));
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "↻ #157 %s: settled σ+gov checkpointer armed (seeded at slot %d) — writes the"
                        + " LedgerCheckpoint at the settled tip on the 60s cadence + shutdown",
                    ledgerCheckpointMode, settledSeedPoint.slot()));
          }
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "↻ #157 settled checkpointer disabled (writes off this run): " + e);
        }
      }

      // #117 from-genesis CertState rebuild. The from-genesis tracker (above) is seeded at GENESIS
      // —
      // epoch 0, bootstrap pool only — but the durable UTxO overlay makes the live follow RESUME
      // FROM THE TIP, not genesis. The tracker is a follow BlockSink, so without this it would
      // never
      // fold the historical pool-registration / stake-delegation certs (registered far behind the
      // tip) and every pool would read registered=false / σ=0 — a from-genesis producer could never
      // be VRF-elected. Replay the local durable chain (ChainDb, genesis→tip) through the tracker
      // now, BEFORE the follow starts, to rebuild the CertState. Fold-only (the blocks are settled/
      // trusted locally — no re-validation), CertState-only (the persisted UTxO overlay is already
      // correct and untouched), and idempotent per point (the follow's resume re-application skips
      // what this folded). A no-op on a true cold from-genesis boot (an empty store). Guarded to
      // the
      // from-genesis path only — a snapshot-bootstrapped tracker is seeded near the tip already.
      if (snapshotStateBytes == null && shelleyGenesis.isPresent() && ledgerStateTracker != null) {
        rebuildFromGenesisCertState(
            chainDb, ledgerStateTracker, ebTxStore, cfg.leiosWire(), target, configuredRoots);
      }

      FromGenesisEpochNonce fromGenesisEpochNonce =
          buildFromGenesisEpochNonce(
              producerMode, snapshotStateBytes, shelleyGenesis, shelleyGenesisFile, chainDb);

      startMithrilSigner(
          cfg,
          target,
          shelleyGenesis,
          chainDb,
          ledgerStateTracker,
          poolKeysDirs,
          dbDir,
          mithrilSignerStop);

      bindLiveLedgerIntoQueries(
          snapshotQueryState,
          chainQueryState,
          ledgerStateTracker,
          governanceTracker,
          networkId,
          snapshotStateBytes);

      startStakeConsistencyCheck(ledgerStateTracker, snapshotUtxo, running);

      // P2P (--ledger-peers): curate the multi-peer follow set from the governor's sources — the
      // --peers roots plus stake-weighted, DNS-resolved ledger-pool relays. The governor selects;
      // the multi-peer follower connects. The selection is wrapped in a supplier so the follow
      // re-samples it periodically (LIVE churn — eclipse resistance): each cycle re-rolls the
      // stake-weighted sample and re-resolves DNS, and snapshot pools that re-register on-chain
      // gain relays (the snapshot reward-state row carries none) and so become selectable.
      java.util.function.Supplier<List<String>> ledgerPeerSupplier = null;
      // #59: the per-cycle GovernorPeers, cached inside the ledger-peer supplier below so its
      // big-ledger backbone (.bigLedger()) is visible to the follower's FLAG/ENFORCE
      // trim-protection
      // (setBigLedgerView). Both final + always declared so the followMultiPeer call can pass the
      // view unconditionally; the view returns empty until the supplier first seeds the cache (and
      // empty forever on the static --peers path, where there is no backbone to protect).
      final java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.node.p2p.GovernorPeerProvider.GovernorPeers>
          cachedGovernorPeers = new java.util.concurrent.atomic.AtomicReference<>();
      final java.util.function.Supplier<java.util.Set<String>> bigLedgerView =
          () -> {
            com.zw3rk.bean.node.p2p.GovernorPeerProvider.GovernorPeers gp =
                cachedGovernorPeers.get();
            return gp == null ? java.util.Set.of() : gp.bigLedger();
          };
      if (ledgerPeerTarget > 0 && ledgerStateTracker != null) {
        final List<String> roots = peers; // the --peers roots (may be empty)
        // DNS resolver chain (TP-1/2/3/4), inside-out:
        //  - base: NonBlockingDnsResolver (true cancellable UDP, -Dbean.dns.nonblocking) with the
        //    SystemDnsResolver as its fallback, or the SystemDnsResolver directly (default);
        //  - InstrumentedDnsResolver records each REAL lookup's latency + outcome (p50/p99),
        // wrapped
        //    INSIDE the cache so it measures round-trips, not cache hits;
        //  - CachingDnsResolver (10 min positive / 2 min negative) so the per-60s resample stops
        //    re-resolving the same ~hundreds of relays each reconcile.
        // The dedicated platform-thread pool + tight per-lookup/round timeouts that keep dead-relay
        // blocking off the shared carriers (the #104 contention) live in LedgerPeerDiscovery
        // (TP-2/3).
        final var dnsStats =
            new com.zw3rk.bean.network.protocols.peerselection.DnsResolveStats();
        final com.zw3rk.bean.network.protocols.peerselection.DnsResolver dnsBase =
            Boolean.getBoolean("bean.dns.nonblocking")
                ? new com.zw3rk.bean.network.protocols.peerselection.NonBlockingDnsResolver(
                    (int) Math.max(1L, Long.getLong("bean.dns.lookup.timeout.ms", 1_000L)),
                    new com.zw3rk.bean.network.protocols.peerselection.SystemDnsResolver())
                : new com.zw3rk.bean.network.protocols.peerselection.SystemDnsResolver();
        final var cachingDns =
            new com.zw3rk.bean.network.protocols.peerselection.CachingDnsResolver(
                new com.zw3rk.bean.network.protocols.peerselection.InstrumentedDnsResolver(
                    dnsBase, dnsStats),
                600_000L,
                120_000L,
                System::currentTimeMillis);
        final var dns = cachingDns;
        final var rng = new java.util.Random();
        final var tracker = ledgerStateTracker;
        final int peerTarget = ledgerPeerTarget;
        // Self-loop guard: exclude OUR OWN pools' relays from the ledger-peer sample, so the
        // governor
        // never dials our own registered relay — which, behind the inbound reverse-SSH tunnel,
        // loops
        // straight back to us as a useless self-connection (inflates the inbound surface, syncs
        // nothing). Our pool ids are the producer's cold-key Blake2b-224 hashes.
        final java.util.Set<String> ownPoolIds =
            producerMode ? NodeBootstrap.ownPoolIds(poolKeysDirs, network) : java.util.Set.of();
        // #59: also sample the big-ledger backbone (top-90%-stake pools' relays) and RESERVE it
        // into
        // the follow set, so our forged blocks reach the fast-propagating core directly (the
        // non-stake reach lever — diffusion-reach-and-peer-selection.md §5).
        // `governorPeers().all()`
        // is the dial set (includes the backbone); `.bigLedger()` flows through
        // `cachedGovernorPeers`
        // into the follower's FLAG/ENFORCE trim-protection so the backbone is never shed.
        final int bigLedgerTarget = Math.max(2, peerTarget / 4);
        // #110: floor the all-ledger fill at this many DISTINCT ledger upstreams (0 ⇒ off, the
        // preview/preprod default). leios (magic-164) sets it so the σ-under-credited sqrt sample
        // cannot collapse the multi-peer follow to a single hub.
        final int ledgerPeerMinDistinct = cfg.ledgerPeerMinDistinct();
        ledgerPeerSupplier =
            () -> {
              com.zw3rk.bean.node.p2p.GovernorPeerProvider.GovernorPeers gp =
                  com.zw3rk.bean.node.p2p.GovernorPeerProvider.governorPeers(
                      roots,
                      tracker.ledgerState(),
                      dns,
                      peerTarget,
                      bigLedgerTarget,
                      ownPoolIds,
                      rng,
                      ledgerPeerMinDistinct);
              cachedGovernorPeers.set(gp); // expose this cycle's backbone to setBigLedgerView
              // TP-1 observability: the cumulative DNS lookup distribution + cache hit-rate, once
              // per
              // reconcile (~60s). p50/p99 of REAL lookups is what sizes the tight timeout (TP-3).
              var dnsSnap = dnsStats.snapshot();
              var dnsCache = cachingDns.cacheStats();
              long dnsUnb =
                  com.zw3rk.bean.network.protocols.peerselection.DnsResolveStats
                      .UNBOUNDED_MILLIS;
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "[dns] p50=%s p99=%s p999=%s | n=%d ok=%d empty=%d | cache=%.0f%% (%d hit/%d"
                          + " miss)",
                      dnsSnap.p50Millis() == dnsUnb ? ">10s" : dnsSnap.p50Millis() + "ms",
                      dnsSnap.p99Millis() == dnsUnb ? ">10s" : dnsSnap.p99Millis() + "ms",
                      dnsSnap.p999Millis() == dnsUnb ? ">10s" : dnsSnap.p999Millis() + "ms",
                      dnsSnap.total(),
                      dnsSnap.resolved(),
                      dnsSnap.empty(),
                      dnsCache.hitRate() * 100,
                      dnsCache.hits(),
                      dnsCache.misses()));
              return gp.all();
            };
        peers = ledgerPeerSupplier.get(); // seed the initial follow set (also sizes the registry)
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌐 governor peer set: %d peers (config roots + ledger pools + ~%d big-ledger"
                    + " backbone%s), live churn ON",
                peers.size(),
                bigLedgerTarget,
                ownPoolIds.isEmpty() ? "" : ", excluding " + ownPoolIds.size() + " own pool(s)"));
      }
      // Sticky follow set (#61): keep ~75% of peers across reconciles so they stay hot and our
      // forged blocks have peers to diffuse to the instant we forge (the orphan cause #60 was a
      // 0-pull block whose peers were all freshly churned/cold); re-roll 25% each cycle for eclipse
      // resistance and to pick up newly-registered relays. #76: rank that retention by DELIVERY —
      // protect the peers actually serving us the tip (MultiPeerFollower.servedAtMillis) over the
      // cold/silent ones, instead of dropping by recency-of-addition (the lag-sawtooth cause). The
      // follower doesn't exist yet here, so read its metric through a holder set once it's created.
      final java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef =
          new java.util.concurrent.atomic.AtomicReference<>();
      // #168 (LX2): the shared Dijkstra Leios header-format detector. The follow path (single- or
      // multi-peer) feeds it the format of every header adopted into bean's canonical chain; in
      // --leios-header-mode auto each producing pool's ForgeLoop reads its verdict, so the forge
      // auto-switches 10→12-field the instant the network definitively moves — no flag flip, no
      // redeploy. Created unconditionally (observing is harmless); only a producer in AUTO reads
      // it.
      final com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector =
          new com.zw3rk.bean.consensus.LeiosHeaderFormatDetector();
      // adoption-latency.md Part B / Increment 3: which per-peer signal StickyPeers protects by.
      // ADOPTION (default): last adopted-run delivery (#76) with a 180 s hot window —
      // byte-identical.
      // TIP_DELIVERY: a tip-delivery-lag-derived "served at" (fast deliverers look freshly served),
      // with a small hot window that acts as the lag cutoff so a peer within it of the fastest
      // deliverer is protected and the slower ones churn first.
      final boolean rankByTipDelivery = cfg.peerRank() == NodeConfig.PeerRankMode.TIP_DELIVERY;
      final long stickyHotWindowMillis = rankByTipDelivery ? 3_000L : 180_000L;
      final java.util.function.ToLongFunction<String> peerServedAt =
          p -> {
            MultiPeerFollower f = followerRef.get();
            if (f == null) {
              return Long.MIN_VALUE;
            }
            return rankByTipDelivery ? f.tipDeliveryServedAtMillis(p) : f.servedAtMillis(p);
          };
      // #144 follow stability: the peers actually connected right now are the retention base for
      // the
      // proactive churn — a peer PeerHealth just evicted is no longer connected, so it frees its
      // slot
      // for a fresh top-up on the next poll (DEAD-eviction latency unchanged; no dead peer
      // lingers).
      final java.util.function.Supplier<java.util.Set<String>> liveConnectedPeers =
          () -> {
            MultiPeerFollower f = followerRef.get();
            return f == null ? java.util.Set.of() : f.connectedPeers();
          };
      // #144: drive the proactive follow-set churn on the slow PeerSelection/Churn.hs cadence
      // (deadline 3300 s + jitter, configurable) instead of re-rolling 25 % of the set every ~60 s
      // reconcile — the every-few-slots peer thrash that kept the adopted tip stale. Retention is
      // keyed on real tip-delivery (peerServedAt); DEAD peers are still evicted fast by PeerHealth.
      // --churn-interval-seconds 0 reverts to the legacy per-reconcile fast churn (instant
      // rollback).
      final int churnIntervalSeconds = cfg.churnIntervalSeconds();
      final java.util.function.Supplier<List<String>> ledgerStickyPeers;
      if (ledgerPeerSupplier == null) {
        ledgerStickyPeers = null;
      } else if (churnIntervalSeconds <= 0) {
        ledgerStickyPeers =
            com.zw3rk.bean.node.p2p.StickyPeers.wrap(
                ledgerPeerSupplier, ledgerPeerTarget, 0.25, peerServedAt, stickyHotWindowMillis);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌀 follow-set churn: LEGACY 25%%-per-reconcile fast churn"
                    + " (--churn-interval-seconds 0)"));
      } else {
        var churnCadence =
            com.zw3rk.bean.network.protocols.peerselection.ChurnCadence.forInterval(
                churnIntervalSeconds * 1000L, System::currentTimeMillis, new java.util.Random());
        ledgerStickyPeers =
            com.zw3rk.bean.node.p2p.StickyPeers.cadenced(
                ledgerPeerSupplier,
                ledgerPeerTarget,
                churnCadence,
                liveConnectedPeers,
                peerServedAt,
                stickyHotWindowMillis,
                System::currentTimeMillis);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌀 follow-set churn: slow cadence ~%ds (+jitter), tip-delivery-keyed,"
                    + " DEAD-fast-evict (#144)",
                churnIntervalSeconds));
      }

      java.util.function.Supplier<List<String>> dynamicPeers =
          resolveDynamicPeers(cfg, ledgerStickyPeers, peers, target, ledgerPeerTarget);
      final java.util.function.Supplier<List<String>> dynamicPeersFinal = dynamicPeers;

      serveInboundPeerSharing(relay, dynamicPeersFinal);

      // G1b: feed the live per-epoch stake distribution to the header monitor so leadership (σ) is
      // checked past the snapshot epoch (removing the monitor's epoch-boundary pause). The tracker
      // is a follow-loop BlockSink, so its distribution advances in lock-step with the headers the
      // monitor validates.
      if (headerMonitor != null) {
        headerMonitor.setLiveDistribution(ledgerStateTracker);
      }

      // GOV: wire the live governance state into the phase-1 block monitor so the DisallowedVoters
      // vote check can resolve each voted action's type (it defers to "unknown" until wired). The
      // proposal-deposit/network/treasury GOV checks already run in the monitor regardless.
      if (blockValidator != null && governanceTracker != null) {
        mempool.setGovStateSource(governanceTracker::govState);
        blockValidator.setGovStateSource(governanceTracker::govState);
        mempool.requireGovState();
        blockValidator.requireGovState();
        // ISVALID-GAPS item 2: withdrawals from key-hash accounts need a DRep delegation (PV10-11).
        // The tracker's state holds the parent block's delegations; the validator overlays the
        // block's own. Enforced at admission, monitored on blocks.
        com.zw3rk.bean.ledger.conway.LedgerValidator.DRepDelegationView drepDelegations =
            staker -> governanceTracker.delegationState().delegationOf(staker).isPresent();
        mempool.setDRepDelegations(drepDelegations);
        blockValidator.setDRepDelegations(drepDelegations);
        // The rule is gated on the enacted major (gone in Dijkstra), and the mempool learns it
        // only from the enact sink. Seed it from the served pparams, the block path's own source.
        if (snapshotQueryState != null) {
          try {
            mempool.setProtocolMajor(
                Math.toIntExact(enactedProtocolMajor(snapshotQueryState).getAsLong()));
          } catch (RuntimeException unreadable) {
            // keep the compiled-in default, as the block path's supplier does
          }
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "✓ GOV vote validation wired (DisallowedVoters, monitor mode)");
      }

      RatifyMonitor ratifyMonitor =
          buildRatifyMonitor(
              govWiring.ratifySeed(),
              governanceTracker,
              ledgerStateTracker,
              snapshotQueryState,
              blockValidatorForEnact,
              mempoolForEnact);
      if (ratifyMonitor != null && leiosParamsSchedule != null) {
        // L-GOVPARAM: the enacted ParameterChange updates, per entering epoch, into the schedule.
        ratifyMonitor.setEnactedParameterUpdatesSink(leiosParamsSchedule::enact);
      } else if (leiosParamsSchedule != null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 [leios] no RATIFY monitor on this boot — the governed Leios parameters stay at"
                + " their dijkstra-genesis values; an enacted change is NOT followed (L-GOVPARAM)");
      }

      // ADR-0023 L2.3 A1 (#64): the follower owns a MultiForkUtxo (one LedgerHandle per candidate
      // over the snapshot's shared settled backing) and drives the volatile UTxO window through a
      // MultiForkUtxoSink — which publishes the selected fork to the live N2C view via
      // SnapshotUtxoLsm.adoptHandle. The SnapshotUtxoLsm therefore LEAVES the composite follow sink
      // (its apply/rollback path and adoptHandle cannot coexist — see the handoff "single large
      // swap"): the multi-fork sink takes the UTxO sink slot, the SnapshotUtxoLsm becomes the query
      // view only. The substrate is the same MultiForkUtxo the eager all-candidate fetch (A2) and
      // the O(1) winner adopt (A3) build on. Built only over the real off-heap SnapshotUtxoLsm; the
      // persist-only (no-UTxO) and non-SnapshotUtxoLsm paths fall back to the prior composition.
      MultiForkUtxoSink multiForkSink = null;
      BlockSink utxoSink = snapshotUtxo;
      // #131 — the durable settled frontier the Leios EB fold uses (below) to skip Gate B for
      // already-settled certified EBs on a realign resume. Defaults to a NO-skip sentinel
      // (Long.MIN_VALUE): only the real off-heap SnapshotUtxoLsm has durable settled runs whose
      // flushed watermark can sit AHEAD of the chain-store tip after a REALIGN_TO_TIP restart.
      java.util.function.LongSupplier durableSettledFrontier = () -> Long.MIN_VALUE;
      if (snapshotUtxo instanceof SnapshotUtxoLsm lsm) {
        LedgerPoint forkBase = lsm.currentPoint() != null ? lsm.currentPoint() : basePoint;
        com.zw3rk.bean.storage.MultiForkUtxo forks =
            new com.zw3rk.bean.storage.MultiForkUtxo(lsm.settledBacking(), "main");
        multiForkSink = new MultiForkUtxoSink(forks, "main", lsm, forkBase);
        utxoSink = multiForkSink;
        multiForkSinkRef.set(multiForkSink); // the periodic + shutdown checkpoint persist via it
        // Gate B validates against MultiForkUtxo handles rooted on lsm.settledBacking(); its
        // highestFlushedSlot() is exactly that backing's durable settled frontier — an EB at/below
        // it re-reads its own already-folded spend as a double-spend, so skip Gate B there (#131).
        // (Distinct from lsm.resumePoint(), which realignTo pulls back below the ahead runs.)
        durableSettledFrontier = lsm::highestFlushedSlot;
      }

      // B3.4b (lode/plan/leios-block-adoption-milestone.md): fold each adopted RB's fetched
      // Endorser-Block tx bodies into the UTxO sink, so an EB-carried spend is applied — else the
      // producer's live UTxO is incomplete on a Leios net and it forges double-spends (the
      // from-genesis-utxo-eb-gap defect). The EB txs are captured by the leios producer's fetch
      // sink
      // (built below), resolved lazily via leiosProducerRef; inert (pure RB-only apply) off the
      // Leios
      // path. Independent decorator — composes with the mempool-prune sink
      // (fix/leios-mempool-drain).
      final java.util.concurrent.atomic.AtomicReference<LeiosProducerService> leiosProducerRef =
          new java.util.concurrent.atomic.AtomicReference<>();
      final java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore>
          demoLeiosStoreRef = new java.util.concurrent.atomic.AtomicReference<>();
      // The by-slot Endorser-Block tx-body source, resolved lazily (its backers are built below):
      // CIP wire → the producer's fetch sink; demo wire → the dedicated EB fetch's relay store.
      // Feeds BOTH (a) the UTxO fold (EbFoldingBlockSink, #129) and (b) the mempool EB-tx drain
      // (MempoolPruneBlockSink, MW4/#131). Empty (a no-op) on --leios-wire none.
      final EbFoldingBlockSink.ClosureResolver ebTxsInMemory =
          (slot, ebHash) -> {
            java.util.Optional<java.util.List<byte[]>> cip =
                java.util.Optional.ofNullable(leiosProducerRef.get())
                    .flatMap(lp -> lp.ebTxsFor(slot, ebHash));
            if (cip.isPresent()) {
              return cip;
            }
            return java.util.Optional.ofNullable(demoLeiosStoreRef.get())
                .flatMap(s -> s.txsFor(slot, ebHash));
          };
      // #193 (RCA #189) the live fold's closure resolver: the in-memory sources, the durable
      // sidecar, and the write-through that keeps the two in step (LeiosSidecarClosures.live).
      //
      // The WRITE half is unchanged — resolving an adopted RB's anchored EB tx bodies persists them
      // keyed by (announce slot, EB hash), so the from-genesis boot re-fold replays them after a
      // restart instead of dropping the EB-carried delegations; first-writer-wins, so the two fold
      // sinks sharing this resolver never double-write. The READ half is what was missing: only the
      // BOOT resolver ever called ebTxStore.get, so every restart re-downloaded the EB history it
      // already owned and a closure that WAS durable was invisible to the live fold. Inert when the
      // sidecar is off (non-Leios ⇒ ebTxStore == null ⇒ the bare in-memory resolver).
      final EbFoldingBlockSink.ClosureResolver ebClosure =
          LeiosSidecarClosures.live(ebTxsInMemory, ebTxStore);
      BlockSink foldedUtxoSink = utxoSink;
      // #167/WP7: the CertState/σ tracker needs the SAME EB fold as the UTxO sink — else an
      // EB-carried delegation / pool-reg / stake cert never counts for leadership σ. WP7: the fold
      // is CERTIFICATION-GATED (the upstream rule): an announced EB's txs apply only when the
      // direct-child CertRB is adopted (closure THEN the empty cert block, unvalidated); an EB
      // never certified never reaches the ledger; a cert block whose closure is missing PARKS
      // (throws — the follow retries; never apply-as-empty, upstream bug #2114). The parent
      // announcement resolves from the sink's own registry, else the ChainDb header lookup (a
      // resume right at a cert block).
      java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
          parentAnnouncement =
              hash ->
                  chainDb
                      .get(hash)
                      .flatMap(
                          b -> {
                            try {
                              BlockHeader bh = BlockHeader.decode(b.header());
                              if (!bh.isDijkstra()) {
                                return java.util.Optional.empty();
                              }
                              var praosHeader =
                                  com.zw3rk.bean.consensus.PraosHeader.decode(bh.rawHeader());
                              return praosHeader
                                  .leiosAnnouncement()
                                  .map(
                                      ann -> {
                                        var r =
                                            new com.zw3rk.bean.cbor.CborReader(
                                                java.lang.foreign.MemorySegment.ofArray(ann));
                                        r.readArrayHeader();
                                        return new EbFoldingBlockSink.Announced(
                                            b.slotNo(),
                                            CborSegments.bytes(r.readByteString()));
                                      });
                            } catch (RuntimeException undecodable) {
                              return java.util.Optional.empty();
                            }
                          });
      // WP9: the targeted on-demand closure fetch — a CertRB whose parent's announced closure is
      // not held pulls the EB + txs from the target relay on a short-lived connection, depositing
      // at the standard populate point (demo store → #193 persist → the closure resolver).
      // Never throws; a genuine miss falls back to the loud body-only continue (never a wedge).
      final NetworkTarget fetchTarget = target;
      // MULTI-SOURCE (2026-08-26): the backstop sweeps EVERY closure source, not just --target.
      // It runs after the vote window is already lost, so there is no schedule left to protect and
      // breadth beats timing (the ladder, which IS in-window, rotates one source per rung instead).
      final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources =
          com.zw3rk.bean.node.leios.LeiosClosureSourceResolver.resolve(
              fetchTarget, configuredRoots);
      // SELF-DIAGNOSING FETCH (2026-08-30): every dial is journaled — source, outcome, elapsed —
      // and the concession banner summarizes the campaign instead of a bare attempt count. The
      // 00:28Z body-only loss could not be root-caused because connectivity, timing and fetch-path
      // failures all collapsed into "after 3 targeted fetch attempts". Observability only: same
      // sweep, same order, same timeouts; log volume and memory are bounded per EB (journal doc).
      final com.zw3rk.bean.node.leios.LeiosClosureFetchJournal closureFetchJournal =
          new com.zw3rk.bean.node.leios.LeiosClosureFetchJournal();
      EbFoldingBlockSink.ClosureFetcher targetDial =
          (announceSlot, ebHash) -> {
            var store = demoLeiosStoreRef.get();
            if (store == null) {
              return false;
            }
            try {
              return closureSources.sweep(
                  new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(
                      announceSlot, ebHash),
                  com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                      .TARGETED_REPLY_TIMEOUT_NANOS,
                  (source, point, replyTimeoutNanos) ->
                      com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                          .fetchClosureOutcome(
                              source.host(),
                              source.port(),
                              source.magic(),
                              point,
                              store,
                              replyTimeoutNanos),
                  closureFetchJournal);
            } catch (RuntimeException never) {
              // ClosureFetcher contract: NEVER throws. fetchClosure already swallows
              // connection/protocol
              // failures internally (returns false); this backstop keeps any future fetchClosure
              // regression from escaping into the fold sink and wedging the follow — a miss is
              // handled
              // loudly by the body-only continue + the shared per-EB closure budget. (DEF-5: KEEP.)
              return false;
            }
          };
      // ONE budget per certified EB, spent across BOTH fold sinks. The UTxO and σ folds are
      // separate
      // EbFoldingBlockSink instances that each ran their own 3-round obtain loop, so a certified EB
      // was asked for twice and the two halves could reach DIFFERENT verdicts — measured live: the
      // UTxO sink gave up and folded body-only while σ obtained the same closure moments later, so
      // σ
      // folded transactions the UTxO half never saw. The dial itself is unchanged (the same single
      // --target connection above); only the redundant SECOND campaign is suppressed, and the first
      // sink keeps all of its own retries.
      EbFoldingBlockSink.ClosureFetcher closureFetcher = new LeiosSharedClosureBudget(targetDial);
      // REPAIR (2026-08-26): a conceded closure is no longer terminal. targetDial (NOT the shared
      // budget) is used here on purpose — the budget exists to stop the two fold sinks dialing
      // twice for ONE application, and the repair loop runs long after that application is over.
      final com.zw3rk.bean.node.leios.LeiosClosureRepair closureRepair =
          new com.zw3rk.bean.node.leios.LeiosClosureRepair(
              targetDial,
              (announceSlot, ebHash, certifyingPoint) ->
                  com.zw3rk.bean.node.leios.LeiosRefoldMarker.request(
                      dbDir,
                      "EB "
                          + java.util.HexFormat.of()
                              .formatHex(ebHash)
                              .substring(0, Math.min(12, ebHash.length * 2))
                          + " (announce slot "
                          + announceSlot
                          + ") became obtainable again after a body-only fold"));
      closureRepair.start(running::get);
      // How long a live fold holds rather than conceding a closure. Following latency is
      // recoverable in seconds; a body-only fold is not recoverable without a rebuild.
      final long liveClosureStallMillis =
          Long.getLong("cardano.bean.leios.closure.stallMillis", DEFAULT_CLOSURE_STALL_MILLIS);
      BlockSink foldedLedgerStateSink = ledgerStateTracker;
      // L-GOV: the governance fold needs the SAME certified closure the UTxO and σ folds get. Off
      // the Leios path it stays the bare tracker; on it, the block below wraps it exactly as σ is
      // wrapped, at its existing position in the fan-out, so the sink ORDER — and therefore what
      // the two enactors and the RATIFY monitor read — is unchanged.
      BlockSink foldedGovernanceSink = governanceTracker;
      // The ONE certified-EB closure fault record, shared by BOTH fold sinks (UTxO + σ) so a
      // certified RB both of them see counts once, and read by the periodic Leios status line. A
      // one-shot stderr banner let 2,120 dropped closures run for 32 epochs unnoticed; the counters
      // and the latched first occurrence are what make that impossible to miss again.
      final LeiosClosureDivergence closureDivergence = new LeiosClosureDivergence();
      // L-CERT observe-only record, shared by every fold sink (see LeiosCertObservation).
      final LeiosCertObservation certObservation = new LeiosCertObservation();
      // Hoisted out of the leios-wire block below (which only names the interface type) so the
      // vote-time closure-validate wiring further down can reach the concrete Gate B instance and
      // call its memo-free validateForVote(...). Stays null off the Leios wire.
      LeiosEbValidatingGate concreteEbGate = null;
      if (cfg.leiosWire() != NodeConfig.LeiosWire.NONE) {
        // M9.2 P2 (§6.3): Gate B — phase-1-validate a certified EB's tx closure BEFORE it folds
        // into
        // live UTxO/σ, replacing the unvalidated best-effort fold. ONE shared gate (over the live
        // multi-fork UTxO's selected handle — the state the EB builds on) validates each certified
        // EB
        // ONCE and drives BOTH the UTxO fold and the σ/CertState fold to the same verdict. Default
        // MONITOR (record the disagreement and fold the certified closure anyway — never wedge,
        // WP9); flip to ENFORCE (park the CertRB, inside the fallback window) only after the
        // synthetic divergence soak, owner-gated via -Dcardano.bean.leios.eb.enforce=true (mirrors
        // the header / phase-2 enforce flip, enforcement-flips.md). A ledger-bearing CIP closure
        // never falls back to ACCEPT_ALL when its live handle is unavailable: MONITOR records it
        // BODY_ONLY (and still folds it) and ENFORCE parks it. DEMO is
        // an explicit synthetic-payload profile whose undecodable load entries have no ledger
        // effects and may still be skipped.
        EbFoldingBlockSink.ClosureValidator ebGate;
        // M9.2 enforce-safety: the ONE park → MONITOR auto-fallback tracker, shared by BOTH fold
        // sinks (UTxO + σ) and — crucially — reused across every reconnect, so a
        // persistently-parking
        // CertRB's window state survives the park → reconnect → re-fetch loop (else the counter
        // would
        // reset each reconnect and the guard would never fire). Inert in monitor (the gate never
        // parks). Every wire profile now has a gate; only DEMO selects the explicit synthetic
        // validation profile.
        LeiosParkFallbackTracker parkFallback = new LeiosParkFallbackTracker();
        LeiosEbValidatingGate.Mode ebMode =
            "true".equalsIgnoreCase(System.getProperty("cardano.bean.leios.eb.enforce"))
                ? LeiosEbValidatingGate.Mode.ENFORCE
                : LeiosEbValidatingGate.Mode.MONITOR;
        MultiForkUtxoSink liveForkSink = multiForkSink;
        if (cfg.leiosWire() != NodeConfig.LeiosWire.DEMO) {
          // #204: the gate's validator fails closed on a withdrawal it cannot check, so the live
          // reward-account state is load-bearing for LIVENESS here, not just for correctness —
          // without it every certified EB carrying a withdrawal would be judged invalid.
          java.util.function.Supplier<ProtocolParams> liveEbProtocolParams =
              snapshotQueryState != null
                  ? () ->
                      SnapshotLoader.protocolParamsFromArray(
                          snapshotQueryState.protocolParametersCbor())
                  : shelleyGenesis
                      .<java.util.function.Supplier<ProtocolParams>>map(
                          genesis -> genesis::protocolParams)
                      .orElse(() -> null);
          // H-09 / #204: ledger-bearing CIP construction. Every live dependency is wired before
          // missing-state/undecodable paths fail the closure. MONITOR remains default.
          ebGate =
              concreteEbGate =
                  new LeiosEbValidatingGate(
                      liveForkSink != null ? liveForkSink::selectedHandle : () -> null,
                      ebMode,
                      liveEbProtocolParams,
                      networkId,
                      ledgerStateTracker,
                      ledgerStateTracker::certStateForValidation,
                      governanceTracker != null ? governanceTracker::govState : () -> null);
        } else {
          // The DEMO wire carries synthetic load entries that are not standalone transactions.
          // Name that capability explicitly; it retains #204 reward wiring for any decodable tx.
          ebGate =
              concreteEbGate =
                  new LeiosEbValidatingGate(
                      liveForkSink != null ? liveForkSink::selectedHandle : () -> null,
                      ebMode,
                      ledgerStateTracker);
        }
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🔐 Leios EB Gate B (phase-1 EB-tx validation, M9.2 P2): %s, profile=%s",
                ebMode == LeiosEbValidatingGate.Mode.ENFORCE
                    ? "ENFORCE — parks a CertRB carrying an invalid EB tx (owner-gated, post-soak)"
                    : "monitor — records a divergent EB; the certified closure folds anyway"
                        + " (default; never wedges)",
                cfg.leiosWire() == NodeConfig.LeiosWire.DEMO
                    ? "synthetic-demo"
                    : "ledger-bearing"));
        // P3: the #131 durable settled frontier decides whether Gate B runs at all for a given
        // CertRB. It was invisible during the park-cascade RCA; name it at wiring time (and on
        // the skip path itself, in EbFoldingBlockSink) so "did Gate B run here?" is answerable.
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🧊 Leios Gate B durable settled frontier at wiring: %d (a certified EB at or below"
                    + " it folds UNVALIDATED — #131 realign)",
                durableSettledFrontier.getAsLong()));
        if (ebMode == LeiosEbValidatingGate.Mode.ENFORCE) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🛟 Leios EB park→monitor auto-fallback: a CertRB persistently parking past %d ms"
                      + " converges onto the certificate fold (never a permanent wedge; survives"
                      + " reconnects)",
                  parkFallback.windowMillis()));
        }
        // #131 — both fold sinks share ONE frontier (the UTxO sink's durable settled runs). Safe as
        // a
        // shared supplier because the σ sink (LedgerStateTracker) has NO independent durable
        // frontier:
        // it is re-folded from genesis to the chain-store tip on each boot
        // (FromGenesisCertStateReplay
        // .rebuild), and the chain-store tip is ≤ the UTxO runs' flushed watermark on a REALIGN
        // restart — so σ never leads the UTxO runs, and its per-point idempotency guard makes any
        // below-frontier re-fold a first-time-correct-once no-op.
        EbFoldingBlockSink utxoFoldSink =
            new EbFoldingBlockSink(
                utxoSink,
                ebClosure,
                parentAnnouncement,
                10_000,
                closureFetcher,
                ebGate,
                durableSettledFrontier,
                parkFallback);
        // L-CERT / L-CERTFOLLOW: ONE certificate verifier for every node, producer or not — a
        // committee built from this node's ledger state for the announcing PARENT's epoch, with τ
        // from that epoch's parameters (upstream Forker.applyBlock). The producer's installed
        // committee is NOT used (C1): it is the committee of the epoch bean is in now, with a
        // constant τ, and at a boundary it is the wrong one for a CertRB whose parent is in the
        // epoch before.
        //
        // Observe-only (owner decision 2026-09-27): verdicts are counted on the status line and the
        // certified closure folds regardless; only -Dcardano.bean.leios.cert.enforce acts on them.
        final LeiosLedgerCertVerifier ledgerCertVerifier =
            ledgerCertVerifier(
                ledgerStateTracker,
                snapshotStateBytes == null && shelleyGenesis.isPresent(),
                shelleyGenesis,
                network,
                leiosParamsForEpoch);
        final EbFoldingBlockSink.CertVerifier liveCertVerifier =
            ledgerCertVerifier == null
                ? EbFoldingBlockSink.CertVerifier.NOT_WIRED
                : ledgerCertVerifier;
        if (ledgerCertVerifier != null && ledgerStateTracker != null) {
          final LedgerStateTracker warmTracker = ledgerStateTracker;
          certCommitteeWarmer.set(() -> ledgerCertVerifier.warm(warmTracker.currentEpoch()));
        }
        certObservationReport.set(certObservation);
        utxoFoldSink.setCertVerifier(liveCertVerifier);
        utxoFoldSink.setCertObservation(certObservation);
        utxoFoldSink.setClosureDivergence(closureDivergence);
        utxoFoldSink.setClosureStallMillis(liveClosureStallMillis);
        utxoFoldSink.setClosureRepairQueue(closureRepair);
        // The concession banner reports the journaled campaign (per-source outcomes + elapsed)
        // instead of a bare attempt count — the 2026-08-30 forensic requirement.
        utxoFoldSink.setClosureAttemptSummary(closureFetchJournal::summarize);
        foldedUtxoSink = utxoFoldSink;
        if (ledgerStateTracker != null) {
          EbFoldingBlockSink sigmaFoldSink =
              new EbFoldingBlockSink(
                  ledgerStateTracker,
                  ebClosure,
                  parentAnnouncement,
                  10_000,
                  closureFetcher,
                  ebGate,
                  durableSettledFrontier,
                  parkFallback); // SAME instance as the UTxO sink — shared, reconnect-surviving
          // state
          sigmaFoldSink.setCertVerifier(liveCertVerifier);
          sigmaFoldSink.setCertObservation(certObservation); // one verdict, counted once
          sigmaFoldSink.setClosureDivergence(closureDivergence); // and the SAME fault record
          // Stall ONLY on the UTxO fold. Both sinks share the budget VERDICT but read heldClosure()
          // straight from the store, which the budget cannot intercept. A 120s stall on BOTH let
          // LeiosClosureRepair's background sweep deposit the closure while the UTxO sink conceded
          // body-only, so σ then folded WITH it — the split LeiosSharedClosureBudget exists to
          // prevent. σ stays at 0: it reads the closure once the UTxO stall lands it.
          sigmaFoldSink.setClosureRepairQueue(closureRepair);
          // SAME journal: σ concedes the same shared campaign, so it reports the same forensics.
          sigmaFoldSink.setClosureAttemptSummary(closureFetchJournal::summarize);
          foldedLedgerStateSink = sigmaFoldSink;
        }
        if (governanceTracker != null) {
          // L-GOV: the third fold that must see a certified EB's transactions. Constructed
          // identically to the σ sink — SAME gate (memoized, so it reports one verdict per
          // certified EB, not three), SAME shared fetch budget (keyed by the certified EB, not by
          // the sink, so this does not buy a third fetch campaign), SAME frontier, SAME divergence
          // record (deduplicated per (certifying RB hash, kind), so it does not triple-count) and
          // SAME park-fallback tracker. It deliberately does NOT set a closure stall: for the same
          // reason σ does not, the UTxO fold is the one that holds, and this sink reads whatever
          // the hold landed in the store.
          EbFoldingBlockSink governanceFoldSink =
              new EbFoldingBlockSink(
                  governanceTracker,
                  ebClosure,
                  parentAnnouncement,
                  10_000,
                  closureFetcher,
                  ebGate,
                  durableSettledFrontier,
                  parkFallback);
          governanceFoldSink.setClosureDivergence(closureDivergence);
          governanceFoldSink.setCertVerifier(liveCertVerifier);
          governanceFoldSink.setCertObservation(certObservation);
          governanceFoldSink.setClosureRepairQueue(closureRepair);
          governanceFoldSink.setClosureAttemptSummary(closureFetchJournal::summarize);
          foldedGovernanceSink = governanceFoldSink;
        }
      }

      // master: the composed governance/UTxO/ledger-state sink the follow loop feeds.
      BlockSink followSink =
          NodeBootstrap.composeFollowSink(
              snapshotUtxo,
              foldedUtxoSink,
              foldedGovernanceSink,
              pvEnactor,
              govEnactor,
              foldedLedgerStateSink,
              mempool,
              ratifyMonitor,
              ebClosure,
              // MW7: the certification-gated EB mempool drain resolves a CertRB's parent hash to
              // the parent's announcement — (announce slot, EB hash), the same identity
              // EbFoldingBlockSink folds by — so a certified EB's txs are drained at the CertRB,
              // not just racily at the announcing RB. Reuses the parentAnnouncement resolver built
              // above; inert on a non-Leios chain (it short-circuits on a non-Dijkstra header).
              parentAnnouncement);
      // Fast-restart (lode/research/consensus/fast-restart-rca.md): capture the CORE state sink —
      // the composed UTxO/governance/σ fan-out BEFORE the observer wrappers below (forge-adoption,
      // Leios announcement) are layered on. The boot-time SettledSinkReplay folds the local settled
      // chain through THIS sink (not the wrapped one), so replaying historical blocks advances the
      // UTxO + σ without emitting spurious forge-adoption verdicts / announcement voting contexts.
      final BlockSink settledReplayCoreSink = followSink;
      // #157 WP-F: in VERIFY mode wrap the core replay sink so the FRESH boot fold cross-checks the
      // live σ + governance against the validated checkpoint at its settled point, byte-for-byte,
      // and
      // logs any divergence — without touching the fold or leadership (a latent resume bug can
      // never
      // reach forging). Identity when not verifying. TRUST mode resumes the state instead (no fresh
      // fold to compare); the offline LedgerCheckpointParityTest is TRUST's byte-exact gate.
      final BlockSink replaySink =
          (ledgerCheckpointMode == LedgerCheckpointResume.Mode.VERIFY
                  && ledgerResume.isPresent()
                  && settledReplayCoreSink != null
                  && ledgerStateTracker != null
                  && governanceTracker != null)
              ? new CheckpointVerifyingBlockSink(
                  settledReplayCoreSink, ledgerResume.get(), ledgerStateTracker, governanceTracker)
              : settledReplayCoreSink;
      // magic-164 respin: observe every adopted Dijkstra RB whose 12-field header carries a
      // leios_announcement and register its announcing-RB voting context with the producer
      // (onRbAnnouncement) — announcements ride ChainSync headers on the respun net, so adoption
      // is where "RB X announced EB Y" is learned. Lazy producer ref (built below); inert on a
      // non-producing follower or off the Leios wire.
      if (cfg.leiosWire() != NodeConfig.LeiosWire.NONE && followSink != null) {
        followSink = new LeiosAnnouncementBlockSink(followSink, leiosProducerRef::get);
      }
      // #119: fan the followed blocks into the from-genesis nonce engine too, so its epoch nonce η
      // stays current with the chain (a passive observer — empty appliedPoint, so it never
      // constrains the follow's resume point; idempotent on re-delivery). Both follow topologies
      // (single- and multi-peer) feed followSink, so the producer's η tracks the adopted chain.
      if (fromGenesisEpochNonce != null && followSink != null) {
        followSink = new CompositeBlockSink(List.of(followSink, fromGenesisEpochNonce));
      }
      // M-04: self-forges enter the same stateful adoption fan-out as followed blocks. Capture it
      // before the network-only forge-adoption observer below: a local apply must advance ledger
      // state/readiness, but must not pretend the network has observed our forge.
      final BlockSink localAdoptionSink =
          followSink == null ? null : new AdoptionSinkCoordinator(followSink);
      followSink = localAdoptionSink;
      // FAD-09: the per-led-slot KPI ledger joins local led-slot outcomes with the later adoption
      // verdicts into forge-adoption-ledger-<network>.csv. Producer-only; relays/followers forge no
      // denominator rows.
      final ForgeAdoptionLedger forgeAdoptionLedger =
          producerMode ? new ForgeAdoptionLedger(network) : null;
      // #114/#151: the per-forge network ADOPTION verdict (📥 [adoption] … ADOPTED/ORPHANED). The
      // verdict is read off bean's OWN local-canonical chain: because bean follows the network and
      // rolls back off orphaned blocks, once the followed frontier settles past a forge's slot
      // chainDb.atNumber(N) is authoritative — it carries our hash iff the network kept our block,
      // a different hash iff it replaced it. (The prior "follow it back by hash" design was
      // inverted:
      // ChainSync never re-delivers a block we already hold, so every canonical self-forge timed
      // out
      // to ORPHANED — preprod 0% while ~80% on-chain; task #149 RCA.) The follow feed advances the
      // observed network frontier via the composite sink + NodeFollower.onFollowed; the local
      // oracle
      // is trusted only while bean's follow tracks the network (the tip-slot supplier feeds the
      // liveness guard) so a wedged fork can't masquerade as adopted. Producer-only — a pure
      // follower
      // forges nothing. Feeds watch-forge-adoption-<network>.sh and the FAD-09 adoption ledger.
      // 2026-08-28 orphan-run containment (defects A+B of the RCA): the poison bench consumes the
      // tracker's verdict stream, joins it with each forge's body manifest, and (a) ALWAYS raises
      // the [forge-poison] alarm on a run of consecutive non-empty orphans — a producer must never
      // again fail silently for 8.5 h — and (b) under -Dcardano.bean.forge.poisonBench=true also
      // benches the riders of refusal-shaped orphans out of future bodies (opt-in; see
      // ProducerWiring.POISON_BENCH). The winner-slot oracle is the same local-canonical chain the
      // tracker reads its verdicts from.
      final ForgePoisonBench forgePoisonBench =
          producerMode
              ? new ForgePoisonBench(
                  n ->
                      chainDb
                          .atNumber(n)
                          .map(sb -> java.util.OptionalLong.of(sb.slotNo()))
                          .orElse(java.util.OptionalLong.empty()),
                  System.out::println)
              : null;
      final ForgeAdoptionTracker forgeAdoption =
          producerMode
              ? new ForgeAdoptionTracker(
                  ForgeAdoptionTracker.DEFAULT_GRACE_SLOTS,
                  System.out::println,
                  verdict -> {
                    // FAD-09 ledger first (the pre-bench behaviour), then the poison bench.
                    if (forgeAdoptionLedger != null) {
                      forgeAdoptionLedger.onAdoptionVerdict(verdict);
                    }
                    forgePoisonBench.onVerdict(verdict);
                  },
                  n -> chainDb.atNumber(n).map(ImmutableDb.StoredBlock::hash),
                  () -> chainDb.tip().map(ImmutableDb.StoredBlock::slotNo).orElse(Long.MIN_VALUE))
              : null;
      if (forgeAdoption != null && followSink != null) {
        followSink = new CompositeBlockSink(List.of(followSink, forgeAdoption));
      }

      // #171 adopt-best-before-forge (LIVE-SAFE): on the single-peer (--target) PRODUCER path,
      // share
      // ONE SinglePeerForkReorg between the follow loop and the producer. The follow loop
      // accumulates
      // the network's competing branch (forked below our tip because we forged our own fork and
      // lost
      // the height race) and, with the equal-height ABANDON policy on, reorgs onto it the instant
      // the
      // network matches our height — dropping our un-diffusable private fork. The producer only
      // READS
      // the engine's lock-free forgeShouldDeferToNetworkBranch snapshot to skip a forge that would
      // land on that known-losing fork. ALL reorg / sink mutation stays on the follow thread — the
      // producer never enters the sink apply path (the reverted first #171 reorged from the forge
      // thread and wedged the live node). Built over the FINALISED followSink so its reorg re-folds
      // exactly the sink the follow feeds. Null on the multi-peer path (peers present — it has its
      // own selectAndMaybeSwitch) and for a pure follower ⇒ preview/preprod (--peers) + relays are
      // entirely untouched.
      final SinglePeerValidationWindow singlePeerValidationWindow =
          new SinglePeerValidationWindow(
              headerMonitor, multiForkSink, blockValidator, ledgerStateTracker, governanceTracker);
      final SinglePeerForkReorg singlePeerForkReorg =
          (peers.isEmpty() && producerMode)
              ? new SinglePeerForkReorg(
                  chainDb,
                  followSink,
                  /* abandonOwnForkAtEqualHeight= */ true,
                  singlePeerValidationWindow)
              : null;

      // G7: optional block production (--producer), on a virtual thread alongside the follow.
      // Forges
      // on the shared ChainDb tip with the live η (maintained across epochs) + this pool's live σ
      // (from the tracker); the produced block is appended to the ChainDb the node serves, so peers
      // adopt it. Forges only slots the pool leads — needs active stake on a real network.
      // Multi-peer producer η feed (LiveEpochNonce): under the multi-peer follow the shared
      // HeaderMonitor is NOT fed headers, so the producer reads the network η of the selected chain
      // from the winning per-peer validator, published here on each adoption (the single-peer path
      // instead feeds the HeaderMonitor and uses its liveEpochNonce). null ⇒ single-peer.
      LiveEpochNonce liveEpochNonce = peers.isEmpty() ? null : new LiveEpochNonce();
      // #137 event-driven forge veto: the shared tip-event bus — the multi-peer follow publishes
      // each adoption (T4), the producer's late-spin awaits a fresh tip on it (T5/T6). Created in
      // main so it reaches both the producer wiring below and followMultiPeer; harmless on the
      // pure-relay path (it publishes with no awaiter).
      TipEvents tipEvents = new TipEvents();
      startTipEventSinks(cfg, producerMode, poolKeysDirs, network, tipEvents, running);
      LatencyStats latency =
          new LatencyStats(); // realtime-path telemetry (forge/adopt/serve + lag)
      // #61: self-annotate this (re)start + build version into forge-restarts-<network>.csv (the
      // sibling of forge-metrics-<network>.csv) so the forge PDF marks restart/version events
      // automatically — previously appended by hand in the deploy swap script. Gated on producer
      // mode: a pure relay/follower forges nothing, so it writes no restart row. Best effort.
      ProducerService.recordRestart(producerMode, network, BuildVersion.gitShort());
      recordForgeRunProvenance(
          cfg, producerMode, network, snapshotStateBytes, poolKeysDirs, listenPort, peers);

      // M9 T2 (--leios-produce): build the live Leios producer service when a forging node opts in.
      // It owns the EB forge / vote / aggregate / cert-embed loop (LeiosProducerService). DEFAULT
      // OFF — when the flag is absent (or the node is not producing) this stays null, no Leios
      // mini-protocol is served or consumed, and the forge embeds a null leios_cert (byte-for-byte
      // the pre-Leios behaviour, so a magic-164 node from this branch is unaffected). The committee
      // is built from the live per-pool stake distribution; gated on the ledger-state tracker being
      // available (the σ source — present on the from-genesis devnet path). Defensive: any build
      // failure disables Leios production, never the node.
      final LeiosProducerService leiosProducer =
          (cfg.leiosProduce() && producerMode)
              ? buildLeiosProducerService(
                  ledgerStateTracker,
                  poolKeysDirs,
                  network,
                  mempool,
                  // The SAME seam the follow path resolves its schedule through (and the same shape
                  // ProducerWiring's forgeEpochs uses), so the Leios committee's epoch boundaries
                  // cannot drift from the chain the node follows and forges.
                  followEpochSchedule(
                      snapshotStateBytes == null && shelleyGenesis.isPresent(),
                      shelleyGenesis,
                      network),
                  leiosMaxKeyAgeEpochs(shelleyGenesis),
                  leiosParamsForEpoch)
              : null;
      // DIJKSTRA-REFSCRIPT-CAPS: the forge's EB overflow share stops at the governed
      // maxRefScriptSizePerEndorserBlock (key 48) in force; ungoverned (w35) stays uncapped.
      if (leiosProducer != null && leiosParamsSchedule != null) {
        leiosProducer.setEbRefScriptCapSource(leiosParamsSchedule::maxRefScriptSizePerEbFor);
      }
      // B3.4b: publish the producer to the EB-fold decorator's lazy source (null ⇒ decorator
      // inert).
      leiosProducerRef.set(leiosProducer);
      if (leiosProducer != null) {
        // The certified-EB closure fault counters ride the periodic 🌿 status line, so a divergence
        // or a data-availability gap is visible every cycle instead of once, in a banner.
        leiosProducer.setClosureDivergence(closureDivergence);
        leiosProducer.setClosureRepair(closureRepair);
        // magic-164 respin vote gate: bean votes only when its currently SELECTED TIP is the
        // announcing RB — wire the ChainDb tip hash as the selected-tip source.
        leiosProducer.setSelectedTipSupplier(
            () -> chainDb.tip().map(com.zw3rk.bean.storage.ImmutableDb.StoredBlock::hash));
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 --leios-produce: live Leios EB/vote/cert production ENABLED — "
                + leiosProducer.status());
      }
      // Per-EB vote accounting (owner standard: vote on EVERY announced EB; every miss must be
      // RCA-able individually): one final row per announced EB in vote-ledger-<network>.csv —
      // voted (closure path + seats) or a classified miss. Attached BEFORE the follow starts so
      // every announcement intake is ledgered; the same params as the producer so the ledger's
      // window arithmetic matches the vote gate. See LeiosVoteLedger and
      // :node-ops-tools:voteMisses for the per-miss RCA report.
      final com.zw3rk.bean.node.leios.LeiosVoteLedger voteLedger =
          leiosProducer != null
              ? new com.zw3rk.bean.node.leios.LeiosVoteLedger(network, leiosParams)
              : null;
      if (voteLedger != null) {
        leiosProducer.setVoteAccounting(voteLedger);
        LOG.log(
            System.Logger.Level.INFO, "🗳 vote-ledger: per-announced-EB vote accounting ENABLED");
      }
      wireVoteClosureCheck(leiosProducer, concreteEbGate);
      // #116 committee freeze fix: refresh the Leios committee from the LIVE tracker as the follow
      // catches up across epochs. A from-genesis node boots at epoch 0 (committee = the bootstrap
      // pool only); without this the committee never reflects the live tip stake ("size 1, 0 local
      // committee pool(s)" forever). A virtual thread polls the tracker's epoch and re-selects the
      // committee from poolDistributionForEpoch when it advances.
      if (leiosProducer != null && ledgerStateTracker != null) {
        startLeiosCommitteeRefresher(
            ledgerStateTracker, leiosProducer, running::get, leiosMaxKeyAgeEpochs(shelleyGenesis));
      }
      // #116 demo wire (--leios-wire demo): the demo-servable store for the magic-164 prototype's
      // DemoLeiosNotify(18)/DemoLeiosFetch(19). A PRODUCER routes its forged EBs into it
      // (enableDemoWire); a pure FOLLOWER (EB1/#131 — no --leios-produce) still needs one so the
      // dedicated EB fetch below can populate it and EbFoldingBlockSink can fold. Null off the demo
      // wire (the deployed --leios-wire none producer is unaffected).
      final LeiosRelayStore demoLeiosStore =
          cfg.leiosWire() == NodeConfig.LeiosWire.DEMO
              ? (leiosProducer != null ? leiosProducer.enableDemoWire() : new LeiosRelayStore())
              : null;
      // B3.4b: publish the demo store to the EB-fold source — the dedicated EB fetch (below)
      // deposits
      // the relay's EBs into it, and EbFoldingBlockSink folds them (by slot) at RB adoption.
      demoLeiosStoreRef.set(demoLeiosStore);
      // PLAN-RELAY-leios-carriage.md §A8: hand the relay-egress serve loop (started well before
      // this store existed — see leiosVoteLayerRef above) a VOTES-ONLY view of it, so the producer
      // can serve DemoLeiosNotify(18) on its authenticated --relay backhaul without also exposing
      // the EB-offer seed or any body (votesOnlyLayer's block/txs are always empty). Off the demo
      // wire, or with cardano.bean.leios.relay.serveVotes unset, this reference is simply unused.
      // -Dcardano.bean.leios.relay.serveFull: serve the FULL Leios layer on the authenticated
      // backhaul — votes AND EB offers AND bodies — instead of the votes-only view.
      //
      // Why the votes-only default exists: a fresh subscription seeds up to 2 x MAX_RETAINED_EBS
      // (16 384) EB offers, and that seed was not wanted on this link.
      //
      // Why serving the full layer is worth it: our own relays currently CANNOT serve our EBs to
      // anyone. A peer that learns of our announcement from an RB header and then asks a relay for
      // the closure gets Optional.empty() — and without the closure it cannot vote on that
      // announcement at all. Public peers dialling us already receive the full store
      // (relay.leiosRelay(demoLeiosStore) below); only the swarm is stripped, which is the opposite
      // of what a distribution tier is for. Default OFF so the seed cost is an explicit choice.
      boolean serveFull = Boolean.getBoolean("cardano.bean.leios.relay.serveFull");
      leiosVoteLayerRef.set(
          demoLeiosStore == null
              ? null
              : (serveFull ? demoLeiosStore : demoLeiosStore.votesOnlyLayer()));
      if (demoLeiosStore != null && serveFull) {
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 leios: serving the FULL layer (votes + EBs + bodies) on the --relay backhaul");
      }
      // magic-164 respin: tap every vote batch deposited into the demo store — votes received off
      // the wire (the dedicated EB-layer follow forwards them via putVotes) AND bean's own cast
      // votes (diffused through the same store) — into the producer's per-announcing-RB tally.
      // Own votes were already offered at cast time; the tally dedups them.
      if (demoLeiosStore != null && leiosProducer != null) {
        demoLeiosStore.setVoteObserver(leiosProducer::onDemoVotes);
      }
      wireEbTxObservers(ebTxStore, voteLedger, demoLeiosStore, leiosProducer);
      startDemoLeiosWire(
          demoLeiosStore,
          leiosProducer,
          voteLedger,
          closureSources,
          closureFetchJournal,
          target,
          relay,
          listenPort,
          running);

      if (producerMode) {
        // FORGE-6: the single --target path wires () -> Long.MIN_VALUE tip signals, so every
        // network-sync gate fails open (netFresh=true, following=false). Announce it loudly at
        // startup so a real-network single-target producer is never silently gate-open (deliberate
        // for a sole-producer devnet; a hazard when following one relay — the #68/#137 orphan
        // class).
        ProducerWiring.gateOpenStartupWarning(/* networkTipSignalsWired= */ liveEpochNonce != null)
            .ifPresent(System.err::println);
        ProducerWiring.startBlockProducer(
            new ProducerWiring.ProducerSpec(
            poolKeysDirs,
            producerProtocolMajor,
            network,
            target,
            chainDb,
            ledgerStateTracker,
            // The G3 tip-divergence gate consults the HeaderMonitor; under multi-peer the per-peer
            // validators already enforce-validate every adopted header, so pass null (the gate then
            // skips — see startBlockProducer's mayForge) and feed η via liveEpochNonce instead.
            peers.isEmpty() ? headerMonitor : null,
            snapshotStateBytes,
            shelleyGenesis, // T1.5 (#51): from-genesis consensus seed on a snapshot-less devnet
            praos, // K-FPARAM / C-KESGEN: the one f/window/KES bounds the validators also use
            snapshotQueryState != null ? snapshotQueryState::protocolParametersCbor : null,
            mempool,
            localAdoptionSink,
            enforceValidation,
            // η override source: on the from-genesis path, the real network nonce folded from the
            // local chain (#119) — overrides both the neutral single-peer self-seed and the neutral
            // multi-peer LiveEpochNonce seed; otherwise the multi-peer LiveEpochNonce (null ⇒
            // single-peer + snapshot uses the HeaderMonitor).
            fromGenesisEpochNonce != null ? fromGenesisEpochNonce.followSource() : liveEpochNonce,
            // Network-tip source for the caught-up gate: the best tip peers announce (published on
            // liveEpochNonce). Null bridge (single-peer) ⇒ unknown ⇒ the gate stays open
            // (fail-open).
            liveEpochNonce != null ? liveEpochNonce::networkTipSlot : () -> Long.MIN_VALUE,
            // #68 liveness: wall-clock millis of the last peer announcement; an old stamp ⇒ the
            // follow is blind, so the gate's wall-clock backstop engages. Long.MIN_VALUE on the
            // single-peer path ⇒ "fresh" (backstop disabled — a sole producer must keep forging).
            liveEpochNonce != null
                ? liveEpochNonce::networkTipObservedAtMillis
                : () -> Long.MIN_VALUE,
            // #71: precise slot-boundary wakeup (sleep-then-spin) — off by default; cuts the
            // Thread.sleep overshoot out of forge `wake`. Tunable pre-boundary window.
            cfg.forgeSpinToBoundary(),
            cfg.forgeSpinPreBoundaryMillis(),
            latency,
            diffusion,
            // #114: the per-forge network adoption verdict — onForged registers each block we
            // forge;
            // its follow-sink half (composed above) resolves ADOPTED/ORPHANED. Null ⇒ verdict off.
            forgeAdoption,
            forgeAdoptionLedger,
            forgePoisonBench,
            // #101 fork-choice gate: the highest validated cross-peer candidate height (via the
            // follower, populated once the multi-peer follow starts). mayForge skips when bean's
            // tip
            // is behind it. Null-safe ⇒ the single-peer path fails the gate open. #104: adoption is
            // continuous on the follower's selection ticker — NOT triggered from the forge thread.
            () -> {
              MultiPeerFollower f = followerRef.get();
              return f != null ? f.bestCandidateBlockNo() : Long.MIN_VALUE;
            },
            // P1.1 (#143): the VRF-aware fork-gate snapshot — the best validated candidate's tip
            // view
            // + hash, published TOGETHER by the follower (torn-free) so the gate can VRF-tiebreak
            // an
            // equal-height fork. Null on the single-peer path (no follower) ⇒ the gate fails open.
            () -> {
              MultiPeerFollower f = followerRef.get();
              return f != null ? f.bestCandidateView() : null;
            },
            // feat/partition-forge-veto: the follower's partition signal for the leader-only forge
            // veto (behind -Dcardano.bean.forge.partitionVeto). HEALTHY when no follower exists yet
            // or on the single-peer path (no MultiPeerFollower) ⇒ never vetoes there (guardrail 5).
            () -> {
              MultiPeerFollower f = followerRef.get();
              return f != null ? f.partitionState() : MultiPeerFollower.PartitionState.HEALTHY;
            },
            // P1.1 (#143): the equal-height self-abandon policy
            // (NodeConfig#abandonOwnForkAtEqualHeight
            // — the no-relay multi-peer producer, e.g. leios). Only under it does the gate's
            // equal-height VRF tiebreak arm; a relayed producer keeps the strict height-only forge.
            cfg.abandonOwnForkAtEqualHeight(),
            // #171: the single-peer reorg shared with the --target follow (null on multi-peer). The
            // producer only READS it (forgeShouldDeferToNetworkBranch) to skip a forge onto a
            // known-losing private fork — it never reorgs (the follow loop owns all sink mutation).
            singlePeerForkReorg,
            // #137 event-driven forge veto: the shared tip bus + rollout mode + tunables K/W.
            tipEvents,
            cfg.forgeVetoMode(),
            cfg.forgeMaxSlotsBehind(),
            cfg.forgeLateSpinMillis(),
            // leios-512 fix #1: the independent ahead-fork veto mode + the follower-sourced,
            // self-forge-excluding delivery-drought signal (stamp + net density). Null / 0.0 when
            // the
            // multi-peer follow isn't up yet ⇒ the veto fails open, exactly like the partition
            // watch.
            cfg.aheadForkVetoMode(),
            () -> {
              MultiPeerFollower f = followerRef.get();
              return f != null ? f.lastNetworkDeliveryStamp() : null;
            },
            () -> {
              MultiPeerFollower f = followerRef.get();
              return f != null ? f.activeSlotsPerSecond() : 0.0;
            },
            relayHealthReady::get,
            leiosProducer, // M9 T2: EB forge on each RB + the on-chain cert source (null ⇒ off)
            // #168 (LX2): --leios-header-mode (auto|v1|v2) + the shared network-format detector.
            // AUTO (default) ⇒ the forge auto-switches 10→12-field once the detector confirms the
            // network moved (byte-identical to today until then); v1/v2 force it.
            cfg.leiosHeaderMode(),
            leiosHeaderDetector,
            // #169 (Lat-1): the shared opportunistic-announce buffer each pool's ForgeLoop
            // publishes
            // its forged block into, so the serve path rolls the header forward at forge-time.
            announceBuffer,
            // #172 (SW-2): the trusted block-push sink each pool's ForgeLoop offers its forged
            // block
            // to, so the authenticated relay-push client diffuses it at forge-time (flag-gated).
            blockPushFeed,
            running::get));
      }

      // --leadership-ical: emit our pools' leadership schedule from the live state, one file per
      // epoch (leadership-<epoch>.ics beside the --ical path) — the current epoch and the next.
      // Each epoch's η comes from the live follow (the next epoch's once past the
      // randomness-stabilisation window), and σ from the ledger tracker's self-frozen mark — so the
      // running node writes the schedules directly (no Mithril snapshot at the prior epoch needed).
      // A virtual thread polls until the inputs are available and re-emits when the epoch advances.
      //
      // η source by follow topology (EpochNonceView) — the SAME η the producer forges with:
      //   - multi-peer:            LiveEpochNonce (the network η published on each adoption);
      //   - single-peer + snapshot: HeaderMonitorEpochNonceView (the monitor's per-header-folded
      // η);
      //   - from-genesis (any peers): FromGenesisEpochNonce (#119) — the real network η folded from
      //                             η₀ + the local chain; checked FIRST so the schedule uses the
      //                             SAME real Praos nonce the producer now forges with (above), not
      //                             the neutral genesis seed;
      //   - single-peer genesis (no producer): SeedEpochNonceView — the neutral genesis seed, kept
      //                             only as a defensive fallback (superseded by #119 when
      // producing).
      final boolean fromGenesisSeed = snapshotStateBytes == null && shelleyGenesis.isPresent();
      EpochNonceView nonceView =
          resolveEpochNonceView(
              fromGenesisEpochNonce,
              liveEpochNonce,
              headerMonitor,
              fromGenesisSeed,
              producerMode,
              shelleyGenesis,
              reader);
      startLeadershipScheduleEmitter(
          leadershipIcal,
          producerMode,
          nonceView,
          target,
          network,
          shelleyGenesis,
          praos,
          ledgerStateTracker,
          poolKeysDirs,
          fromGenesisSeed,
          running);

      startRelaySelfCheck(
          producerMode, ledgerStateTracker, reader, target, poolKeysDirs, network, running);

      printEnforcementPosture(
          enforceValidation,
          peers,
          headerMonitor,
          blockValidator,
          enforceBootstrapWitnesses,
          enforceExactChainExtensions,
          snapshotPostureRow);

      replaySettledChainIntoCoreSink(
          snapshotStateBytes, settledReplayCoreSink, snapshotUtxo, chainDb, replaySink);

      replayFromGenesisUtxoWindow(snapshotStateBytes, snapshotUtxo, foldedUtxoSink, chainDb);

      // #204: every replay path above has now finished, so this is the first instant at which the
      // chain store and the derived state can legitimately agree. Seed the forge's
      // mempool-readiness
      // point — but only from a point they demonstrably SHARE.
      seedMempoolReadiness(
          mempool,
          chainDb,
          ledgerStateTracker,
          snapshotUtxo != null,
          snapshotUtxo == null ? null : snapshotUtxo.currentPoint());

      // Follow seam: all boot wiring is complete; the (blocking, network) follow loop has NOT
      // started. In production this is a no-op (BootHooks.PRODUCTION); a test harness observes the
      // wired components here and unwinds before any peer is dialed. See BootHooks/BootProbe.
      hooks.onWired(
          new BootProbe(
              chainDb,
              mempool,
              ledgerStateTracker,
              snapshotUtxo,
              peers,
              producerMode,
              blockValidator,
              headerMonitor,
              stores));

      // The follow loop blocks the main thread until shutdown; the N2C server + tx-diffusion run on
      // virtual threads. The shared mempool links a client submit to N2N diffusion. With a snapshot
      // we catch up from its chain point rather than re-syncing the whole chain from genesis.
      //
      // TURBO snapshot-residue catch-up (opt-in, BEAN_TURBO_RESIDUE=1; default-OFF ⇒ this is a
      // no-op and the boot below is unchanged): before the follower starts, bulk-fetch +
      // batch-verify the SETTLED residue [S, T−k] and advance the ChainDb + LSM UTxO + Praos nonce,
      // so the follower resumes at T−k with only the volatile tail to do serially. Each follow path
      // takes its own nonce handoff — single-peer folds the HeaderMonitor; multi-peer writes a
      // PraosNonceCheckpoint at T−k the followMultiPeer boot reads (#78) — experimental +
      // owner-gated (lode/plan/turbo-snapshot-residue.md).
      if (!peers.isEmpty()) {
        com.zw3rk.bean.node.sync.TurboResidueBoot.maybeRunMultiPeer(
            peers,
            target.magic(),
            network,
            snapshotStateBytes,
            snapshotPoint,
            praos, // K-KPARAM / KGP-RESIDUE: the genesis k and ⌈4k/f⌉
            chainDb,
            dbDir, // FX4: the praos-nonce checkpoint honors --db-dir (the path followMultiPeer
            // reads)
            snapshotUtxo);
        // RCA option 3 (lode/research/storage/utxo-reorg-view-corruption.md): the deep-re-anchor
        // UTxO self-heal, active ONLY on the off-heap LSM path (the sole live path whose settled
        // runs can hold orphaned folded state a rollback cannot value-undo). When a trusted deep
        // re-anchor rolls back below the settled overlay's flushed frontier, the guard re-derives
        // the
        // live UTxO from the (canonical) local ChainDb — reusing the same reset + SettledSinkReplay
        // primitives the fast-restart boot uses (see DeepReanchorRederive). Null (no self-heal) on
        // a
        // persist-only / non-LSM follow, where the corruption class cannot arise.
        ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard =
            (snapshotUtxo instanceof SnapshotUtxoLsm lsmForHeal && multiForkSink != null)
                ? new DeepReanchorRederive(
                    lsmForHeal,
                    multiForkSink,
                    settledReplayCoreSink,
                    chainDb,
                    basePoint != null ? basePoint : GENESIS_POINT)
                : null;
        followMultiPeer(
            peers,
            target,
            network,
            chainDb,
            dbDir, // FX4: the praos-nonce checkpoint honors --db-dir (was hardcoded db/<network>)
            followSink,
            deepReanchorGuard, // RCA option 3: deep-re-anchor UTxO self-heal (null off the LSM
            // path)
            ledgerStateTracker, // G1b: the live per-epoch σ source for the per-peer validators
            snapshotStateBytes,
            snapshotPoint,
            mempool, // Stage 1: diffuse our chain + mempool over every peer connection
            liveEpochNonce, // multi-peer producer η feed (null when not producing)
            tipEvents, // #137: the follow publishes adoptions here for the producer's late-spin
            running::get,
            dynamicPeersFinal, // --ledger-peers: re-sample the follow set live (#100 blend
            // included)
            followerRef, // #76: holder the sticky wrapper reads servedAtMillis through
            diffusion,
            consumers, // #48: track each peer consuming our chain (keyed by connection id)
            sharedRtt, // #170: the shared RttTracker the DiffusionTracker reads for per-pull RTT
            peerGovernorMode, // peer-governor rollout: OFF (default) / SHADOW (compute + log only)
            configuredRoots, // the --peers roots the SHADOW governor treats as local roots
            bigLedgerView, // #59: the big-ledger backbone the FLAG/ENFORCE trim must never shed
            warmPool, // #64: the warm/hot split (--warm-pool); OFF ⇒ every connected peer consumes
            hotTarget, // #64: the hot ceiling (the configured ledger-peer count)
            cfg.followPipelineDepth(), // adoption-latency.md: pipelined-ChainSync window depth
            cfg.peerRank(), // adoption-latency.md Part B: tip-delivery ranking (default ADOPTION)
            // #171: a PRODUCER with NO diffusion relay is a NAT'd edge producer whose own forge
            // cannot reach the network, so at equal height it must abandon its private fork for the
            // network's branch (the leios/magic-164 case). A relayed producer (preview/preprod)
            // diffuses via --relay and keeps the strict VRF tiebreak; a pure follower never forges.
            // Lever 2 (--abandon-equal-height-fork) forces abandon ON even with an owned relay for
            // the leios/magic-164 net that orphans bean's forge regardless — see
            // NodeConfig#abandonOwnForkAtEqualHeight.
            cfg.abandonOwnForkAtEqualHeight(),
            // From-genesis multi-peer seed: on a snapshot-less net (magic-164/leios) the per-peer
            // validators seed from the producer's own #119 nonce fold + #117 live distribution.
            // Non-null only when producing from genesis; on the snapshot path both are ignored.
            fromGenesisEpochNonce,
            shelleyGenesis,
            praos, // K-FPARAM / C-KESGEN: the per-peer validators' f, window and KES bounds
            // #168 (LX2): observe canonical adopts for the auto-detect forge switch (multi-peer).
            leiosHeaderDetector,
            leiosProducerRef::get,
            // #169 (Lat-1): the shared opportunistic-announce buffer for the outbound-duplex serve.
            announceBuffer,
            // Bind the real settled op-cert counters into whichever N2C query state is live
            // (exactly
            // one is non-null — see N2cWiring.QueryDispatch).
            snapshotQueryState,
            chainQueryState,
            // A1: the configured ledger validator, so the multi-peer branch commit gets the same
            // ledger stage the single-peer follow has always had.
            blockValidator,
            // L-A1: the SAME exact-ancestor reconstruction the single-peer window uses, so the gate
            // judges a fork below the tip (and the bootstrap branch) instead of reporting it
            // unjudgeable. Null without the off-heap UTxO sink or a validator: those branches then
            // stay STATE_UNAVAILABLE, exactly as before.
            multiForkSink != null && blockValidator != null
                ? new AnchoredBranchLedger(
                    multiForkSink, blockValidator, ledgerStateTracker, governanceTracker)
                : null);
        MultiPeerFollower started = followerRef.get();
        if (started != null) {
          peerCandidates.set(started.registry());
        }
      } else {
        // Single-peer (--target) turbo residue: the HeaderMonitor folds the nonce as turbo stores,
        // so the follower's leader election resumes at T−k with the correct epoch nonce.
        com.zw3rk.bean.node.sync.TurboResidueBoot.maybeRunSinglePeer(
            true,
            target.host(),
            target.port(),
            target.magic(),
            snapshotStateBytes,
            snapshotPoint,
            praos.securityParam(), // K-KPARAM: the genesis k, not the per-magic table
            chainDb,
            snapshotUtxo,
            headerMonitor);
        NodeFollower.follow(
            FollowParams.builder(
                    target.host(), target.port(), target.magic(), chainDb, running::get, 5_000)
                .withMempool(mempool)
                .withFallbackStart(snapshotPoint)
                .withLedger(followSink)
                // CONS-2: the phase-1 block monitor (logs divergences; does not block adoption).
                .withBlockValidator(blockValidator)
                // CONS-1: the Praos header monitor (logs header-validation divergences; never
                // rejects).
                .withHeaderMonitor(headerMonitor)
                // M9 T2: when Leios production is on, consume peers' EBs + votes (the sink feeds
                // our
                // voting loop + aggregator) and serve OUR EBs/votes to the peer over the same mux
                // (the producer store backs the Leios responder bundle). Both null ⇒ no Leios here.
                .withLeiosSink(
                    shouldOpenCipLeios(cfg.leiosWire(), leiosProducer != null)
                        ? leiosProducer.sink()
                        : null)
                .withLeiosStore(
                    shouldOpenCipLeios(cfg.leiosWire(), leiosProducer != null)
                        ? leiosProducer.store()
                        : null)
                // #116 demo wire (mux 18/19): threaded through, but #165 keeps this OUTBOUND
                // chain-sync bearer from opening it — the live relay resets a chain-syncing
                // connection that also runs LeiosNotify (NodeFollower.followBearerOpensDemoLeios).
                // The demo EB layer rides its own dedicated connection (leios-eb-fetch /
                // LeiosEbFollower.follow, started above) + the inbound --listen serve
                // (relay.leiosRelay), never this link.
                .withDemoLeiosStore(demoLeiosStore)
                // #114: observe EVERY followed (fetched) network block — even ones that don't link
                // to our tip because we forged onto our own fork — so the per-forge adoption
                // verdict
                // can see the network racing past our orphaned blocks. Null off the producer path.
                .withForgeAdoption(forgeAdoption)
                // #171: the reorg engine shared with the producer. This loop accumulates the
                // network
                // branch + reorgs onto it (all sink mutation here); the producer only reads its
                // defer snapshot. Null (loop uses its own strict-Praos instance) for a pure
                // follower.
                .withSharedForkReorg(singlePeerForkReorg)
                .withForkValidationWindow(singlePeerValidationWindow)
                // #168 (LX2): observe each canonical adopt's Dijkstra Leios header format for the
                // auto-detect forge switch (single-peer --target path — the live magic-164 follow).
                .withLeiosHeaderDetector(leiosHeaderDetector)
                // CLEAN-3: a corrupt-block dump must honour --db-dir, not always land in a
                // cwd-relative db/ that may not exist.
                .withDumpDir(dbDir)
                .build());
      }
    }
  }

  /**
   * Boot stage: the #64 warm/hot split — the warm sample size the ledger-peer supplier targets.
   * Extracted verbatim from {@link #run}; the hot ceiling stays the configured count.
   */
  private static int resolveLedgerPeerTarget(boolean warmPool, int hotTarget) {
    int ledgerPeerTarget =
        (warmPool && hotTarget > 0) ? MultiPeerFollower.warmTarget(hotTarget) : hotTarget;
    if (warmPool && hotTarget > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌡️ warm/hot split ON (--warm-pool): oversampling to %d warm peer(s), %d hot"
                  + " ceiling",
              ledgerPeerTarget, hotTarget));
    }
    return ledgerPeerTarget;
  }

  /**
   * Boot stage: the #75 startup health check for the no-gap invariant (overlay point never past
   * the durable chain-store tip). Extracted verbatim from {@link #run}.
   */
  private static void logUtxoOverlayHealth(LiveUtxo snapshotUtxo, ChainDb chainDb) {
    // #75 — startup health check for the no-gap invariant: the UTxO overlay point must never exceed
    // the durable chain-store tip. After the alignment above this should hold; if it does NOT (the
    // chain store lost the volatile blocks the overlay had persisted past), LOUDLY warn the
    // operator
    // — query utxo may be gapped until the follower realigns + re-applies the window (which
    // NodeFollower now does, #74). Cheap: two slot reads, no scan.
    if (snapshotUtxo != null) {
      UtxoDiagnostics health =
          UtxoDiagnostics.check(
              snapshotUtxo.currentPoint() != null
                  ? java.util.OptionalLong.of(snapshotUtxo.currentPoint().slot())
                  : java.util.OptionalLong.empty(),
              chainDb
                  .tip()
                  .map(b -> java.util.OptionalLong.of(b.slotNo()))
                  .orElse(java.util.OptionalLong.empty()));
      if (health.verdict() != UtxoDiagnostics.Verdict.OK) {
        LOG.log(System.Logger.Level.WARNING, health.message());
      } else {
        LOG.log(System.Logger.Level.INFO, health.message());
      }
    }
  }

  /**
   * Boot stage: the GetSystemStart millis the N2C dispatcher replies with — the genesis instant
   * for exactly the magics SlotTime's table does not name. Extracted verbatim from {@link #run}.
   */
  private static Long n2cSystemStartMillis(
      NetworkTarget target, Optional<ShelleyGenesis> shelleyGenesis) {
    // N2C GetSystemStart: SlotTime's magic table names only preprod/mainnet/preview and falls back
    // to preview for anything else, so magic-164 (leios "musashi") used to report preview's
    // 2022-10-25 while the node's own slot clock ran on the genesis instant. Hand the genesis
    // systemStart to the dispatcher for exactly the magics that table does NOT name.
    //
    // Do NOT reuse networkSystemStart(magic, genesis) here: for the named networks it returns a
    // VIRTUAL anchor back-dated by the Byron prefix for the 1s linear slot clock (mainnet
    // 2020-06-07, not the true 2017-09-23 genesis). Correct for slot arithmetic, wrong for this
    // reply, which must carry the real genesis instant a cardano-cli builds syncProgress from.
    Long n2cSystemStartMs =
        switch ((int) target.magic()) {
          case 1, 2, 764_824_073 -> null;
          default -> shelleyGenesis.map(g -> g.systemStartInstant().toEpochMilli()).orElse(null);
        };
    return n2cSystemStartMs;
  }

  /**
   * Boot stage: the always-on 30s memory self-report, which also re-prints the σ-fold census
   * alarm once a tracker is published. Extracted verbatim from {@link #run}.
   */
  private static void startMemoryReportLoop(
      AtomicBoolean running,
      java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> sigmaFoldReport,
      java.util.concurrent.atomic.AtomicReference<LeiosCertObservation> certObservationReport,
      java.util.concurrent.atomic.AtomicReference<Runnable> certCommitteeWarmer) {
    // Periodic memory self-report for the off-heap-UTxO footprint soak (ADR-0013): a process can
    // always read its own RSS/heap, even where `ps -o rss`/`jcmd` are blocked. The soak greps these
    // `📊 mem:` lines (scripts/mem-csv.sh) — heap_used is the figure the off-heap design keeps flat
    // while the mmap'd UTxO (in rss) grows.
    Thread.ofVirtual()
        .name("mem-report")
        .start(
            () -> {
              while (running.get()) {
                LOG.log(System.Logger.Level.INFO, "📊 mem: " + ProcessMemory.snapshot());
                LedgerStateTracker sigmaTracker = sigmaFoldReport.get();
                if (sigmaTracker != null) {
                  String alarm = sigmaTracker.sigmaFoldCensus().alarmLine();
                  if (alarm != null) {
                    LOG.log(System.Logger.Level.INFO, alarm);
                  }
                }
                Runnable warm = certCommitteeWarmer.get();
                if (warm != null) {
                  try {
                    warm.run();
                  } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "🌿 Leios cert: committee warm-up: " + e);
                  }
                }
                LeiosCertObservation certs = certObservationReport.get();
                if (certs != null) {
                  LOG.log(System.Logger.Level.INFO, "🌿 " + certs.statusLine());
                }
                try {
                  Thread.sleep(30_000);
                } catch (InterruptedException e) {
                  return;
                }
              }
            });
  }

  /**
   * Boot stage: the 60s periodic UTxO-overlay + #157 settled-ledger checkpoint loop. Extracted
   * verbatim from {@link #run}; skipped when there is no overlay.
   */
  private static void startOverlayCheckpointLoop(
      LiveUtxo snapshotUtxo,
      ChainDb chainDb,
      java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef,
      java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer> ledgerCheckpointerRef,
      AtomicBoolean running) {
    final LiveUtxo overlayForCheckpoint = snapshotUtxo;
    if (overlayForCheckpoint != null) {
      Thread.ofVirtual()
          .name("overlay-checkpoint")
          .start(
              () -> {
                while (running.get()) {
                  try {
                    Thread.sleep(60_000);
                  } catch (InterruptedException e) {
                    return;
                  }
                  if (!running.get()) {
                    return; // a shutdown raced in; the shutdown hook does the final persist
                  }
                  try {
                    // Option C: bound the durable checkpoint to the chain store's DURABLE
                    // (immutable) tip, never the live tip. The ChainDb volatile fragment (< k) is
                    // in-memory only, so its durable tip is structurally live_tip − k; persisting
                    // the overlay at the live tip left the checkpoint ~k blocks AHEAD of the
                    // recoverable chain tip and forced a deep REALIGN_TO_TIP on every restart
                    // (#131).
                    long durableSlot = chainDb.immutable().tipSlot().orElse(Long.MIN_VALUE);
                    MultiForkUtxoSink sink = multiForkSinkRef.get();
                    if (sink != null) {
                      sink.persistUpTo(durableSlot);
                    } else {
                      overlayForCheckpoint.persistUpTo(durableSlot);
                    }
                    // #157 WP-D: the UTxO overlay is now flushed to the settled tip — advance the
                    // settled σ+gov checkpointer and (re)write the LedgerCheckpoint at that same
                    // settled tip (it self-gates on the #78 η checkpoint keying to the same point,
                    // so the set is always consistent, never torn). Best-effort inside the sink.
                    SettledLedgerCheckpointer ledgerCk = ledgerCheckpointerRef.get();
                    if (ledgerCk != null) {
                      ledgerCk.advance(chainDb);
                    }
                  } catch (RuntimeException e) {
                    // Defensive: a transient flush failure must never kill the follow — log + retry
                    // on the next tick. The shutdown hook persists again on exit as a backstop.
                    LOG.log(
                        System.Logger.Level.WARNING,
                        "periodic UTxO-overlay checkpoint failed: " + e);
                  }
                }
              });
    }
  }

  /**
   * Boot stage: #119 — rebuild the real network epoch nonce η from η₀ + the local chain when
   * producing from genesis. Extracted verbatim from {@link #run}; null off that path.
   */
  private static FromGenesisEpochNonce buildFromGenesisEpochNonce(
      boolean producerMode,
      byte[] snapshotStateBytes,
      Optional<ShelleyGenesis> shelleyGenesis,
      Path shelleyGenesisFile,
      ChainDb chainDb)
      throws IOException {
    // #119 from-genesis network epoch nonce η. Without a snapshot there is no HeaderMonitor, so a
    // from-genesis PRODUCER used to forge with the genesis NEUTRAL nonce (and the leadership
    // schedule used the same neutral seed via SeedEpochNonceView). But the network's epoch-N η is
    // the accumulated Praos chain nonce — η₀ evolved each epoch from the blocks' VRF outputs —
    // which is not neutral past epoch 0, so a block forged over the wrong η is REJECTED (the last
    // blocker for ADOPTED magic-164 production). This engine reconstructs the real η by folding
    // η₀
    // + the local chain (the proven GenesisVrfReplay fold, fold-only over the trusted store).
    // Like
    // #117's CertState replay it must rebuild on boot, because the durable UTxO overlay makes the
    // live follow resume from the tip (so without the rebuild the nonce would miss all historical
    // VRF contributions). Built only when PRODUCING from genesis (the rebuild scans the chain).
    // It
    // is added to the follow sink below (stays current) and feeds both the producer + the
    // emitter.
    FromGenesisEpochNonce fromGenesisEpochNonce = null;
    if (producerMode && snapshotStateBytes == null && shelleyGenesis.isPresent()) {
      ShelleyGenesis sg = shelleyGenesis.get();
      byte[] eta0 = TPraosVrf.initialNonce(Files.readAllBytes(shelleyGenesisFile));
      fromGenesisEpochNonce =
          new FromGenesisEpochNonce(
              eta0,
              EpochSchedule.fromGenesis(sg.epochLength()),
              sg.securityParam(),
              sg.activeSlotsCoeff(),
              () -> chainDb.tip().map(b -> b.slotNo()).orElse(-1L));
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🎲 from-genesis: deriving the network epoch nonce η from the local chain (η₀=%s…,"
                  + " k=%d, f=%s) — the producer + leadership schedule forge with the real Praos"
                  + " nonce, not the genesis neutral seed (#119)",
              HexFormat.of().formatHex(eta0).substring(0, 16),
              sg.securityParam(),
              sg.activeSlotsCoeff()));
      fromGenesisEpochNonce.rebuild(chainDb);
    }
    return fromGenesisEpochNonce;
  }

  /**
   * Boot stage: the bean-native Mithril signer (--mithril-sign, default OFF), started once the
   * σ source and the settled store are ready. Extracted verbatim from {@link #run}.
   */
  private static void startMithrilSigner(
      NodeConfig cfg,
      NetworkTarget target,
      Optional<ShelleyGenesis> shelleyGenesis,
      ChainDb chainDb,
      LedgerStateTracker ledgerStateTracker,
      List<Path> poolKeysDirs,
      Path dbDir,
      java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop) {
    // ── Bean-native Mithril signer (--mithril-sign, default OFF;
    // lode/plan/bean-native-mithril.md)
    // ─ Retires the external mithril-signer binary: reuses the forge KES/opcert (never a separate
    // key), bean's own σ, and the settled ImmutableDb to register the pool's per-epoch BLS key
    // and
    // sign CardanoDatabase beacons. The durable per-epoch keystore lives under <db-dir>/mithril-
    // signer so the two-epoch warm-up survives restarts. A σ-equivalence gate refuses
    // registration
    // when bean's stake distribution does not credit the pool. Fail-safe by construction: any
    // startup/config problem logs and skips (the node runs normally), and the loop runs on its
    // own
    // virtual thread so a signer error never disturbs forging/follow. Started here, once the σ
    // source (LedgerStateTracker) and the settled store are ready.
    {
      java.util.function.LongSupplier mithrilCurrentSlot;
      Optional<Instant> mithrilStart = networkSystemStart(target.magic(), shelleyGenesis);
      if (mithrilStart.isPresent()) {
        SlotClock mithrilClock = new SlotClock(mithrilStart.get(), Duration.ofSeconds(1));
        mithrilCurrentSlot = () -> mithrilClock.currentSlot(Clock.systemUTC());
      } else {
        mithrilCurrentSlot = () -> chainDb.immutable().tipSlot().orElse(-1L);
      }
      Optional<MithrilSignerLoop> mithrilSigner =
          MithrilSignerService.startIfEnabled(
              cfg.mithrilSign(),
              cfg.mithrilAggregator(),
              cfg.mithrilPartyId(),
              ledgerStateTracker,
              chainDb.immutable(),
              target.magic(),
              poolKeysDirs,
              mithrilCurrentSlot,
              dbDir);
      // A-MED-22 (related Low): hand the signer's stop to the ORDERED node-shutdown hook instead
      // of registering a second hook. Independent hooks run concurrently, so a
      // "mithril-signer-shutdown" thread could still be reading the ImmutableDb while
      // node-shutdown closes it; sequenced here, the signer stops before any store is touched.
      // stopAndJoin, not a bare interrupt: an interrupt only ASKS the loop to stop, so an
      // in-flight tick would keep reading the ImmutableDb while the later steps checkpoint and
      // close it. Bounded (SHUTDOWN_JOIN_TIMEOUT) so a wedged tick cannot hold up the rest.
      mithrilSigner.ifPresent(
          loop ->
              mithrilSignerStop.set(
                  () -> loop.stopAndJoin(MithrilSignerLoop.SHUTDOWN_JOIN_TIMEOUT)));
    }
  }

  /**
   * Boot stage: the #159 σ-exactness diagnostic loop (off by default). Extracted verbatim from
   * {@link #run}.
   */
  private static void startStakeConsistencyCheck(
      LedgerStateTracker ledgerStateTracker, LiveUtxo snapshotUtxo, AtomicBoolean running) {
    // #159 σ-exactness diagnostic (-Dcardano.bean.stake.check=true): every 60s, diff the live
    // incremental per-credential UTxO stake against a fresh UTxO re-scan and log any divergence —
    // the σ residual that false-rejects razor-thin marginal leadership blocks (#158). Read-only
    // (a defensive copy under the fold monitor), off by default, never touches the forge path.
    if (ledgerStateTracker != null
        && snapshotUtxo != null
        && Boolean.getBoolean("cardano.bean.stake.check")) {
      final LedgerStateTracker lstForCheck = ledgerStateTracker;
      final LiveUtxo utxoForCheck = snapshotUtxo;
      Thread.ofVirtual()
          .name("stake-consistency-check")
          .start(
              () -> {
                // Also keyed on the shutdown flag (TRANCHE-3 note): nothing ever interrupts this
                // detached diagnostic vthread, so isInterrupted() alone kept it alive past
                // shutdown; now it exits within one sleep of running.set(false).
                while (running.get() && !Thread.currentThread().isInterrupted()) {
                  try {
                    Thread.sleep(java.time.Duration.ofSeconds(60));
                    var result =
                        StakeConsistencyCheck.check(
                            utxoForCheck, lstForCheck.incrementalStakeByCredential());
                    long epoch = lstForCheck.currentEpoch();
                    if (result.exact()) {
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[stake-check] epoch %d: σ UTxO-stake EXACT (incremental == UTxO"
                                  + " re-scan)",
                              epoch));
                    } else {
                      String top =
                          result.divergences().stream()
                              .sorted(
                                  (a, b) ->
                                      Long.compare(Math.abs(b.delta()), Math.abs(a.delta())))
                              .limit(8)
                              .map(d -> d.credential() + " Δ=" + d.delta())
                              .collect(java.util.stream.Collectors.joining(", "));
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[stake-check] epoch %d: σ UTxO-stake DRIFT netDelta=%d absDelta=%d"
                                  + " over %d credential(s); top: %s",
                              epoch,
                              result.netDelta(),
                              result.absDelta(),
                              result.divergences().size(),
                              top));
                    }
                    // #166: when a credential is watched, diff its incremental-tracked outRefs
                    // against the off-heap UTxO's. off-heap-only = a missing produce (σ under);
                    // incremental-only = a stale/extra consume (σ over). Names the exact output.
                    String watch = System.getProperty("cardano.bean.stake.watchcred", "");
                    if (!watch.isEmpty()) {
                      java.util.Map<String, Long> off = new java.util.HashMap<>();
                      utxoForCheck.forEachLiveOutput(
                          (in, addr, coin) -> {
                            var c =
                                com.zw3rk.bean.ledger.conway.Addresses.stakeCredentialOf(
                                    addr);
                            if (c != null
                                && java.util.HexFormat.of().formatHex(c.hash()).equals(watch)) {
                              off.put(
                                  java.util.HexFormat.of().formatHex(in.txId())
                                      + "#"
                                      + in.index(),
                                  coin);
                            }
                          });
                      java.util.Map<String, Long> inc = new java.util.HashMap<>();
                      lstForCheck
                          .incrementalStakeIndex()
                          .forEach(
                              (in, ref) -> {
                                if (java.util.HexFormat.of()
                                    .formatHex(ref.credential().hash())
                                    .equals(watch)) {
                                  inc.put(
                                      java.util.HexFormat.of().formatHex(in.txId())
                                          + "#"
                                          + in.index(),
                                      ref.coin());
                                }
                              });
                      var missing =
                          off.entrySet().stream()
                              .filter(e -> !inc.containsKey(e.getKey()))
                              .toList();
                      var extra =
                          inc.entrySet().stream()
                              .filter(e -> !off.containsKey(e.getKey()))
                              .toList();
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[outref-diff] epoch %d cred %s: offheap=%d incr=%d MISSING=%d"
                                  + " EXTRA=%d",
                              epoch,
                              watch,
                              off.size(),
                              inc.size(),
                              missing.size(),
                              extra.size()));
                      missing.stream()
                          .limit(12)
                          .forEach(
                              e ->
                                  LOG.log(
                                      System.Logger.Level.INFO,
                                      String.format(
                                          "[outref-diff]   MISSING %s coin=%d",
                                          e.getKey(), e.getValue())));
                      extra.stream()
                          .limit(12)
                          .forEach(
                              e ->
                                  LOG.log(
                                      System.Logger.Level.INFO,
                                      String.format(
                                          "[outref-diff]   EXTRA %s coin=%d",
                                          e.getKey(), e.getValue())));
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "[stake-check] error: " + e);
                  }
                }
              });
      LOG.log(
          System.Logger.Level.INFO,
          "🔬 σ-exactness check armed (-Dcardano.bean.stake.check): incremental stake vs UTxO"
              + " re-scan every 60s");
    }
  }

  /**
   * Boot stage: #100 — blend PeerSharing-discovered newcomers into the sticky ledger-peer
   * supplier (opt-in). Extracted verbatim from {@link #run}; returns the sticky supplier
   * unchanged when the flag is off.
   */
  private static java.util.function.Supplier<List<String>> resolveDynamicPeers(
      NodeConfig cfg,
      java.util.function.Supplier<List<String>> ledgerStickyPeers,
      List<String> peers,
      NetworkTarget target,
      int ledgerPeerTarget) {
    // #100: live PeerSharing client discovery (opt-in, --peer-sharing-discovery). Ask the peers
    // we
    // currently follow for the peers THEY know (the PeerSharing mini-protocol, id 10), and blend
    // the routable, novel results into the follow set — so the outbound set grows by gossip
    // beyond
    // the on-chain-registered relays --ledger-peers sees (eclipse resistance; finds hidden
    // relays).
    // Default-safe: only when both --ledger-peers (a churnable follow set to blend into) and the
    // flag are on; otherwise dynamicPeers is exactly the prior sticky-ledger supplier.
    java.util.function.Supplier<List<String>> dynamicPeers = ledgerStickyPeers;
    if (cfg.peerSharingDiscovery() && ledgerStickyPeers != null) {
      // Self-exclusion: our own advertised public relays (a peer may share OUR address back).
      final java.util.Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> selfSet =
          new java.util.LinkedHashSet<>();
      for (String hp : peers) {
        var pa = parsePeerAddress(hp);
        if (pa != null
            && com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter.isPublic(
                pa)) {
          selfSet.add(pa);
        }
      }
      final java.util.function.Supplier<List<String>> establishedSrc = ledgerStickyPeers;
      final com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery discovery =
          com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery.builder(
                  new com.zw3rk.bean.node.p2p.MuxPeerSharingQuerier(target.magic(), 10_000))
              // The peers we currently follow are who we ask (parsed to PeerAddress, public
              // only).
              .established(() -> parseAddressSet(establishedSrc.get()))
              // Don't re-discover peers already in the follow set.
              .known(() -> parseAddressSet(ledgerStickyPeers.get()))
              .self(selfSet)
              .maxPool(Math.max(64, ledgerPeerTarget * 4))
              .build();
      // A bounded discovery cadence on a virtual thread (cf. policyPeerShareRetryTime ~900s; we
      // probe more often early to bootstrap the pool). Each round asks one followed peer.
      Thread.ofVirtual()
          .name("peer-sharing-discovery")
          .start(
              () -> {
                try {
                  while (true) {
                    Thread.sleep(60_000L);
                    discovery.discoverOnce(Math.min(255, Math.max(8, ledgerPeerTarget)));
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                  LOG.log(
                      System.Logger.Level.WARNING,
                      "[peer-sharing] discovery loop ended: " + e.getMessage());
                }
              });
      // Blend: reserve up to a quarter of the target as audition slots for discovered newcomers,
      // fill the rest from the sticky-ledger set, deduped + capped at the target
      // (SharedPeerBlend).
      final int maxShared = Math.max(1, ledgerPeerTarget / 4);
      dynamicPeers =
          () ->
              com.zw3rk.bean.node.p2p.SharedPeerBlend.blend(
                  ledgerStickyPeers.get(),
                  discovery.poolSupplier().get(),
                  ledgerPeerTarget,
                  maxShared);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔭 PeerSharing discovery ON: asking followed peers for more, blending up to %d"
                  + " auditioned newcomers into the %d-peer follow set",
              maxShared, ledgerPeerTarget));
    }
    return dynamicPeers;
  }

  /**
   * Boot stage: #131 — advertise PeerSharing and serve the responder on the inbound relay.
   * Extracted verbatim from {@link #run}.
   */
  private static void serveInboundPeerSharing(
      RelayServer relay, java.util.function.Supplier<List<String>> dynamicPeersFinal) {
    // #131: advertise PeerSharingEnabled + serve the responder on the inbound relay, sharing up
    // to
    // n of our resolved public ledger peers (PS-1: never loopback / the reverse-SSH tunnel). This
    // makes peers willing to share OUR address, so more nodes discover and follow us → our forged
    // blocks reach more peers (the diffusion-reach lever; the outbound duplex advertises to
    // match).
    // Setter on the running relay (volatile) — new connections pick it up.
    if (relay != null && dynamicPeersFinal != null) {
      final java.util.function.Supplier<List<String>> shareSrc = dynamicPeersFinal;
      relay.servePeerSharing(
          n -> {
            List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out =
                new java.util.ArrayList<>();
            for (String hp : shareSrc.get()) {
              if (out.size() >= n) {
                break;
              }
              var pa = parsePeerAddress(hp);
              if (pa != null
                  && com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter
                      .isPublic(pa)) {
                out.add(pa);
              }
            }
            return out;
          });
    }
  }

  /**
   * Boot stage: the HE-B1 recurring-RATIFY monitor (and, behind its flag, the enact sink).
   *
   * <p><b>K-ENACTSEED.</b> This block used to be guarded by {@code govSeed != null && … &&
   * snapshotQueryState != null} — i.e. by a SNAPSHOT — and the guard also covered the single line
   * that installs {@link LedgerStateTracker#setEnactedIdsForEpoch}. From genesis {@code govSeed} is
   * always null ({@code snapshotStateBytes} is null, so {@code decodeGovernanceSeed} is never
   * called), so the tracker kept its default {@code e -> List.of()} and the deposit of an ENACTED
   * governance action was never returned to its return account. Two things are separated here:
   *
   * <ul>
   *   <li>the <b>monitor</b> — armed from whichever {@link RatifySeed} this boot has (snapshot or
   *       conway-genesis) — and with it the enacted-ids source the deposit return needs;
   *   <li>the <b>pparam-enact sink</b> and the enacted-protocol-major supplier, which write into
   *       the N2C-served state and the block validator and therefore still require a snapshot.
   * </ul>
   */
  static RatifyMonitor buildRatifyMonitor(
      RatifySeed ratifySeed,
      GovernanceTracker governanceTracker,
      LedgerStateTracker ledgerStateTracker,
      SnapshotNodeQueryState snapshotQueryState,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact) {
    // HE-B1: the recurring-RATIFY MONITOR — run RATIFY each epoch boundary on the LIVE
    // ratification distributions (vs the one-shot GovernanceEnactor on the snapshot's frozen
    // ones)
    // and LOG the candidate enacted pparams for the cardano-node cross-check soak. Monitor-only:
    // it
    // never applies them or removes the ProposalDepositIncorrect carve-out — that flip is gated
    // on
    // the soak (enacting wrong pparams forks the node). See RatifyMonitor / the
    // conway-governance-
    // pparam-enactment sub-plan. The live DRep-stake + SPO inputs come from the governance/ledger
    // trackers; the committee/expiry inputs are the seed's best-effort (RatifySeed.bestEffortInputs).
    if (ratifySeed == null || governanceTracker == null || ledgerStateTracker == null) {
      if (ledgerStateTracker != null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚖️  no RATIFY seed (no snapshot governance state, and no conway-genesis voting"
                + " thresholds beside the shelley genesis) — the recurring monitor stays OFF and"
                + " an ENACTED governance action's deposit is returned only when the action later"
                + " EXPIRES, not at enactment (K-ENACTSEED). sigma is low by those deposits until"
                + " then.");
      }
      return null;
    }
    final LedgerStateTracker lst = ledgerStateTracker;
    final RatifySeed seed = ratifySeed;
    // HE-B1 flip (default OFF, like phase-2 enforce): -Dcardano.bean.ratify.enact=true makes
    // the
    // recurring monitor APPLY each boundary's candidate enacted pparams to the served state +
    // phase-1 validation + mempool (the same consumers the one-shot GovernanceEnactor feeds),
    // instead of only logging. Gated on the soak (the candidate must match a node oracle byte-
    // for-byte first — enacting wrong pparams forks the node); off by default → monitor-only.
    boolean ratifyEnact = Boolean.getBoolean("cardano.bean.ratify.enact");
    // In lock-step: with recurring enactment applying, enforce ProposalDepositIncorrect on the
    // follow path (the served govActionDeposit now tracks the network — carve-out removed).
    if (blockValidatorForEnact != null) {
      blockValidatorForEnact.setRatifyEnact(ratifyEnact);
      // BEAN-AR-20260818-41: cost phase-2 scripts under the ENACTED protocol version rather
      // than
      // the compiled-in PV11 constant. The served pparams array carries it at index 12 and
      // Enact.applyHardFork maintains it through enactment, so this reads what the chain has
      // actually enacted — not the block header's protocolMajor, which is the SIGNALLED version
      // (bean's CONS-10 note records that trusting it already produced a false positive on
      // Preview signalling PV12 over enacted PV11).
      final SnapshotNodeQueryState pvSource = snapshotQueryState;
      if (pvSource != null) {
        blockValidatorForEnact.setEnactedProtocolMajor(
            () -> {
              try {
                byte[] served = pvSource.protocolParametersCbor();
                return served == null
                    ? null
                    : Math.toIntExact(Enact.protocolVersionOf(served).major());
              } catch (RuntimeException unreadable) {
                return null; // fall back to the compiled-in default rather than guess
              }
            });
      }
    }
    final SnapshotNodeQueryState sqs = snapshotQueryState;
    // The enact sink writes the candidate pparams into the CONSENSUS-VISIBLE consumers, so it stays
    // gated on both the flip flag AND a snapshot (there is nothing to write into without one).
    java.util.function.BiConsumer<Long, byte[]> ratifyEnactSink =
        ratifyEnact && sqs != null
            ? (effectiveEpoch, pp) -> {
              // L-ENACT2: decode first and commit the N2C-served blob LAST (below), exactly like
              // the one-shot sink, so a partial fan-out never serves pparams that validation and
              // admission do not use. RatifyMonitor re-delivers the same candidate on a throw.
              ProtocolParams en = SnapshotLoader.protocolParamsFromArray(pp);
              // L-RWPP: and the reward calculation's rho/tau/a0/nOpt, for the reward of the epoch
              // these pparams are in force for (upstream's prevPParams) — not the next update.
              lst.stageEnactedRewardParams(effectiveEpoch, pp);
              if (blockValidatorForEnact != null) {
                blockValidatorForEnact.refreshProtocolParams(
                    effectiveEpoch, en, enactedMajorOrNull(pp)); // phase-1 + fork history
              }
              if (mempoolForEnact != null) {
                mempoolForEnact.setProtocolParams(en); // mempool admission
                // BEAN-AR2-26: and the enacted MAJOR, not just the scalars. -41 threaded it
                // through the block path only, so the mempool kept costing phase-2 scripts at
                // the compiled-in constant — admitting (or refusing) on different terms than
                // the block path would then apply. Same source as the pparams beside it.
                try {
                  mempoolForEnact.setProtocolMajor(
                      Math.toIntExact(Enact.protocolVersionOf(pp).major()));
                } catch (RuntimeException unreadable) {
                  // Leave the previous major in place rather than guess; the block path's own
                  // supplier falls back the same way.
                }
              }
              sqs.enact(pp); // N2C-served pparams (GetCurrentPParams) — committed last
            }
            : (effectiveEpoch, pp) -> {
              /* monitor-only (default): apply nothing consensus-visible */
            };
    // …but the seed always sees the candidate, so a from-genesis boot's own pparams chain advances
    // with its ratification chain (see RatifySeed.adoptCandidatePParams). A no-op on the snapshot
    // arm, so this composition leaves that path byte-identical.
    final java.util.function.BiConsumer<Long, byte[]> consensusSink = ratifyEnactSink;
    final java.util.function.BiConsumer<Long, byte[]> sink =
        (effectiveEpoch, pp) -> {
          seed.adoptCandidatePParams().accept(pp);
          consensusSink.accept(effectiveEpoch, pp);
        };
    RatifyMonitor ratifyMonitor =
        RatifyMonitor.pointAware(
            seed.epochs(),
            seed.bootstrapEpoch(),
            seed.initialRelation(),
            governanceTracker::govState,
            governanceTracker::delegationState,
            c -> lst.ledgerState().utxoStakeOf(c) + lst.ledgerState().rewardBalanceOf(c),
            () -> livePoolStakes(lst),
            seed.currentPParams(),
            seed.bestEffortInputs(),
            sink,
            // L-GOVPRUNE: the boundary removes the enacted/expired proposals (and upstream's
            // siblings and descendants) from the live governance state, reorg-exactly. Not behind
            // -Dcardano.bean.ratify.enact: like the deposit return below, it follows the monitor's
            // enacted chain, and leaving a removed action tabled lets it ratify again.
            (point, outcome) -> {
              // L-RATFRZ: a committee change the chain just enacted must reach the NEXT boundary's
              // committee. Read the enacted actions before the prune below removes them.
              seed.adoptOutcome().accept(governanceTracker.govState(), outcome);
              governanceTracker.pruneRatified(point, outcome.enactedIds(), outcome.expiredIds());
            });
    {
      // sigma-8a (#31): return the deposits of the actions enacted each boundary
      // UNCONDITIONALLY — credited to each return account's reward balance inside the
      // boundary's undo frame (LedgerStateTracker.advanceEpochTo, after the freeze), the enact
      // counterpart of tickEpoch's expiry return. This is NOT the pparam-application flip
      // (which stays behind -Dcardano.bean.ratify.enact): upstream returns a removed action's
      // deposit at the removal boundary regardless of anything (Epoch.hs:314-335), and the old
      // "returned later when the action expires" consolation was DOUBLY false — an enacted
      // action is REMOVED, so the expiry pass never reaches it, and the from-genesis path
      // never tracked the deposit at all (sigma-8b). Measured on musashi: the two enacted
      // actions' 2e11 in never-returned deposits deflated bean's total active stake 0.24%,
      // under-paying EVERY pool's rewards every epoch until weight-adjacent seats transposed.
      // Double-return-safe: returnEnactedProposalDeposits removes the tracked entry, so the
      // expiry pass finds nothing.
      //
      // K-ENACTSEED: this is now installed on the from-genesis boot too. It used to sit inside a
      // snapshot-only guard, which made "UNCONDITIONALLY" true of the epoch-boundary CALL and
      // false of the WIRING — the from-genesis producer that this comment's own musashi
      // measurement came from never had a source installed at all.
      final RatifyMonitor rm = ratifyMonitor;
      lst.setEnactedIdsForEpoch(rm::enactedIdsForEpoch);
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            ratifyEnact && sqs != null
                ? "⚖️  recurring-RATIFY ENACT armed from the %s seed (HE-B1,"
                    + " -Dcardano.bean.ratify.enact) — APPLYING candidate pparams each boundary;"
                    + " enacted gov-action deposits are returned at enactment"
                : "🔬 recurring-RATIFY monitor armed from the %s seed (HE-B1, monitor-only — logs"
                    + " candidate pparams for the cardano-node soak); enacted gov-action deposits"
                    + " are returned at enactment",
            seed.origin()));
    return ratifyMonitor;
  }

  /**
   * Boot stage: --tip-sink-api-key discovery of the optional external tip-event sinks.
   * Extracted verbatim from {@link #run}.
   */
  private static void startTipEventSinks(
      NodeConfig cfg,
      boolean producerMode,
      List<Path> poolKeysDirs,
      String network,
      TipEvents tipEvents,
      AtomicBoolean running) {
    // --tip-sink-api-key: ask an optional, separately distributed tip-event provider for sinks.
    // The retained node knows only this versioned seam (TipEventSinkProviderV1); no sink
    // implementation is a declared production dependency. Producer-only, best-effort, and off by
    // default (no flag means no discovery and no traffic).
    if (cfg.tipSinkApiKey() != null && !cfg.tipSinkApiKey().isBlank()) {
      if (!producerMode) {
        LOG.log(
            System.Logger.Level.WARNING,
            "--tip-sink-api-key ignored: requires --producer (no pool id to report)");
      } else {
        java.util.Set<String> poolIds = NodeBootstrap.ownPoolIds(poolKeysDirs, network);
        if (poolIds.isEmpty()) {
          LOG.log(
              System.Logger.Level.WARNING,
              "--tip-sink-api-key: no loadable pool id found — reporting disabled");
        } else {
          TipEventSinkContextV1 context =
              new TipEventSinkContextV1(
                  Map.of(
                      "tip-sink.api-key",
                      cfg.tipSinkApiKey(),
                      "tip-sink.node-id",
                      cfg.tipSinkNodeId() == null ? "" : cfg.tipSinkNodeId(),
                      "tip-sink.platform",
                      cfg.tipSinkPlatform() == null ? "bean" : cfg.tipSinkPlatform()),
                  List.copyOf(poolIds),
                  BuildVersion.gitShort());
          List<TipEventSinkV1> sinks = loadTipEventSinks("tip-sink", context);
          TipEventSinkWiring.start(tipEvents, sinks, running::get);
          if (sinks.isEmpty()) {
            LOG.log(
                System.Logger.Level.WARNING,
                "--tip-sink-api-key: no tip-event sink provider found — reporting disabled");
          } else {
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "📡 tip-sink: reporting tip health through %d external sink(s)",
                    sinks.size()));
          }
        }
      }
    }
  }

  /**
   * Boot stage: WP1 run provenance — record which bundle/protocol/era/flags actually forged.
   * Extracted verbatim from {@link #run}.
   */
  private static void recordForgeRunProvenance(
      NodeConfig cfg,
      boolean producerMode,
      String network,
      byte[] snapshotStateBytes,
      List<Path> poolKeysDirs,
      int listenPort,
      List<String> peers) {
    // WP1: record this run's provenance to forge-run-<network>.csv (a NEW sibling of
    // forge-metrics — never widening it), so the forge PDF is self-describing about which
    // bundle/protocol/era/flags actually forged (e.g. Leios major 11, Conway, no
    // --leios-produce).
    // Resolve the forge major exactly as startBlockProducer does; the era + forge-dijkstra flag
    // follow from it. Gated on producer mode inside recordRun; best effort (never breaks
    // startup).
    if (producerMode) {
      int runMajor =
          ProducerWiring.resolveForgeProtocolMajor(
              cfg.producerProtocolMajor(), snapshotStateBytes);
      Optional<Era> runEra = Era.forProtocolMajor(runMajor);
      ProducerService.recordRun(
          producerMode,
          network,
          BuildVersion.bundleSha(),
          BuildVersion.gitShort(),
          runMajor,
          runEra.map(Era::displayName).orElse("unknown"),
          cfg.leiosWire().name().toLowerCase(java.util.Locale.ROOT),
          cfg.leiosProduce(),
          runEra.map(e -> e == Era.DIJKSTRA).orElse(false),
          cfg.forgeVetoMode().name().toLowerCase(java.util.Locale.ROOT),
          poolKeysDirs.isEmpty() ? 1 : poolKeysDirs.size(),
          listenPort,
          ProducerService.peerMode(
              !cfg.relays().isEmpty(), !peers.isEmpty() || cfg.ledgerPeerTarget() > 0),
          cfg.peerRank().name().toLowerCase(java.util.Locale.ROOT),
          cfg.followPipelineDepth());
    }
  }

  /**
   * Boot stage: vote-time EB closure validation, wired onto the producer through Gate B's
   * memo-free entry point. Extracted verbatim from {@link #run}.
   */
  private static void wireVoteClosureCheck(
      LeiosProducerService leiosProducer, LeiosEbValidatingGate concreteEbGate) {
    // Vote-time closure validation (prototype-2026w35: validate before voting). Default
    // MONITOR — measures what ENFORCE would have refused, strictly AFTER the vote has already
    // left (LeiosVoteClosureCheck's class doc carries the participation guarantee); ENFORCE is
    // owner-gated via -Dcardano.bean.leios.vote.validate=enforce; "off" leaves the producer
    // entirely unwired. Reuses Gate B's OWN phase-1 rules through its memo-free entry point
    // (validateForVote never touches foldMemo — see that method's javadoc), so this is never a
    // second, differently-tuned validator. Requires both a live producer and the concrete Gate
    // B instance — i.e. a Leios wire — never the gate itself is handed to the producer.
    LeiosVoteClosureCheck.Mode resolvedVoteValidateMode =
        voteValidateMode(System.getProperty(VOTE_VALIDATE_PROP));
    if (leiosProducer != null && concreteEbGate != null && resolvedVoteValidateMode != null) {
      final LeiosEbValidatingGate voteGate = concreteEbGate;
      final LeiosVoteClosureCheck.Mode mode = resolvedVoteValidateMode;
      leiosProducer.setVoteClosureCheck(
          new LeiosVoteClosureCheck() {
            @Override
            public Mode mode() {
              return mode;
            }

            @Override
            public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
              EbFoldingBlockSink.Verdict verdict =
                  voteGate.validateForVote(announceSlot, ebHash, closure);
              return verdict.decision() == EbFoldingBlockSink.Verdict.Decision.FOLD
                  ? Outcome.VALID_OUTCOME
                  // Carry Gate B's measurement through verbatim — the failing entry's index and
                  // the spent-vs-never-seen classification of the missing inputs, which is what
                  // tells a bean-side false-reject from a genuinely invalid closure.
                  : Outcome.invalid(verdict.reason(), verdict.detail());
            }
          });
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🗳 vote-validate: vote-time EB closure check %s",
              mode == LeiosVoteClosureCheck.Mode.ENFORCE
                  ? "ENFORCE — withholds a vote on an invalid closure (owner-gated, post-soak)"
                  : "MONITOR — measures what ENFORCE would refuse (default; never gates a"
                      + " vote)"));
    }
  }

  /**
   * Boot stage: the EB tx-body observers — the #193 durable sidecar persist and the vote-ledger
   * closure-arrival tap — attached to both populate points. Extracted verbatim from
   * {@link #run}.
   */
  private static void wireEbTxObservers(
      EbTxStore ebTxStore,
      com.zw3rk.bean.node.leios.LeiosVoteLedger voteLedger,
      LeiosRelayStore demoLeiosStore,
      LeiosProducerService leiosProducer) {
    // #193 (RCA #189): persist every observed EB's tx bodies durably at their POPULATE point —
    // the
    // demo EB fetch (LeiosRelayStore.putTxs, line ~167 of LeiosEbFollower) and the CIP fetch
    // (LeiosProducerService.sink().ebFetched) — so a from-genesis restart's boot re-fold replays
    // EB-carried delegations regardless of RB-adoption fold timing. The EB layer is fetched on a
    // DEDICATED connection, so an EB routinely lands in memory AFTER its RB was already adopted
    // RB-only; the resolve-at-fold-time persist (ebTxsForSlot wrap) therefore missed those EBs,
    // leaving eb-txs.dat empty despite thousands of live folds. Observing at the populate point
    // captures every fetched EB. First-writer-wins per (slot, EB hash); a persist error is
    // swallowed so it
    // can
    // never wedge the fetch loop. Inert when the sidecar is off (ebTxStore == null / non-Leios).
    com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver ebPersist =
        ebTxStore == null
            ? null
            : (slot, ebHash, txs) -> {
              try {
                if (!txs.isEmpty() && !ebTxStore.contains(slot, ebHash)) {
                  ebTxStore.put(slot, ebHash, txs);
                }
              } catch (RuntimeException persistFailed) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    "⚠️ #193 EB tx-body persist failed at slot " + slot + ": " + persistFailed);
              }
            };
    // Vote-ledger closure-arrival tap: putTxs is the single populate point EVERY acquired
    // closure passes (standing pulls, ladder rungs, the targeted CertRB fetch, self-forged
    // mirrors — and the CIP sink via the producer's observer), so stamping the row's
    // closure_at_slot here covers all paths; the WHICH-path attribution rides the puller's
    // AcquisitionListener separately. Defensive: accounting must never wedge the fetch loop.
    com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver ledgerTap =
        voteLedger == null
            ? null
            : (slot, ebHash, txs) -> {
              try {
                voteLedger.onClosureLanded(slot);
              } catch (RuntimeException accountingFailed) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    "🗳 vote-ledger closure tap failed at slot "
                        + slot
                        + ": "
                        + accountingFailed);
              }
            };
    final com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver persistTap = ebPersist;
    final com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver closureTap = ledgerTap;
    com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver ebObserver =
        closureTap == null
            ? persistTap
            : persistTap == null
                ? closureTap
                : (slot, ebHash, txs) -> {
                  closureTap.onEbTxs(slot, ebHash, txs);
                  persistTap.onEbTxs(slot, ebHash, txs);
                };
    if (ebObserver != null) {
      if (demoLeiosStore != null) {
        demoLeiosStore.setEbTxObserver(ebObserver);
      }
      if (leiosProducer != null) {
        leiosProducer.setEbTxObserver(ebObserver);
      }
    }
  }

  /**
   * Boot stage: the --leios-wire demo layer — the offer graph, the dedicated EB fetch, the
   * notify-only ring intakes and the inbound serve. Extracted verbatim from {@link #run}.
   */
  private static void startDemoLeiosWire(
      LeiosRelayStore demoLeiosStore,
      LeiosProducerService leiosProducer,
      com.zw3rk.bean.node.leios.LeiosVoteLedger voteLedger,
      com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources closureSources,
      com.zw3rk.bean.node.leios.LeiosClosureFetchJournal closureFetchJournal,
      NetworkTarget target,
      RelayServer relay,
      int listenPort,
      AtomicBoolean running) {
    if (demoLeiosStore != null) {
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 --leios-wire demo: diffusing forged EBs over the demo wire (mux 18/19)");
      // ANNOUNCEMENT-TRIGGERED ACQUISITION (the no-offer hole fix): the dedicated EB-fetch
      // thread owns its LeiosClosurePuller for its whole lifetime and never returns it — so a
      // handle is captured here, published once the follow loop constructs it (pullerReady),
      // and read (never written) from the announcement-intake path below. A reconnect rebuilds
      // the puller with the SAME sources/store/running, so a stale reference here would only
      // ever point at an equally-valid puller — never null after the first publish.
      final java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller>
          closurePullerRef = new java.util.concurrent.atomic.AtomicReference<>();

      // THE OFFER GRAPH (default OFF). Armed, bean subscribes to the LeiosNotify stream of every
      // ring peer instead of just the one it fetches on, records who offered what in a bounded
      // book, leads each in-window wave with those peers, and dials a closure-offerer the moment
      // it volunteers. Unarmed, the book is null and the gate is the pass-through, so every path
      // below is exactly what it was: same wave composition, same LADDER_<n> labels, same
      // putVotes deposits, same announce+0 first dial.
      final boolean offerIntakeArmed =
          Boolean.getBoolean(
              com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferIntake.INTAKE_PROPERTY);
      final com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook offerBook =
          offerIntakeArmed
              ? new com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook(
                  Integer.getInteger(
                      "cardano.bean.leios.offer.book.points",
                      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook
                          .DEFAULT_MAX_TRACKED_POINTS))
              : null;
      // MANDATORY with intake, inert without it: N links carry the SAME network votes, and every
      // putVotes batch is re-broadcast to every downstream subscriber. See LeiosVoteDedupGate.
      final com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate voteDedupGate =
          offerIntakeArmed
              ? new com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate(
                  Integer.getInteger(
                      "cardano.bean.leios.vote.dedup.size",
                      com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate
                          .DEFAULT_CAPACITY))
              : com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate.DISABLED;
      final long announceClosureDeferMillis =
          announceClosureDeferMillis(
              System.getProperty(ANNOUNCE_CLOSURE_DEFER_PROPERTY), offerIntakeArmed);
      if (offerBook != null) {
        // Every journalled dial is stamped policy=OFFERED|BLIND, so the blind fallback's yield
        // is read off the record instead of assumed (acceptance predicate: EB_ABSENT collapses
        // on OFFERED dials and survives on BLIND ones).
        closureFetchJournal.setOfferProvenance(offerBook::hasOffered);
      }
      if (leiosProducer != null) {
        leiosProducer.setOfferBook(offerBook); // status-line gauge; null ⇒ fragment omitted
        leiosProducer.setVoteDedupGate(voteDedupGate); // ditto: DISABLED renders seen=0 dropped=0
        leiosProducer.setAnnouncedClosureAcquirer(
            point -> {
              var puller = closurePullerRef.get();
              if (puller != null) {
                // An announcement is not a consumed offer: the EB may not exist at any peer yet.
                // The defer keeps this first dial off the measured dead zone (0.3-12.8% SERVED at
                // announce+0..1s vs 76-91% at +2..4s). 0 unless the offer graph is armed to cover
                // that window with something better than a guess — see announceClosureDeferMillis.
                puller.escalateAfter(point, announceClosureDeferMillis);
              }
            });
      }
      // EB1 (#131): fetch the live EB layer on a DEDICATED connection to the target relay — the
      // relay withholds LeiosNotify on the chain-syncing link (testnet-wire.md), so the EB layer
      // must dial its own. Populates demoLeiosStore ⇒ EbFoldingBlockSink folds each RB's EB tx
      // bodies into the UTxO (closing the from-genesis EB-gap), decoupled from --leios-produce.
      // The shared loop reconnects with backoff and stops with the node (running::get).
      Thread.ofVirtual()
          .name("leios-eb-fetch")
          .start(
              () ->
                  com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.follow(
                      target.host(),
                      target.port(),
                      target.magic(),
                      // The standing notify link stays on --target; only the throwaway closure
                      // ladder fans out — in-window rungs RACE every source at once, salvage
                      // rungs rotate one per rung (see LeiosClosureSources).
                      closureSources,
                      demoLeiosStore,
                      running::get,
                      // Vote-ledger path attribution: OFFER / LADDER_n / ladder give-up per EB
                      // (the ledger implements the puller's AcquisitionListener; NONE when off).
                      voteLedger != null
                          ? voteLedger
                          : com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller
                              .AcquisitionListener.NONE,
                      // SELF-DIAGNOSING FETCH: the same journal the targeted CertRB backstop
                      // sweep reports into (above) — now the in-window ladder's dials are ALSO
                      // forensic (source, outcome, elapsed) instead of only the backstop's.
                      closureFetchJournal,
                      closurePullerRef::set,
                      // OFF unless -Dcardano.bean.leios.offer.intake=true (book null, gate
                      // DISABLED) — byte-identical to the pre-offer-graph follow.
                      new com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                          .OfferGraph(offerBook, voteDedupGate)));
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 --leios-wire demo: fetching the EB layer on a dedicated connection to "
              + target.host()
              + ":"
              + target.port());
      if (offerBook != null) {
        // IN-DEGREE > 1. The standing link already consumes --target's offers; every OTHER ring
        // peer gets a notify-only intake, so an EB held anywhere in the ring reaches the book
        // instead of being invisible until a blind rung happens to guess that peer.
        com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource standing =
            new com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource(
                target.host(), target.port(), target.magic());
        int intakes = 0;
        for (com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource source :
            closureSources.all()) {
          if (source.equals(standing)) {
            continue; // already subscribed, on the standing link
          }
          final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource intakeSource =
              source;
          Thread.ofVirtual()
              .name("leios-offer-intake-" + intakeSource.host() + ":" + intakeSource.port())
              .start(
                  () ->
                      com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferIntake.run(
                          intakeSource, demoLeiosStore, offerBook, voteDedupGate, running::get));
          intakes++;
        }
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 Leios offer intake ARMED: notify-only subscriptions to "
                + intakes
                + " ring peer(s) beside the standing link; announcement defer "
                + announceClosureDeferMillis
                + " ms");
        if (intakes == 0) {
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 Leios offer intake is armed but every closure source IS --target — there is"
                  + " nobody else to subscribe to, so the offer book can only ever hold what the"
                  + " standing link already sees. Name independent peers with"
                  + " -Dcardano.bean.leios.closure.peers=host:port,...");
        }
      }
      // EB3 (#131): also serve the demo Leios layer (mux 18/19) to INBOUND peers on the --listen
      // path, so peers dialing us pull our forged EBs — announce (BlockOffer) + body/txs. The
      // producer mirrors each forged EB into demoLeiosStore (mirrorForgedEbToDemo); the outbound
      // follow only loopback-serves, so without this the network can't fetch our EBs. leiosStore
      // is volatile (read live per connection), so attaching it after relay.start() is safe.
      if (relay != null) {
        relay.leiosRelay(demoLeiosStore);
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 --leios-wire demo: serving the EB layer to inbound peers on :" + listenPort);
      }
    }
  }

  /**
   * Boot stage: pick the η source the leadership-schedule emitter reads, by follow topology.
   * Extracted verbatim from {@link #run}; see the comment at the call site for the ordering.
   */
  private static EpochNonceView resolveEpochNonceView(
      FromGenesisEpochNonce fromGenesisEpochNonce,
      LiveEpochNonce liveEpochNonce,
      HeaderMonitor headerMonitor,
      boolean fromGenesisSeed,
      boolean producerMode,
      Optional<ShelleyGenesis> shelleyGenesis,
      ChainDbChainReader reader) {
    EpochNonceView nonceView = null;
    if (fromGenesisEpochNonce != null) {
      nonceView = fromGenesisEpochNonce; // #119: the folded network η, shared with the producer
    } else if (liveEpochNonce != null) {
      nonceView = liveEpochNonce;
    } else if (headerMonitor != null) {
      nonceView =
          new HeaderMonitorEpochNonceView(headerMonitor, () -> reader.tip().point().slotNo());
    } else if (fromGenesisSeed && producerMode) {
      nonceView =
          new SeedEpochNonceView(
              com.zw3rk.bean.ledger.conway.Nonce.NEUTRAL.value(),
              EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength()),
              () -> reader.tip().point().slotNo());
    }
    return nonceView;
  }

  /**
   * Boot stage: the --leadership-ical per-epoch schedule emitter. Extracted verbatim from
   * {@link #run}; the η source it runs on is resolved by the caller.
   */
  private static void startLeadershipScheduleEmitter(
      Path leadershipIcal,
      boolean producerMode,
      EpochNonceView nonceView,
      NetworkTarget target,
      String network,
      Optional<ShelleyGenesis> shelleyGenesis,
      PraosParams praos,
      LedgerStateTracker ledgerStateTracker,
      List<Path> poolKeysDirs,
      boolean fromGenesisSeed,
      AtomicBoolean running) {
    if (leadershipIcal != null && producerMode && nonceView != null) {
      Optional<Instant> sysStart = networkSystemStart(target.magic(), shelleyGenesis);
      if (sysStart.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "--leadership-ical disabled: no system start configured for " + network);
      } else {
        final Path icalOut = leadershipIcal;
        final EpochNonceView nonces = nonceView;
        final LedgerStateTracker tracker = ledgerStateTracker;
        final java.util.List<Path> keyDirs =
            poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
        // From-genesis: derive the schedule from the shelley-genesis — the SAME value
        // ProducerWiring's from-genesis seed uses; a named network uses the per-magic table. f and
        // the randomness window are the node's one PraosParams (K-FPARAM), the instance the forge
        // uses, so the emitter's leader test is bit-identical to the producer's forge.
        final EpochSchedule scheduleEpochs =
            fromGenesisSeed
                ? EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength())
                : EpochSchedule.forNetwork(network);
        final Ratio asc = praos.activeSlotCoeff();
        final Instant start = sysStart.get();
        // The next epoch's η is not final until the chain passes the randomness-stabilisation
        // window (⌈4k/f⌉ slots before the boundary); gate the next-epoch emit on it (#110).
        final long stabilityWindow = praos.randomnessStabilisationWindow();
        // The emit() calls below run the full-epoch VRF sweep (~690 s on preprod for 20 pools) —
        // a CPU-bound loop with no yield point, so it must live on a platform thread; on the old
        // virtual thread it pinned a carrier for the whole sweep (measured freezing block
        // adoption 693 s during the epoch-302 emission, preprod 2026-07-18).
        LeadershipScheduleEmitter.emitterLoopThread(
                () -> {
                  long emittedCur =
                      Long.MIN_VALUE; // last epoch whose CURRENT schedule was written
                  long emittedNext =
                      Long.MIN_VALUE; // last epoch whose NEXT (cur+1) schedule went out
                  long withheldNext =
                      Long.MIN_VALUE; // last epoch we logged a "next withheld" for
                  while (running.get()) {
                    long cur = nonces.currentEpoch();
                    byte[] curEta = cur != Long.MIN_VALUE ? nonces.forEpoch(cur) : null;
                    byte[] nextEta = nonces.nextEpochNonce();
                    long liveSlot = nonces.networkTipSlot();
                    // emit() itself refuses to generate a schedule whose η is not yet frozen
                    // (#111), so we just hand it the live slot + window and react to the result —
                    // the current epoch always emits; the next one is withheld until it freezes.
                    if (cur != Long.MIN_VALUE
                        && curEta != null
                        && cur != emittedCur
                        && tracker.poolDistributionForEpoch(cur).isPresent()) {
                      // Report the exact inputs so the schedule can be diffed against an
                      // independent computation (cross-check): η, f, the epoch's slot range, tip.
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "📅 epoch %d leadership inputs: η=%s f=%s slots [%d,%d)"
                                  + " liveSlot=%d",
                              cur,
                              curEta.length == 0 ? "neutral" : HexFormat.of().formatHex(curEta),
                              asc,
                              scheduleEpochs.firstSlotOf(cur),
                              scheduleEpochs.firstSlotOf(cur + 1),
                              liveSlot));
                      try {
                        LeadershipScheduleEmitter.emit(
                            icalOut.resolveSibling("leadership-" + cur + ".ics"),
                            cur,
                            curEta,
                            keyDirs,
                            tracker,
                            scheduleEpochs,
                            start,
                            asc,
                            liveSlot,
                            stabilityWindow);
                        emittedCur = cur;
                      } catch (Exception e) {
                        LOG.log(
                            System.Logger.Level.WARNING,
                            "⚠ leadership-ical emit failed: " + e.getMessage());
                      }
                    }
                    if (cur != Long.MIN_VALUE
                        && nextEta != null
                        && cur != emittedNext
                        && tracker.poolDistributionForEpoch(cur + 1).isPresent()) {
                      try {
                        LeadershipScheduleEmitter.Result r =
                            LeadershipScheduleEmitter.emit(
                                icalOut.resolveSibling("leadership-" + (cur + 1) + ".ics"),
                                cur + 1,
                                nextEta,
                                keyDirs,
                                tracker,
                                scheduleEpochs,
                                start,
                                asc,
                                liveSlot,
                                stabilityWindow);
                        if (r == LeadershipScheduleEmitter.Result.EMITTED) {
                          emittedNext = cur;
                        } else if (cur != withheldNext) {
                          withheldNext =
                              cur; // log the withholding once per epoch, not every poll
                          LOG.log(
                              System.Logger.Level.INFO,
                              String.format(
                                  "📅 next-epoch (%d) leadership schedule withheld: η not yet"
                                      + " stable (live slot %d < freeze slot %d) — will emit once"
                                      + " frozen (#110/#111)",
                                  cur + 1,
                                  liveSlot,
                                  LeadershipScheduleEmitter.epochNonceStableFrom(
                                      scheduleEpochs.firstSlotOf(cur + 1), stabilityWindow)));
                        }
                      } catch (Exception e) {
                        LOG.log(
                            System.Logger.Level.WARNING,
                            "⚠ leadership-ical emit failed: " + e.getMessage());
                      }
                    }
                    try {
                      Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                  }
                })
            .start();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "📅 --leadership-ical: emitting one schedule per epoch to"
                    + " %s/leadership-<epoch>.ics (current + next, once caught up)",
                icalOut.toAbsolutePath().getParent()));
      }
    }
  }

  /**
   * Boot stage: the producer's periodic registered-relay self-health probe. Extracted verbatim
   * from {@link #run}.
   */
  private static void startRelaySelfCheck(
      boolean producerMode,
      LedgerStateTracker ledgerStateTracker,
      ChainDbChainReader reader,
      NetworkTarget target,
      List<Path> poolKeysDirs,
      String network,
      AtomicBoolean running) {
    // Relay self-health check (producer only): periodically probe each forged pool's REGISTERED
    // relays (from the live ledger) — reachable? carries our chain? N2N is pull-based, so if the
    // address a pool advertises on-chain is unreachable or the inbound path doesn't terminate at
    // this node, every forged block orphans silently. Dialing our own registered address round-
    // trips the public relay back to our RelayServer, so a found intersect is an end-to-end proof
    // the inbound path reaches us. Runs on a virtual thread once caught up, then every ~10 min.
    if (producerMode && ledgerStateTracker != null) {
      final LedgerStateTracker selfCheckTracker = ledgerStateTracker;
      final ChainDbChainReader selfCheckReader = reader;
      final long selfCheckMagic = target.magic();
      final List<Path> selfCheckDirs =
          poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
      Thread.ofVirtual()
          .name("relay-selfcheck")
          .start(
              () -> {
                try {
                  Thread.sleep(60_000); // let the initial catch-up settle
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                while (running.get()) {
                  Point tip = selfCheckReader.tip().point();
                  if (!tip.isOrigin()) {
                    for (Path dir : selfCheckDirs) {
                      if (!Files.isDirectory(dir)) {
                        continue;
                      }
                      String pool = dir.getFileName().toString();
                      String poolId;
                      try {
                        poolId =
                            HexFormat.of()
                                .formatHex(
                                    Blake2b.hash224(
                                        PoolKeys.loadFrom(dir).coldVerificationKey()));
                      } catch (Exception e) {
                        continue; // not a pool-key dir
                      }
                      List<Relay> relays = selfCheckTracker.relaysOf(poolId);
                      if (relays.isEmpty()) {
                        LOG.log(
                            System.Logger.Level.INFO,
                            String.format(
                                "🩺 [relay] %s — no registered relay known yet (id %s…)",
                                pool, poolId.substring(0, 12)));
                        continue;
                      }
                      for (Relay poolRelay : relays) {
                        LOG.log(
                            System.Logger.Level.INFO,
                            RelayHealthCheck.probe(
                                    pool,
                                    poolId,
                                    relayHealthEndpoint(poolRelay),
                                    selfCheckMagic,
                                    tip,
                                    Duration.ofSeconds(8))
                                .describe());
                      }
                    }
                  }
                  try {
                    Thread.sleep(600_000); // re-check every ~10 minutes
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                }
              });
    }
  }

  /**
   * Boot stage: the pre-follow enforcement-posture banner (HE-A3 / HE-E2) and the deferred-rule
   * list. Extracted verbatim from {@link #run}.
   */
  private static void printEnforcementPosture(
      boolean enforceValidation,
      List<String> peers,
      HeaderMonitor headerMonitor,
      BlockValidator blockValidator,
      boolean enforceBootstrapWitnesses,
      boolean enforceExactChainExtensions,
      String snapshotPostureRow) {
    // HE-A3 / HE-E2: print the honest per-layer × per-path enforcement posture before following,
    // so an operator sees exactly what the node enforces vs only monitors (never an overclaim).
    // A-HIGH-14: the posture is derived from the WIRED objects, never from the flag alone — a
    // null HeaderMonitor / BlockValidator means that layer validates nothing, and the banner
    // says so.
    // L-A1: the same discipline for the multi-peer branch ledger gate. Its mode is a configured
    // value, so the banner gets it rather than assuming one; and an explicit enforce request that
    // cannot be installed (no BlockValidator) aborts the boot HERE, before any network I/O,
    // instead of being dropped inside followMultiPeer.
    MultiPeerBranchLedgerGate.Mode ledgerGateMode = MultiPeerBranchLedgerGate.configuredMode();
    if (!peers.isEmpty()) {
      MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
          ledgerGateMode, blockValidator != null);
    }
    EnforcementPosture.print(
        enforceValidation,
        !peers.isEmpty(),
        peers.size(),
        EnforcementPosture.resolvePhase2Enforce(
            enforceValidation, System.getProperty("cardano.bean.phase2.enforce")),
        headerMonitor != null,
        blockValidator != null,
        ledgerGateMode,
        snapshotPostureRow);
    if (!peers.isEmpty()) {
      // Never silent: the "no validator ⇒ no gate" and "off ⇒ no gate" outcomes used to produce no
      // log line at all, which is the same defect class as a monitor that reads as enforce.
      LOG.log(
          blockValidator == null || ledgerGateMode == MultiPeerBranchLedgerGate.Mode.OFF
              ? System.Logger.Level.WARNING
              : System.Logger.Level.INFO,
          " "
              + MultiPeerBranchLedgerGate.installReport(ledgerGateMode, blockValidator != null));
    }
    LOG.log(
        System.Logger.Level.INFO,
        " raw-wire: "
            + (StrictWireValidation.enforcementConfigured()
                ? "ENFORCE (owner-gated Conway admission/follow checks)"
                : "OFF (set -D"
                    + StrictWireValidation.ENFORCE_PROPERTY
                    + "=true only after reject-differential clearance)"));
    LOG.log(
        System.Logger.Level.INFO,
        " bootstrap-witness: "
            + (enforceBootstrapWitnesses
                ? "ENFORCE (global + owner-gated Byron input authorization)"
                : "OFF (requires global enforce and"
                    + " -Dcardano.bean.bootstrap-witness.enforce=true)"));
    LOG.log(
        System.Logger.Level.INFO,
        " chain-extension: "
            + (enforceExactChainExtensions
                ? "ENFORCE (owner-gated exact parent/slot/block-number succession)"
                : "OFF (set -Dcardano.bean.chain-extension.enforce=true under enforce mode)"));
    LOG.log(
        System.Logger.Level.INFO,
        " script-plan: "
            + (ScriptPurposePlan.enforcementConfigured()
                ? "ENFORCE (owner-gated script/reference/redeemer/datum checks)"
                : "OFF (set -D"
                    + ScriptPurposePlan.ENFORCE_PROPERTY
                    + "=true only after settled-history clearance)"));
    // HE-B5: and the honest list of rules bean decodes but does not yet enforce.
    // F-DEFERRED: report the node's OWN posture, not a hand-maintained constant. The gov-state
    // and CertState wiring already ran (wireLedgerStateIntoMempool + requireGovState), so a rule
    // this node actually enforces no longer appears in its own honesty banner.
    DeferredRules.print(DeferredRules.Posture.observe(blockValidator));
  }

  /**
   * Boot stage: the fast-restart local settled replay on the snapshot path. Extracted verbatim
   * from {@link #run}.
   */
  private static void replaySettledChainIntoCoreSink(
      byte[] snapshotStateBytes,
      BlockSink settledReplayCoreSink,
      LiveUtxo snapshotUtxo,
      ChainDb chainDb,
      BlockSink replaySink) {
    // Fast-restart local replay (lode/research/consensus/fast-restart-rca.md): on the snapshot
    // path a live ledger tracker forces a UTxO fresh-fold from the snapshot (#157 — σ is not
    // persisted, so resuming the overlay ahead of it desyncs σ). Without this, the follow then
    // re-fetched EVERY block in [snapshot, tip] over the NETWORK (~23 slots/s, ~28 min every
    // restart) even though that settled residue is already on local disk (ChainDb's settler
    // drains
    // it to the ImmutableDb). Replay that local settled chain through the CORE state sink now —
    // fold-only, idempotent per point, UTxO + σ in lockstep — so the sink advances to the settled
    // tip at disk speed and the follow below resumes at the tip, fetching only the volatile tail.
    // No-op for a pure relay (its overlay resumed near the tip) and for a fresh snapshot boot (an
    // empty store — the follow / opt-in turbo then fetches the residue). The from-genesis path
    // has
    // its own analog (FromGenesisCertStateReplay, #117); this is the snapshot-path counterpart.
    if (snapshotStateBytes != null
        && settledReplayCoreSink != null
        && snapshotUtxo != null
        && snapshotUtxo.currentPoint() != null) {
      // Part 3 (owner directive: as CPU-bound / as fast as possible): decode the local settled
      // chain
      // in parallel across the cores while applying it in chain order — byte-identical to the
      // serial
      // fold (ParallelSettledReplayTest pins UTxO + σ + η parity), just no longer
      // single-threaded.
      // Escape hatch -Dcardano.bean.replay.parallel=false restores the serial driver.
      if (Boolean.parseBoolean(System.getProperty("cardano.bean.replay.parallel", "true"))) {
        ParallelSettledReplay.rebuild(chainDb, replaySink, snapshotUtxo.currentPoint());
      } else {
        SettledSinkReplay.rebuild(chainDb, replaySink, snapshotUtxo.currentPoint());
      }
    }
  }

  /**
   * Boot stage: the from-genesis (snapshot-less) UTxO volatile-window resume. Extracted
   * verbatim from {@link #run}; see the comment inside for why it is confined to the LSM path.
   */
  private static void replayFromGenesisUtxoWindow(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      BlockSink foldedUtxoSink,
      ChainDb chainDb) {
    // From-genesis (snapshot-LESS) resume: re-apply the local UTxO volatile window (RCA:
    // lode/research/storage/utxo-resume-loses-volatile-window.md). The block above re-applies the
    // local chain into the whole core sink ONLY on the snapshot path; the from-genesis boot
    // re-folds σ (FromGenesisCertStateReplay) and η (FromGenesisEpochNonce) from the whole local
    // chain but leaves the off-heap UTxO overlay at its durable checkpoint, and the follow then
    // seeds at the LOCAL chain tip and validates forward — so nothing ever re-applies the window
    // (checkpoint, local-tip] into the UTxO. Since fix (1) bounded the fold to the durable tip
    // (the window is no longer settled into the runs), every recent (< k deep) UTxO — that day's
    // wallet funding — was dropped on every from-db resume until a genesis resync. Re-apply that
    // window here into the UTxO sub-sink ONLY (foldedUtxoSink — NOT the composed followSink,
    // whose
    // σ/η/gov are already at the tip and must not be re-fed), reusing SettledSinkReplay. Bounded
    // (< k blocks), idempotent per point, and fail-graceful (a per-block throw stops at the last
    // good point). Off the SnapshotUtxoLsm path the corruption class cannot arise (no durable
    // runs), so this is confined to it — the same guard as the DeepReanchorRederive wiring.
    if (snapshotStateBytes == null
        && snapshotUtxo instanceof SnapshotUtxoLsm lsmResume
        && foldedUtxoSink != null
        && lsmResume.currentPoint() != null) {
      ResumeUtxoReplay.rebuild(chainDb, foldedUtxoSink, lsmResume.currentPoint());
    }
  }

  /**
   * The OverlayResumePolicy outcome: the possibly-advanced snapshotPoint + the #157 σ-resume flag.
   */
  private record OverlayResume(Point snapshotPoint, boolean sigmaResume) {}

  /**
   * Reconcile a reopened snapshot-path overlay with the checkpoint policy (OverlayResumePolicy):
   * TRUST-resume keeps the overlay at the validated checkpoint (σ/gov/η resume there); an untrusted
   * checkpoint resumes only when the chain store holds its block (else rebuild from the snapshot);
   * with a live σ tracker a divergent overlay is fresh-folded from the snapshot base (#157).
   * Extracted verbatim from the boot sequence (GOD-2); behaviour-identical. Verified by
   * FullNodeSnapshotBootHarnessTest, incl. the double-boot resume scenario.
   */
  private static OverlayResume resumeSnapshotOverlay(
      LiveUtxo snapshotUtxo,
      LedgerPoint basePoint,
      byte[] snapshotStateBytes,
      boolean trustResume,
      ChainDb chainDb,
      Point snapshotPoint) {
    boolean sigmaResumeEngaged = false;
    if (snapshotUtxo != null && basePoint != null && snapshotUtxo.currentPoint() != null) {
      LedgerPoint resume = snapshotUtxo.currentPoint();
      OverlayResumePolicy.Start start =
          OverlayResumePolicy.decide(snapshotStateBytes != null, resume, basePoint, trustResume);
      if (start == OverlayResumePolicy.Start.RESUME_FROM_CHECKPOINT && trustResume) {
        // #157 producer TRUST resume: keep the overlay at the validated settled point and let the
        // boot replay fold only (settledPoint, tip] from local disk (the settled residue + the #20
        // volatile fragment). Unlike the relay resume below we do NOT roll the chain back — the
        // whole
        // local chain beyond the settled point is folded forward, so σ + UTxO advance in lockstep.
        snapshotPoint = Point.at(resume.slot(), resume.hash());
        sigmaResumeEngaged = true;
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "↻ #157 TRUST resume: keeping the live UTxO overlay at the validated checkpoint"
                    + " slot %d — σ+gov+η resume here; folding only (checkpoint, tip] locally",
                resume.slot()));
      } else {
        switch (start) {
          case RESUME_FROM_CHECKPOINT -> {
            var tip = chainDb.tip();
            boolean aligned =
                tip.isEmpty()
                    || Arrays.equals(tip.get().hash(), resume.hash())
                    || chainDb.rollbackTo(resume.hash());
            if (aligned) {
              snapshotPoint = Point.at(resume.slot(), resume.hash());
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "↻ resuming the live UTxO from slot %d (checkpoint)", resume.slot()));
            } else {
              snapshotUtxo.reset(
                  basePoint); // ChainDb lacks the checkpoint's block → rebuild from snapshot
            }
          }
          case FRESH_FOLD_FROM_SNAPSHOT -> {
            // Only act if the overlay is actually ahead — else it is already at the base, nothing
            // to
            // do. Ahead + a ledger tracker ⇒ discard the resumed overlay and rebuild from the
            // snapshot.
            if (resume.slot() > basePoint.slot() && !resume.equals(basePoint)) {
              snapshotUtxo.reset(basePoint);
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "↻ ledger tracker active — fresh-folding the live UTxO from snapshot slot %d"
                          + " (overlay resume would desync σ, #157)",
                      basePoint.slot()));
            }
          }
        }
      }
    }
    return new OverlayResume(snapshotPoint, sigmaResumeEngaged);
  }

  /**
   * Reconcile a reopened from-genesis overlay with the local chain store (the pure
   * GenesisOverlayResume decision): reset-to-genesis on genuine divergence, realign when ahead on
   * the same chain, resume on benign checkpoint-lag. Extracted verbatim from the boot sequence
   * (GOD-2); behaviour-identical. Verified by the double-boot from-genesis harness scenario.
   */
  private static void reconcileFromGenesisOverlay(
      LiveUtxo snapshotUtxo, ChainDb chainDb, Path dbDir) {
    // A recovered closure asked for a re-fold. A diverged overlay looks IDENTICAL to a healthy
    // one by its points, so only this marker can turn the restart into a repair.
    boolean refoldRequired = com.zw3rk.bean.node.leios.LeiosRefoldMarker.present(dbDir);
    if (refoldRequired) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios REFOLD PENDING — rebuilding the UTxO overlay from genesis over the local"
              + " chain store, then clearing "
              + com.zw3rk.bean.node.leios.LeiosRefoldMarker.path(dbDir));
    }
    LedgerPoint resume = snapshotUtxo.currentPoint();
    Optional<LedgerPoint> tip = chainDb.tip().map(b -> new LedgerPoint(b.slotNo(), b.hash()));
    // A point is on the chain store's chain iff the store holds a block at its hash whose slot
    // matches — spanning the volatile + immutable stores (ChainDb.get). A pure read; no mutation.
    java.util.function.Predicate<LedgerPoint> onChain =
        p -> chainDb.get(p.hash()).filter(b -> b.slotNo() == p.slot()).isPresent();
    switch (GenesisOverlayResume.decide(
        Optional.ofNullable(resume), tip, onChain, refoldRequired)) {
      case RESET_TO_GENESIS -> {
        // A genuine divergence (a fork, or an ahead checkpoint over an empty/wiped store): the
        // checkpoint is on a chain the local store does not hold and there is no tip to realign
        // onto. Reset to genesis so the overlay rebuilds cleanly from slot 0 (avoids serving a
        // stale, off-chain UTxO set — magic-164 2026-06-25).
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "↻ from-genesis: reopened durable UTxO overlay (checkpoint slot %d) diverges from"
                    + " the chain store (%s) — its checkpoint is not on the chain we hold;"
                    + " resetting the overlay to genesis so it rebuilds cleanly from slot 0 (avoids"
                    + " serving a stale, off-chain UTxO set — magic-164 2026-06-25)",
                resume == null ? -1 : resume.slot(),
                tip.map(t -> "tip slot " + t.slot()).orElse("empty")));
        snapshotUtxo.reset(GENESIS_POINT);
        // The rebuild this marker asked for is now under way — clear it, or EVERY boot rebuilds.
        com.zw3rk.bean.node.leios.LeiosRefoldMarker.clear(dbDir);
      }
      case REALIGN_TO_TIP -> {
        // #84 — the benign volatile-lost restart: the overlay checkpoint #83's periodic persist
        // wrote at the live tip is AHEAD of the chain store's durable tip (a non-clean restart
        // dropped the store's <k blocks), but both sit on the SAME chain. Realign the overlay
        // DOWN to the chain-store tip (the #74 rewind primitive) — discarding only the ahead part
        // (tip, checkpoint] (which the follow re-fetches forward) and PRESERVING the runs ≤ tip —
        // instead of resetting to genesis (which forced a never-finishing from-genesis rebuild on
        // every restart; live: checkpoint slot 2391390 vs chain-store tip 2343292, magic-164
        // 2026-06-26). tip is necessarily present here (REALIGN_TO_TIP requires a non-empty tip).
        LedgerPoint to = tip.orElseThrow();
        boolean rewound = snapshotUtxo.realignTo(to);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "↻ from-genesis: reopened durable UTxO overlay (checkpoint slot %d) is ahead of the"
                    + " chain store (tip slot %d) but on the same chain — %s to the tip and"
                    + " re-following the (tip, checkpoint] window forward (no from-genesis"
                    + " rebuild)",
                resume == null ? -1 : resume.slot(),
                to.slot(),
                rewound ? "realigned the overlay" : "the overlay was already at/behind the tip"));
      }
      case RESUME -> {
        if (resume != null
            && resume.slot() != 0
            && tip.map(t -> t.slot() > resume.slot()).orElse(false)) {
          // A benign lag (checkpoint below the tip, on-chain): log that we resume over the
          // existing runs (no rebuild) so an operator can tell this apart from the realign/reset
          // paths in the logs.
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "↻ from-genesis: reopened durable UTxO overlay (checkpoint slot %d) lags the"
                      + " chain store (tip slot %d) but is on-chain — resuming over the existing"
                      + " runs and re-applying the lag-gap from local storage (no from-genesis"
                      + " rebuild)",
                  resume.slot(), tip.get().slot()));
        }
      }
    }
  }

  /**
   * #117/#193/WP9 from-genesis CertState rebuild: replay the local durable chain (genesis→tip)
   * through the tracker before the follow starts — including EB-carried certs resolved
   * sidecar-first (with the legacy slot-only fallback) and a never-throwing targeted closure fetch
   * that persists through to the sidecar. Extracted verbatim from the boot sequence (GOD-2);
   * behaviour-identical. The from-genesis guard stays at the call site.
   */
  private static void rebuildFromGenesisCertState(
      ChainDb chainDb,
      LedgerStateTracker ledgerStateTracker,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots) {
    // #193: fold EB-carried certs the RB-only replay would miss, resolved from the durable
    // sidecar (populated by the live persist-through below on prior runs). Empty on a cold boot
    // or a non-Leios net (ebTxStore == null) ⇒ behaviour-identical to the historical RB-only
    // 2-arg rebuild. This is the boot-path seam FromGenesisCertStateReplay documents.
    // WP9: the boot replay's targeted closure fetch deposits into its own relay store (the
    // live demo store is built later), persisting through to the sidecar (#193) so the fetch
    // is durable; the resolver unions sidecar + fetch deposits.
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore bootFetchStore =
        wire != NodeConfig.LeiosWire.NONE
            ? new com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore()
            : null;
    if (bootFetchStore != null && ebTxStore != null) {
      bootFetchStore.setEbTxObserver(
          (slot, ebHash, txs) -> {
            try {
              if (!txs.isEmpty() && !ebTxStore.contains(slot, ebHash)) {
                ebTxStore.put(slot, ebHash, txs);
              }
            } catch (RuntimeException persistFailed) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  "⚠️ boot closure-fetch persist failed at slot " + slot + ": " + persistFailed);
            }
          });
    }
    EbFoldingBlockSink.ClosureResolver bootEbTxs =
        (slot, ebHash) -> {
          if (ebTxStore != null) {
            // S-EBTX-GROW: the replay asks only for certified EBs' closures (the parent a CertRB
            // certifies), so this is where the whole local chain's certified set is rebuilt.
            ebTxStore.markCertified(slot, ebHash);
            Optional<List<byte[]>> sidecar = ebTxStore.get(slot, ebHash);
            if (sidecar.isPresent() && !sidecar.get().isEmpty()) {
              return sidecar;
            }
            // P1: a store written by a pre-(slot, EB hash) bean holds slot-only records. Serve
            // them so an in-place upgrade keeps its EB history, but say so loudly — a slot-only
            // resolution cannot tell two EBs announced at the same slot apart.
            Optional<List<byte[]>> legacy = ebTxStore.getLegacyBySlot(slot);
            if (legacy.isPresent() && !legacy.get().isEmpty()) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "⚠️ LEIOS legacy EB closure: slot %d resolved WITHOUT an EB-hash binding"
                          + " (pre-P1 sidecar record) — it may not be the certified EB's closure."
                          + " Refold with a rebuilt sidecar to converge.",
                      slot));
              return legacy;
            }
          }
          return bootFetchStore != null ? bootFetchStore.txsFor(slot, ebHash) : Optional.empty();
        };
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources bootClosureSources =
        com.zw3rk.bean.node.leios.LeiosClosureSourceResolver.resolve(target, peerRoots);
    EbFoldingBlockSink.ClosureFetcher bootFetcher =
        bootFetchStore == null
            ? EbFoldingBlockSink.ClosureFetcher.NONE
            : (announceSlot, ebHash) -> {
              try {
                // MULTI-SOURCE (2026-08-26): the boot replay sweeps every closure source too.
                // This is the path that re-folds a diverged ledger, so it is the LAST place
                // that should be able to miss a closure one other peer would have served.
                return bootClosureSources.sweep(
                    new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(
                        announceSlot, ebHash),
                    com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                        .TARGETED_REPLY_TIMEOUT_NANOS,
                    (source, point, replyTimeoutNanos) ->
                        com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                            .fetchClosure(
                                source.host(),
                                source.port(),
                                source.magic(),
                                point,
                                bootFetchStore,
                                replyTimeoutNanos));
              } catch (RuntimeException never) {
                // ClosureFetcher contract: NEVER throws. fetchClosure already swallows
                // connection/protocol
                // failures internally (returns false); this backstop keeps any future fetchClosure
                // regression from escaping into the fold sink and wedging the follow — a miss is
                // handled
                // loudly by the body-only continue + the shared per-EB closure budget. (DEF-5:
                // KEEP.)
                return false;
              }
            };
    FromGenesisCertStateReplay.rebuild(chainDb, ledgerStateTracker, bootEbTxs, bootFetcher);
    if (ebTxStore != null) {
      // S-EBTX-GROW: the replay walked every block the local chain holds and marked the EB each
      // CertRB certifies, so the in-memory certified set is now complete for the chain on disk.
      // Only now may the sidecar collect uncertified EBs; the live fold marks the rest.
      ebTxStore.markCertifiedSetComplete();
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
   * K-ENACTSEED — everything {@link RatifyMonitor} needs that does <b>not</b> come from the live
   * trackers, in the one shape both boots can supply.
   *
   * <p>The recurring monitor used to be gated on {@code govSeed != null && snapshotQueryState !=
   * null}, i.e. on a <b>snapshot</b>. That guard also gated the single line that installs {@code
   * LedgerStateTracker.setEnactedIdsForEpoch}, so a from-genesis producer kept the tracker's
   * default {@code e -> List.of()} and never returned the deposit of an ENACTED governance action —
   * measured on magic-164 as 2 × 100 000 ADA missing from an owner's reward account, deflating
   * total active stake ~0.055 % and under-paying every pool every epoch through the
   * apparent-performance denominator.
   *
   * <p>What the monitor actually needs is this record. A snapshot builds it from the decoded
   * {@code ConwayGovState}/{@code VState}; a from-genesis boot builds it from {@code
   * conway-genesis.json} plus the live folded state. Neither is a "fake seed" for the other: each
   * is the authoritative source of these values on its own boot path.
   *
   * @param epochs the network's epoch schedule
   * @param bootstrapEpoch the last epoch NOT monitored ({@code +1} is the first boundary)
   * @param initialRelation the per-purpose enacted-action chain entering the first boundary
   * @param currentPParams the pparams RATIFY reads (the served ones, or the monitor's own chain)
   * @param bestEffortInputs epoch → committee / DRep-expiry / per-action expiry / treasury; the
   *     distributions in it are placeholders that {@code LiveRatifyInputs} replaces
   * @param adoptCandidatePParams where each boundary's candidate pparams go so {@link
   *     #currentPParams} stays self-consistent across boundaries. The snapshot arm discards them
   *     (the SERVED pparams are authoritative, and writing them into consensus-visible state stays
   *     behind {@code -Dcardano.bean.ratify.enact}); the from-genesis arm threads them into its own
   *     holder, because the alternative — ratifying epoch 40 against the epoch-0 genesis protocol
   *     version — would ignore every hard fork and parameter change the chain has enacted. Nothing
   *     consensus-visible reads that holder: a snapshot-less boot has no BlockValidator, no served
   *     pparams and a relaxed mempool.
   * @param origin a short word for the boot banner, so a log says which seed armed the monitor
   */
  record RatifySeed(
      EpochSchedule epochs,
      long bootstrapEpoch,
      com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
      java.util.function.Supplier<byte[]> currentPParams,
      java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
          bestEffortInputs,
      java.util.function.Consumer<byte[]> adoptCandidatePParams,
      String origin,
      java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
          adoptOutcome) {}

  /**
   * Assemble the governance wiring: decode the snapshot's governance seed, build the epoch schedule
   * + live govActionLifetime supplier, seed the vote-delegation state, construct the
   * GovernanceTracker (TRUST-resume / snapshot-seeded / bare), the ProtocolVersionEnactor, and the
   * one-shot GovernanceEnactor whose enact consumer fans into the served state + BlockValidator +
   * Mempool. Extracted verbatim from the boot sequence (GOD-2); behaviour-identical (the enact
   * consumer captures the effectively-final params directly — run() keeps its own final copies for
   * the RatifyMonitor block).
   */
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
    return buildGovernance(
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
        (effectiveEpoch, pp) -> {
          /* no reward-parameter consumer (callers without a ledger-state tracker) */
        });
  }

  /**
   * As above, additionally handing each pparams array the one-shot enactor applies to {@code
   * rewardParamsSink} (L-RWPP), keyed by the epoch it is in force for.
   */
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
    // Decode the snapshot's governance seed (tabled proposals + votes, committee, prev-action
    // roots, and the pulser's pre-computed DRep/SPO stake distributions). Defensive: a decode
    // failure disables governance enactment but never stops the node following.
    SnapshotLedgerStateFactory.GovernanceSeed govSeed =
        snapshotStateBytes != null && snapshotQueryState != null
            ? NodeBootstrap.decodeGovernanceSeed(
                snapshotStateBytes, snapshotQueryState, network, basePoint)
            : null;

    // Keep the on-chain governance state current with the followed chain — the live inputs for
    // the RATIFY/ENACT engine (increment 6a). Seeded from the snapshot's ConwayGovState so the
    // proposals + votes that predate the bootstrap are present (the DRep-vote-delegation state is
    // not needed here — the DRep stake distribution comes from the pulser snapshot, not from
    // re-deriving delegations). The follow path folds later votes on top. Defensive (never throws
    // out, so it cannot stall the follow loop); no precise rollback undo yet — see its Javadoc.
    // Capture the byte-exact GovActionState meta (gasProposedIn = the block's epoch;
    // gasExpiresAfter = gasProposedIn + govActionLifetime) for proposals tabled by FOLLOWED
    // blocks, so GetProposals (31) can serve a post-snapshot proposal byte-exactly (residual 2).
    // govActionLifetime is itself governance-updatable: a ParameterChange enacted between the
    // snapshot point and a later-tabled proposal makes the snapshot value stale. So read the
    // CURRENTLY-ENACTED lifetime each fold from the SAME authoritative served PParams CBOR the
    // enactment engine writes through — the GovernanceEnactor's `enact` consumer updates
    // snapshotQueryState, and protocolParametersCbor() returns the live effective pparams (not a
    // frozen snapshot value, and not a parallel pparams source). cardano-ledger Gov.addAction:
    // gasExpiresAfter = currentEpoch + (pp ^. ppGovActionLifetimeL), where pp is the CURRENT
    // enacted params at the action.
    final EpochSchedule govEpochs = EpochSchedule.forNetwork(network);
    // K-ENACTSEED: from genesis there is no served pparams, so the authoritative Conway parameters
    // are the genesis ones threaded forward by the monitor's own ratification chain. The holder is
    // seeded with conway-genesis + the shelley-genesis protocol version and advanced by the
    // monitor's sink below; nothing else reads it (from genesis there is no BlockValidator, no
    // mempool pparams and no N2C-served state), so this cannot apply a candidate parameter to
    // anything consensus-visible — it only keeps RATIFY self-consistent across boundaries.
    final java.util.concurrent.atomic.AtomicReference<byte[]> genesisPParams =
        new java.util.concurrent.atomic.AtomicReference<>(
            snapshotStateBytes == null
                ? conwayGenesis
                    .filter(ConwayGenesis::ratifyCapable)
                    .map(
                        conway ->
                            conway.conwayPParams(
                                shelleyGenesis.map(ShelleyGenesis::protocolMajor).orElse(0),
                                shelleyGenesis.map(ShelleyGenesis::protocolMinor).orElse(0)))
                    .orElse(null)
                : null);
    final java.util.function.LongSupplier liveGovActionLifetime =
        snapshotQueryState != null
            ? () ->
                SnapshotLoader.loadGovActionLifetime(snapshotQueryState.protocolParametersCbor())
            : () -> {
              byte[] pp = genesisPParams.get();
              return pp == null ? -1L : SnapshotLoader.loadGovActionLifetime(pp);
            };
    // Seed the vote-delegation state from the snapshot DState (staker → DRep) so
    // GetFilteredVoteDelegatees (28) reflects delegations made BEFORE the snapshot point, not
    // just
    // the ones the live fold accumulates — matching what a stock node serves from accountsMap.
    VoteDelegationState seedVoteDelegation = VoteDelegationState.EMPTY;
    if (snapshotStateBytes != null) {
      try {
        // L-RATFRZ: WITH the DRep registrations of the snapshot's VState. ofDelegations left the
        // registered set empty, so DRepStakeDistribution.from dropped every DRep registered before
        // the snapshot from the recurring monitor's live distribution — its tally saw only DReps
        // registered afterwards (and those it then called expired, being absent from the seed).
        seedVoteDelegation =
            VoteDelegationState.restore(
                SnapshotLoader.loadVoteDelegations(snapshotStateBytes),
                SnapshotGovStateLoader.decodeRegisteredDReps(
                    SnapshotLoader.rawVState(snapshotStateBytes)));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "snapshot vote-delegations unavailable (GetFilteredVoteDelegatees seeds empty): " + e);
      }
    }
    // #157 WP-C: on a TRUST resume seed the live governance tracker from the checkpoint's decoded
    // GovState + VoteDelegationState (at settledPoint) instead of the snapshot seed, so gov
    // resumes
    // in lockstep with σ/UTxO/η and the follow folds only (settledPoint, tip] on top. Same slot→
    // epoch + live-lifetime meta-capture wiring as the snapshot path. Otherwise: the snapshot
    // seed.
    GovernanceTracker governanceTracker;
    if (sigmaResume && snapshotUtxo != null) {
      var gc = LedgerCheckpointResume.restoreGovernance(ledgerResume.get());
      governanceTracker =
          new GovernanceTracker(
              gc.gov(), gc.voteDelegation(), govEpochs::epochOf, liveGovActionLifetime);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "↻ #157 TRUST resume: governance state restored from the checkpoint (%d tabled"
                  + " proposals, %d vote-delegations)",
              gc.gov().tabledProposals().size(), gc.voteDelegation().delegations().size()));
    } else {
      governanceTracker =
          snapshotUtxo != null
              ? (govSeed != null
                  ? new GovernanceTracker(
                      govSeed.seed().govState(),
                      seedVoteDelegation,
                      govEpochs::epochOf,
                      liveGovActionLifetime)
                  // K-ENACTSEED: from genesis, wire the SAME slot→epoch + live-lifetime meta
                  // capture. Without it a from-genesis tracker records no gasExpiresAfter, so
                  // RATIFY cannot tell an expired action from a live one (and GetProposals served
                  // meta-less proposals). The lifetime supplier reads the genesis pparams above.
                  : new GovernanceTracker(
                      GovState.EMPTY,
                      VoteDelegationState.EMPTY,
                      govEpochs::epochOf,
                      liveGovActionLifetime))
              : null;
    }
    // The snapshot's VState authorizations seed the committee fold; from genesis there are none and
    // every authorization is folded off the chain (GovernanceTracker.applyCommitteeCerts).
    if (governanceTracker != null && govSeed != null) {
      governanceTracker.seedCommitteeHotAuthorizations(govSeed.committeeHotAuthorizations());
    }

    // Keep the served pparams' protocol version current with the followed chain (increment 6
    // step 3): when a followed Conway header's protocol version differs from the served one,
    // enact
    // the bump into the served pparams — exact, no vote tally. Only with a served snapshot state.
    ProtocolVersionEnactor pvEnactor =
        snapshotQueryState != null
            ? new ProtocolVersionEnactor(snapshotQueryState::protocolParametersCbor)
            : null;

    // Drive RATIFY/ENACT at the first epoch boundary (increment 6 step 5/the epoch trigger): run
    // the full vote tally over the live gov-state + the snapshot's distributions and write any
    // enacted pparams (incl. a ratified ParameterChange's cost model) to the served state.
    // Engaged
    // only when the per-network epoch schedule self-checks against the snapshot; composes with
    // the
    // header-driven pvEnactor (both write the served pparams). See GovernanceEnactor.
    // Apply an enacted ParameterChange to ALL pparams consumers, not just the N2C-served copy:
    // the block validator and the mempool would otherwise keep validating against the snapshot's
    // frozen pparams (e.g. a govActionDeposit the network has since changed via governance →
    // ProposalDepositIncorrect false-reject → an enforce-mode follower halts). The params are
    // effectively final here, so the enact consumer captures them directly; either may be null
    // when no snapshot/validation is wired.
    GovernanceEnactor govEnactor =
        govSeed != null && governanceTracker != null
            ? GovernanceEnactor.pointAware(
                govSeed.epochs(),
                govSeed.bootstrapEpoch(),
                govSeed.seed(),
                govSeed.committeeHotAuthorizations(),
                govSeed.committeeMinSize(),
                governanceTracker::govState,
                snapshotQueryState::protocolParametersCbor,
                // L-RAT: the treasury pot RATIFY bounds a TreasuryWithdrawals against. Late-bound:
                // the LedgerStateTracker that owns the pots is built after this wiring, and the
                // supplier reads 0 until it exists — which stalls a withdrawal rather than
                // over-drawing against Long.MAX_VALUE.
                treasury,
                oneShotEnactSink(
                    blockValidator, mempool, rewardParamsSink, snapshotQueryState::enact))
            : null;
    if (govSeed != null) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚖️  governance enactment armed for the epoch %d boundary (committee %d members,"
                  + " %d DReps, %d pools in the ratification distributions)",
              govSeed.bootstrapEpoch() + 1,
              govSeed.seed().committeeMembers().size(),
              govSeed.seed().dRepDistribution().perDRep().size(),
              govSeed.seed().poolStakes().size()));
    }
    return new GovernanceWiring(
        govSeed,
        governanceTracker,
        pvEnactor,
        govEnactor,
        govEpochs,
        liveGovActionLifetime,
        seedVoteDelegation,
        buildRatifySeed(
            govSeed,
            snapshotStateBytes,
            snapshotQueryState,
            governanceTracker,
            conwayGenesis,
            genesisPParams,
            govEpochs,
            basePoint,
            treasury));
  }

  /**
   * The one-shot {@link GovernanceEnactor}'s enact consumer: one enacted pparams blob fanned into
   * every consumer. Package-visible for the regression test.
   *
   * <p>L-ENACT2: every write is absolute, so the enactor re-delivers the SAME latched outcome to
   * all of them when any one throws. The order narrows the split a failure leaves behind: the pure
   * decodes run before anything is written, and the N2C-served blob — the one consumer the node
   * advertises — is committed last, so it never announces pparams that validation and admission do
   * not yet use.
   *
   * <p>BEAN-AR2-26: the mempool also takes the enacted protocol MAJOR, so a ratified hard fork
   * reaches phase-2 costing at admission, not only the scalars beside it.
   */
  static java.util.function.BiConsumer<Long, byte[]> oneShotEnactSink(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      java.util.function.Consumer<byte[]> served) {
    return (effectiveEpoch, pp) -> {
      ProtocolParams enacted = SnapshotLoader.protocolParamsFromArray(pp);
      int enactedMajor = Math.toIntExact(Enact.protocolVersionOf(pp).major());
      if (blockValidator != null) {
        blockValidator.refreshProtocolParams(
            effectiveEpoch, enacted, enactedMajorOrNull(pp)); // phase-1 + fork history (L-A4r)
      }
      if (mempool != null) {
        mempool.setProtocolParams(enacted); // mempool admission
        mempool.setProtocolMajor(enactedMajor); // mempool phase-2 costing
      }
      rewardParamsSink.accept(effectiveEpoch, pp); // L-RWPP: rho/tau/a0/nOpt
      served.accept(pp); // N2C-served pparams (GetCurrentPParams) — committed last
    };
  }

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
   * K-ENACTSEED — assemble the {@link RatifySeed} from whichever source this boot actually has.
   *
   * <p><b>Snapshot arm</b>: the decoded {@code GovernanceSeed} + the served pparams. Since L-RATFRZ
   * the seed supplies only what has no live source — the boot committee membership and quorum, each
   * snapshot proposal's expiry and {@code gasProposedIn} — and the electorate itself is live, as on
   * the from-genesis arm ({@link #recurringRatifyInputs}). The one-shot {@code GovernanceEnactor}
   * still ratifies the first boundary on the snapshot's frozen pulser, whose electorate and
   * distribution come from the same instant.
   *
   * <p><b>From-genesis arm</b>: {@code conway-genesis.json} is the governance seed. The committee
   * membership and its quorum come from the file, each member's HOT credential from the chain fold
   * ({@code GovernanceTracker.committeeHotAuthorizations}), each action's expiry from the live
   * {@code GovState} meta, and the treasury bound from the live pots — so nothing here is invented.
   * It arms only when the file carries the voting thresholds; without them ratification would run
   * against a DEFAULT threshold and could enact a set the network did not, and an enacted action's
   * deposit is stake. Fail-closed there means the deposit is returned late (at expiry) rather than
   * wrongly, which is the recoverable direction.
   *
   * <p><b>DRep expiry has no exact live source on either arm.</b> Nothing on the live path tracks
   * {@code drepExpiry}. K-ENACTSEED reported every DRep as NOT expired, which keeps a stale No in
   * the denominator (conservative) but also counts a stale YES (not conservative once an action
   * can outlive {@code dRepActivity}). L-RATFRZ keeps "not expired" and additionally requires each
   * Yes to be provably live — see {@link #recurringRatifyInputs}. Under-ratifying costs a late
   * deposit return; over-ratifying would credit stake the network never credited.
   */
  private static RatifySeed buildRatifySeed(
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      GovernanceTracker governanceTracker,
      Optional<ConwayGenesis> conwayGenesis,
      java.util.concurrent.atomic.AtomicReference<byte[]> genesisPParams,
      EpochSchedule govEpochs,
      LedgerPoint basePoint,
      java.util.function.LongSupplier treasury) {
    if (governanceTracker == null) {
      return null; // RATIFY needs the live governance state on either arm
    }
    final GovernanceTracker gov = governanceTracker;
    if (govSeed != null && snapshotQueryState != null) {
      final SnapshotLedgerStateFactory.GovernanceSeed seed = govSeed;
      Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> proposedIn = Map.of();
      try {
        proposedIn =
            SnapshotGovStateLoader.decodeProposedIn(
                SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      } catch (RuntimeException e) {
        // Without it no Yes on a snapshot proposal is provable: the tally only gets harder.
        LOG.log(System.Logger.Level.WARNING, "snapshot gasProposedIn unavailable: " + e);
      }
      LiveCommittee committee =
          new LiveCommittee(
              seed.seed().committeeMembers(),
              seed.seed().committeeThreshold(),
              !seed.seed().committeeMembers().isEmpty());
      final Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> seedProposedIn =
          proposedIn;
      final long seedActivity = dRepActivityOf(snapshotQueryState.protocolParametersCbor());
      return new RatifySeed(
          seed.epochs(),
          seed.bootstrapEpoch(),
          seed.seed().govRelation(),
          snapshotQueryState::protocolParametersCbor,
          epoch ->
              recurringRatifyInputs(
                  committee,
                  gov,
                  seed.committeeMinSize(),
                  epoch,
                  // L-RAT: the real treasury pot, fail-closed to 0 before pots are seeded — a
                  // stalled withdrawal is re-ratified next boundary, an over-draw is not.
                  treasury.getAsLong(),
                  id -> seed.seed().expiresAfter().getOrDefault(id, epoch - 1 + 1_000_000L),
                  seedProposedIn,
                  Math.min(
                      seedActivity, dRepActivityOf(snapshotQueryState.protocolParametersCbor()))),
          candidate -> {
            /* the served pparams are authoritative on a snapshot boot */
          },
          "snapshot",
          committee::adopt);
    }
    if (genesisPParams.get() == null || basePoint == null) {
      return null; // no genesis seed, or no point to date the boot from
    }
    ConwayGenesis conway = conwayGenesis.orElseThrow(); // implied by a non-null genesisPParams
    LiveCommittee committee =
        new LiveCommittee(
            conway.committeeMembers(),
            conway.committeeThreshold(),
            !conway.committeeMembers().isEmpty());
    return new RatifySeed(
        govEpochs,
        govEpochs.epochOf(basePoint.slot()),
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation.ROOT,
        genesisPParams::get,
        epoch ->
            recurringRatifyInputs(
                committee,
                gov,
                conway.committeeMinSize(),
                epoch,
                treasury.getAsLong(),
                // The same "cannot expire" default as the snapshot arm for an id without meta: a
                // proposal whose expiry we do not know must not be swept as expired.
                id -> epoch - 1 + 1_000_000L,
                Map.of(), // every proposal is folded from genesis, so its meta carries proposedIn
                Math.min(conway.dRepActivity(), dRepActivityOf(genesisPParams.get()))),
        genesisPParams::set,
        "conway-genesis",
        committee::adopt);
  }

  /** {@code dRepActivity} (pparams idx 29) of a served Conway array, or 0 if unreadable. */
  private static long dRepActivityOf(byte[] pparams) {
    try {
      return pparams == null
          ? 0L
          : com.zw3rk.bean.ledger.conway.PParamsScalars.decode(pparams)
              .scalars()
              .get("dRepActivity");
    } catch (RuntimeException unreadable) {
      return 0L; // proves no Yes: the tally only gets harder
    }
  }

  /**
   * L-RATFRZ — the constitutional committee as the monitor's own enacted chain has evolved it. The
   * seed (snapshot {@code ConwayGovState} or conway-genesis) describes the committee at the boot;
   * an enacted {@code UpdateCommittee} or {@code NoConfidence} replaces it (upstream {@code
   * Conway/Rules/Enact.hs:104-134}), and before this the recurring monitor kept tallying against
   * the boot committee for ever. Like the monitor's enacted {@code relation}, it is monitor-local:
   * it is not rolled back by a reorg and restarts from the seed.
   */
  static final class LiveCommittee {
    private Map<Credential, Long> members;
    private com.zw3rk.bean.ledger.conway.Ratio quorum;
    private boolean present;

    LiveCommittee(
        Map<Credential, Long> members,
        com.zw3rk.bean.ledger.conway.Ratio quorum,
        boolean present) {
      this.members = Map.copyOf(members);
      this.quorum = quorum;
      this.present = present;
    }

    /** Apply the committee half of an outcome's enacted actions, read from {@code gov}. */
    synchronized void adopt(GovState gov, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome o) {
      for (com.zw3rk.bean.ledger.conway.Governance.GovActionId id : o.enactedIds()) {
        var action = gov.proposal(id).map(p -> p.action()).orElse(null);
        if (action
            instanceof com.zw3rk.bean.ledger.conway.Governance.GovAction.NoConfidence) {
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

    synchronized com.zw3rk.bean.ledger.conway.Ratio quorum() {
      return quorum;
    }

    synchronized boolean present() {
      return present;
    }
  }

  /**
   * The recurring monitor's best-effort RATIFY inputs, one shape for both seeds (L-RATFRZ). The
   * three distribution fields are placeholders: {@code RatifyMonitor} replaces them with the live
   * ones via {@code LiveRatifyInputs.assemble}, which reads only {@code dRepExpired}, {@code
   * committee}, {@code expiresAfter}, {@code treasury} and {@code dRepYesProof} back out of this
   * base. {@code enteringEpoch - 1} is upstream's {@code reCurrentEpoch}.
   *
   * <p><b>The electorate is live, like the distribution it is tallied against.</b> The DRep stake
   * distribution is computed from the live delegations and registrations; the electorate used to
   * be the snapshot's frozen {@code psDRepState}, which called every DRep registered after the
   * snapshot expired (dropping its Yes AND its No) and never saw a DRep renew. The committee used
   * the snapshot's frozen hot keys and the boot membership. Now:
   *
   * <ul>
   *   <li><b>committee</b> — the membership as the monitor's enacted chain has evolved it ({@link
   *       LiveCommittee}), each member's hot key from the live fold ({@code
   *       GovernanceTracker.committeeHotAuthorizations}, seeded from the snapshot VState), term
   *       checked against {@code reCurrentEpoch};
   *   <li><b>DRep expiry</b> — nothing on the live path tracks {@code drepExpiry} exactly (it moves
   *       with every vote, {@code update_drep} and dormant epoch), so no registered DRep is called
   *       expired, and instead each <em>Yes</em> must be PROVEN to come from an unexpired DRep:
   *       upstream's RATIFY reads the stored {@code drepExpiry}, which a DRep's vote sets to {@code
   *       voteEpoch + dRepActivity} (the dormant counter is 0 while any proposal is active, because
   *       submitting one resets it and an active one stops it growing). A vote is cast no earlier
   *       than the action's {@code gasProposedIn}, and the expiry only grows afterwards, so a Yes
   *       is provably live when {@code reCurrentEpoch <= proposedIn + dRepActivity}. A Yes that is
   *       not provable is ignored; a No or a non-vote from a DRep that is really expired stays in
   *       the total. Both errors only LOWER the ratio: this tally may under-ratify, it cannot
   *       over-ratify. {@code dRepActivity} is the smaller of the seed's and the current value, so
   *       a later increase cannot widen the proof.
   * </ul>
   */
  static com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs
      recurringRatifyInputs(
          LiveCommittee committee,
          GovernanceTracker governanceTracker,
          long committeeMinSize,
          long enteringEpoch,
          long treasury,
          java.util.function.ToLongFunction<
                  com.zw3rk.bean.ledger.conway.Governance.GovActionId>
              seedExpiry,
          Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> seedProposedIn,
          long dRepActivity) {
    long ratifyEpoch = enteringEpoch - 1;
    java.util.Map<Credential, Optional<Credential>> hot =
        governanceTracker.committeeHotAuthorizations();
    Map<Credential, Long> members = committee.members();
    List<com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember> seats =
        new java.util.ArrayList<>(members.size());
    long active = 0;
    for (Map.Entry<Credential, Long> e : members.entrySet()) {
      Optional<Credential> hotKey = hot.getOrDefault(e.getKey(), Optional.empty());
      boolean counts = ratifyEpoch <= e.getValue() && hotKey.isPresent();
      if (counts) {
        active++;
      }
      seats.add(
          new com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember(
              hotKey, counts));
    }
    boolean elected = committee.present();
    com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState committeeState =
        new com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState(
            seats, committee.quorum(), elected, elected && active >= committeeMinSize);
    GovState live = governanceTracker.govState();
    return new com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs(
        new com.zw3rk.bean.ledger.conway.DRepStakeDistribution(Map.of()),
        cred -> false, // see the javadoc: expiry is handled by the Yes proof, conservatively
        List.of(),
        0L,
        committeeState,
        id ->
            live.proposalMeta(id)
                .map(GovState.ProposalMeta::expiresAfter)
                .orElseGet(() -> seedExpiry.applyAsLong(id)),
        treasury,
        (dRep, action) -> {
          Long proposedIn =
              live.proposalMeta(action)
                  .map(GovState.ProposalMeta::proposedIn)
                  .orElse(seedProposedIn.get(action));
          return proposedIn != null
              && dRepActivity > 0
              && ratifyEpoch <= proposedIn + dRepActivity;
        });
  }

  /**
   * Bind the live ledger + governance state into the N2C query states: the serialized
   * LedgerReadGate over the staking tracker (network id + MAX_LOVELACE_SUPPLY set BEFORE the bind),
   * then the vote-delegation (tag 28) and snapshot-proposals (tag 31) binds from the
   * GovernanceTracker. Extracted verbatim from the boot sequence (GOD-2); behaviour-identical —
   * statement order preserved.
   */
  private static void bindLiveLedgerIntoQueries(
      SnapshotNodeQueryState snapshotQueryState,
      ChainNodeQueryState chainQueryState,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker,
      int networkId,
      byte[] snapshotStateBytes) {
    // Wire the live staking ledger into the N2C query state so GetStakePools /
    // Delegations+Rewards
    // / StakeDelegDeposits (`query stake-pools`, `query stake-address-info`, the `transaction
    // build` deposit-sizing path) read the real pool/delegation/reward state.
    //
    // Bind the SERIALIZED gate, not a bare supplier. `ledgerState()` synchronizes only the
    // reference fetch, so a bare supplier left the whole projection running unlocked against a
    // LedgerState and StakeSnapshots that both document themselves as not thread-safe: a query
    // straddling a fold could return a torn mark/set/go triple as authoritative stake, throw
    // ConcurrentModificationException mid-scan, or report a registered credential as
    // unregistered during a map resize. LedgerReadGate.over runs each projection inside one hold
    // of the monitor the fold holds (every LedgerStateTracker mutator is a synchronized instance
    // method, so the tracker instance IS that monitor, and the hold is re-entrant with
    // ledgerState()). Until the tracker exists (or on a node without one) the queries answer
    // empty.
    //
    // Set the network id and supply BEFORE the bind: both are read by staking projections, and
    // publishing the gate first left a boot-race window in which `query pool-params` could emit a
    // testnet-flagged 0xE0 reward-account header on mainnet.
    if (snapshotQueryState != null && ledgerStateTracker != null) {
      final LedgerStateTracker lstForQueries = ledgerStateTracker;
      // The network id fixes the reward-account header in the GetStakePoolParams/GetPoolState
      // staking replies (0 testnet / 1 mainnet) — same value used for the UTxO bootstrap above.
      snapshotQueryState.setNetworkId(networkId);
      // maxLovelaceSupply is the basis of the GetStakeDistribution2 circulation denominator
      // (maxLovelaceSupply − reserves); 45e15 across Cardano networks.
      snapshotQueryState.setMaxLovelaceSupply(MAX_LOVELACE_SUPPLY);
      snapshotQueryState.bindLedgerState(
          LedgerReadGate.over(lstForQueries, lstForQueries::ledgerState));
    } else if (chainQueryState != null && ledgerStateTracker != null) {
      // P1-a: the snapshot-less (from-genesis / magic-164) path. The SAME tracker folds
      // the reward / delegation / pool state here too (FullNodeMain.buildLedgerStateTracker seeds
      // it from shelley-genesis and ticks each boundary), but ChainNodeQueryState was never wired
      // to read it — so `query stake-address-info` (tag 10) read unregistered/0 on magic-164 even
      // though the tracker held the true balance. Bind the same synchronized read handle the
      // snapshot path uses, enabling tags 10/16/17. (Deposit/distribution/pool-state queries need
      // served pparams/maxLovelaceSupply not available snapshot-less, so they stay empty here.)
      final LedgerStateTracker lstForQueries = ledgerStateTracker;
      chainQueryState.setNetworkId(networkId);
      chainQueryState.bindLedgerState(
          LedgerReadGate.over(lstForQueries, lstForQueries::ledgerState));
    }
    // Wire the live vote-delegation state (the GovernanceTracker's VoteDelegationState) into
    // GetFilteredVoteDelegatees (28) — the 3rd query `cardano-cli query stake-address-info`
    // fires.
    // The tracker already folds every Conway vote-delegation cert (staker → DRep); this exposes
    // that map on the query path. Until now tag 28 always answered empty.
    if (snapshotQueryState != null && governanceTracker != null) {
      final GovernanceTracker gtForQueries = governanceTracker;
      snapshotQueryState.bindVoteDelegation(gtForQueries::delegationState);
      // Wire GetProposals (31), the 4th query `query stake-address-info` fires (gov-deposit
      // column). Serve the snapshot's verbatim GovActionState CBOR (byte-exact, incl. the
      // gasProposedIn/gasExpiresAfter fields), filtered to the proposals still live-tabled by the
      // followed chain, THEN append proposals tabled by followed blocks AFTER the snapshot —
      // re-serialised byte-exactly from the meta the live fold now records (gasProposedIn /
      // gasExpiresAfter + the verbatim procedure; residual 2 closed). Best-effort: a decode
      // hiccup
      // leaves tag 31 answering the snapshot subset, never stalls the node.
      if (snapshotStateBytes != null) {
        try {
          java.util.Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, byte[]>
              snapshotProposals =
                  SnapshotGovStateLoader.loadProposalGovActionStatesRaw(
                      SnapshotLoader.rawConwayGovState(snapshotStateBytes));
          snapshotQueryState.bindProposals(
              snapshotProposals,
              () -> gtForQueries.govState().tabledProposals().keySet(),
              gtForQueries::govState); // also serve post-snapshot proposals byte-exact (residual 2)
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "snapshot proposals unavailable (GetProposals serves empty): " + e);
        }
      }
    }
  }

  /**
   * sigma-8b / K-ENACTSEED: resolve the CONWAY genesis (conway-genesis.json beside the shelley
   * genesis, the musashi/upstream-testnet convention) and parse it. sigma-8b needed only {@code
   * govActionLifetime} from it (proposal-deposit TRACKING); K-ENACTSEED needs the rest — committee,
   * voting thresholds, governance scalars — because on a snapshot-less boot this file is the entire
   * governance seed, and without it RATIFY cannot run and an enacted action's deposit is never
   * returned.
   *
   * <p>Absent, unreadable, unparsable, or a null shelley genesis path all yield {@link
   * Optional#empty()}: the lifetime stays unseeded and no monitor is armed, which is the prior
   * behaviour. Unparsable is logged, never thrown — a corrupt sibling must not stop the node
   * following.
   */
  private static Optional<ConwayGenesis> loadConwayGenesis(Path shelleyGenesisFile) {
    try {
      Optional<ConwayGenesis> parsed = ConwayGenesis.readSibling(shelleyGenesisFile);
      parsed.ifPresent(
          conway ->
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "🏛️  conway-genesis: govActionLifetime=%s seeded from %s (proposal-deposit"
                          + " tracking armed from genesis); %d committee member(s), voting"
                          + " thresholds %s",
                      conway
                          .govActionLifetimeIfPresent()
                          .stream()
                          .mapToObj(Long::toString)
                          .findFirst()
                          .orElse("absent"),
                      shelleyGenesisFile.resolveSibling(ConwayGenesis.FILE_NAME),
                      conway.committeeMembers().size(),
                      conway.ratifyCapable() ? "present" : "ABSENT (no RATIFY seed)")));
      return parsed;
    } catch (IOException | RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🏛️  conway-genesis unparsable (" + e + ") — proposal-deposit tracking stays off");
      return Optional.empty();
    }
  }

  /** The snapshot-path validators: phase-1/2 block validation + the Praos header monitor. */
  private record Validators(BlockValidator blockValidator, HeaderMonitor headerMonitor) {}

  /**
   * Arm full validation from a loaded snapshot: upgrade the mempool to full Conway phase-1 over the
   * live UTxO view, build the BlockValidator (phase-2 enforce follows the posture), seed
   * validity-interval admission (snapshot slot + wall-clock slot where the network has a known
   * system start), and construct the Praos HeaderMonitor (fatal under enforce if it cannot be
   * built; absent — with a loud banner — on networks without a known system start). Extracted
   * verbatim from the boot sequence (GOD-2); behaviour-identical. Verified by
   * FullNodeSnapshotBootHarnessTest (non-null under enforce) and FullNodeBootHarnessTest (the
   * from-genesis path never calls this).
   */
  private static Validators buildSnapshotValidators(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      Mempool mempool,
      int networkId,
      String network,
      boolean enforceValidation,
      boolean enforceBootstrapWitnesses,
      LedgerPoint basePoint,
      NetworkTarget target,
      PraosParams praos) {
    HeaderMonitor headerMonitor = null;
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(snapshotStateBytes);
    // Wire the network SlotTime so the mempool's phase-2 builds validRange in POSIX (the ledger's
    // unit), not raw slots — else a time-locked tx falsely fails phase-2 and is wrongly rejected.
    mempool.setFullValidation(
        snapshotUtxo.liveView(), pparams, networkId, SlotTime.forNetwork(network));
    // BEAN-AR2-26: and the snapshot's enacted protocol major (served pparams index 12).
    try {
      seedMempoolProtocolMajor(
          mempool,
          Math.toIntExact(
              Enact.protocolVersionOf(SnapshotLoader.rawProtocolParams(snapshotStateBytes))
                  .major()));
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot protocol version unreadable; the mempool costs phase-2 at the compiled-in"
              + " default until an enactment reaches it: "
              + unreadable);
    }
    BlockValidator blockValidator =
        new BlockValidator(snapshotUtxo.liveView(), pparams, networkId, enforceValidation);
    blockValidator.setBootstrapWitnessEnforce(enforceBootstrapWitnesses);
    // Phase-2: convert validity-interval slots → POSIX time in the ScriptContext (the ledger's
    // unit) so time-checking validators agree with the network.
    blockValidator.setSlotTime(SlotTime.forNetwork(network));
    // L-PRET: the POOL rule bounds a pool_retirement certificate's epoch against the CURRENT epoch
    // (cepoch < e <= cepoch + eMax), the one piece of chain context neither rule sequence already
    // had. Both the follow path and admission resolve it from the slot they already judge at. An
    // unnamed network leaves both inert — the bound must accept when its context is unknown, never
    // reject (#156).
    try {
      EpochSchedule retirementEpochs = EpochSchedule.forNetwork(network);
      blockValidator.setEpochOfSlot(retirementEpochs::epochOf);
      mempool.setEpochOfSlot(retirementEpochs::epochOf);
    } catch (IllegalArgumentException unknownNetwork) {
      LOG.log(
          System.Logger.Level.INFO,
          "pool-retirement epoch bound: no epoch schedule for network '"
              + network
              + "' — the POOL eMax bound stays off");
    }
    // HE-C6 flip (2026-06-27): phase-2 block-path enforce now FOLLOWS the enforce posture by
    // default (alongside header + phase-1). HE-C5 is discharged — per-epoch deployed cost models
    // (EpochCostModelTable) + enacted PV (EnactedProtocolVersion) made the from-genesis is_valid
    // aggregate a TRUE oracle, byte-exact across all eras (safeDirection=0/dangerous=0 over 5.7M
    // redeemers). Override this layer alone with -Dcardano.bean.phase2.enforce=true|false; the
    // mempool enforces phase-2 independently (admission cannot fork).
    blockValidator.setPhase2Enforce(
        EnforcementPosture.resolvePhase2Enforce(
            enforceValidation, System.getProperty("cardano.bean.phase2.enforce")));
    LOG.log(
        System.Logger.Level.WARNING,
        enforceValidation
            ? "⚠ phase-1 block validation: ENFORCE mode — bean will REJECT blocks failing"
                + " phase-1 (only safe after a divergence-clean soak)"
            : "phase-1 block validation: monitor mode (logs divergences, never rejects)");
    if (basePoint != null) {
      mempool.setCurrentSlot(basePoint.slot()); // seed validity-interval admission at the snapshot
    }
    // TX-4: judge validity intervals against the wall-clock slot (as cardano-node's mempool
    // does),
    // not just the chain tip — a lagging follower must still reject txs already expired in real
    // time and admit ones whose start slot has passed. networkSystemStart yields a 1s SlotClock
    // reporting the absolute slot for Preview (Shelley-from-genesis) and Preprod (its 86,400-slot
    // Byron prefix folded into the anchor); mainnet's 208 Byron epochs are too large to fold, so
    // there we leave the tip-slot fallback (setWallClockSlot not called).
    Optional<Instant> systemStart = networkSystemStart(target.magic());
    if (systemStart.isPresent()) {
      SlotClock slotClock = new SlotClock(systemStart.get(), Duration.ofSeconds(1));
      mempool.setWallClockSlot(() -> slotClock.currentSlot(Clock.systemUTC()));
    }
    // CONS-1 (first increment): Praos header validation in MONITOR mode — validate each followed
    // header's operational cert, KES signature, VRF certificate and (where the issuer's stake is
    // known) the leader-stake threshold, logging any divergence without ever rejecting. The
    // monitor maintains the snapshot's PraosState nonce, evolving it per header and across epoch
    // boundaries, so validation extends past the snapshot epoch (the leadership threshold is
    // deferred there until the per-epoch stake distribution is maintained — see HeaderMonitor).
    // Gated to Preview/Preprod (where f = 1/20 and the linear epoch schedule hold). Defensive:
    // any
    // decode failure disables the monitor, never the node.
    if (systemStart.isPresent()) {
      try {
        headerMonitor =
            new HeaderMonitor(
                SnapshotLoader.loadNonces(snapshotStateBytes),
                SnapshotLoader.loadEpoch(snapshotStateBytes),
                EpochSchedule.forNetwork(network),
                SnapshotLoader.loadPoolDistr(snapshotStateBytes),
                SnapshotLoader.loadOcertCounters(snapshotStateBytes),
                // K-FPARAM / C-KESGEN: the genesis f, ⌈4k/f⌉ and KES bounds — the same instance
                // the forge and the multi-peer validators use.
                praos.activeSlotCoeff(),
                praos.randomnessStabilisationWindow(),
                praos.slotsPerKesPeriod(),
                praos.maxKesEvolutions());
        // HE-A1: in enforce mode the single-peer follow halts on a header bean rejects (a failed
        // Praos verify or an opcert-counter violation), rather than only logging the divergence.
        headerMonitor.setEnforce(enforceValidation);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🔎 Praos header monitor armed for epoch %d (%s)",
                SnapshotLoader.loadEpoch(snapshotStateBytes),
                enforceValidation ? "enforce — rejects diverging headers" : "monitor"));
      } catch (RuntimeException e) {
        // A-HIGH-14: under the enforce posture a monitor that cannot be built is FATAL.
        // Swallowing it to null left the node with no header validation, no tip-divergence forge
        // gate, and no follow-η source (resolveFollowEpochNonce(null, …) ⇒ the producer
        // self-maintains η from the snapshot seed, so every block it forges carries a wrong η and
        // is rejected) — all while the banner read "enforce (halts)". Monitor mode may still
        // degrade, but the banner then says so.
        EnforcementPosture.requireWiredUnderEnforce(
            enforceValidation, "Praos header validation (HeaderMonitor)", false, e);
        LOG.log(
            System.Logger.Level.WARNING,
            "Praos header monitor disabled (MONITOR mode — the follow path will NOT validate"
                + " headers): "
                + e);
      }
    } else {
      // No wall-clock system start for this network magic ⇒ no HeaderMonitor at all. Not fatal
      // (the devnet/Leios magics legitimately run without one), but it must never be silent: the
      // banner reports the layer UNWIRED, and this line names it at the point of the decision.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ no Praos header monitor for network magic %d (no known system start) — the follow"
                  + " path does NOT validate headers on this network",
              target.magic()));
    }
    return new Validators(blockValidator, headerMonitor);
  }

  /**
   * Wire the live ledger-state tracker into the mempool and (if present) the block validator: the
   * σ-dependent readiness gate and the #204 reward/registration + cert state that the withdrawal
   * drain rule checks. A null tracker is reported loudly (withdrawal-bearing txs are then refused
   * at admission). Extracted verbatim from the boot sequence (GOD-2); behaviour-identical. Inputs
   * are distinct types, so the extraction introduces no argument transposition.
   */
  private static void wireLedgerStateIntoMempool(
      LedgerStateTracker ledgerStateTracker, Mempool mempool, BlockValidator blockValidator) {
    if (ledgerStateTracker != null) {
      mempool.setSigmaDependentStateReady(ledgerStateTracker::sigmaDependentStateReady);
    }

    // #204: publish the live reward/registration state to everything that decides withdrawals.
    // The tracker — not the raw LedgerState — is the production boundary: LedgerState is
    // explicitly unsynchronized and confinement is the caller's job, while the mempool is driven
    // by many protocol threads; the tracker resolves a whole batch under its own monitor.
    //
    // This wiring is what keeps the drain rule's fail-closed posture from costing liveness: the
    // validator refuses any withdrawal-bearing transaction it cannot check, so an unwired node
    // would reject legitimate reward withdrawals at admission (and flag them on followed blocks).
    // A null tracker is therefore reported loudly rather than passed over in silence.
    if (ledgerStateTracker != null) {
      mempool.setRewardAccounts(ledgerStateTracker);
      mempool.setCertStateSource(ledgerStateTracker::certStateForValidation);
      mempool.requireCertState();
      // ISVALID-GAPS item 1: the treasury-value rule. Enforced at admission, monitored on blocks.
      mempool.setTreasury(ledgerStateTracker::treasuryInEpoch);
      if (blockValidator != null) {
        blockValidator.setTreasury(ledgerStateTracker::treasuryInEpoch);
        blockValidator.setRewardAccounts(ledgerStateTracker);
        blockValidator.setValidationCertStateSource(ledgerStateTracker::certStateForValidation);
        blockValidator.requireValidationCertState();
      }
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ no live ledger-state tracker: the withdrawal drain rule (#204) cannot be checked, so"
              + " withdrawal-bearing transactions will be REFUSED at mempool admission and"
              + " reported as divergences on followed blocks");
    }
  }

  /**
   * Resolve the snapshot verification policy (GOD-2 extraction). Split from {@link
   * #loadVerifiedSnapshot} so the boot can also name the policy on the posture banner
   * (F-SNAPWARN).
   */
  private static MithrilSnapshotVerification.VerificationPolicy snapshotVerificationPolicy(
      boolean producerMode,
      NetworkTarget target,
      boolean insecureSnapshot,
      boolean enforcePinnedSnapshotRoots) {
    return NodeBootstrap.snapshotVerificationPolicy(
        producerMode,
        target.magic(),
        insecureSnapshot,
        NodeConfig.isEnvTrue(System.getenv("BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT")),
        enforcePinnedSnapshotRoots);
  }

  /** Load the snapshot bundle under the resolved verification policy (GOD-2 extraction). */
  private static SnapshotBundleLoader.Bundle loadVerifiedSnapshot(
      MithrilSnapshotVerification.VerificationPolicy snapshotVerificationPolicy,
      NetworkTarget target,
      boolean enforcePinnedSnapshotRoots,
      Path snapshotState,
      Path ancillaryVkey)
      throws Exception {
    return NodeBootstrap.loadSnapshotBundle(
        snapshotState,
        ancillaryVkey,
        snapshotVerificationPolicy,
        NodeBootstrap.pinnedSnapshotNetwork(target.magic(), enforcePinnedSnapshotRoots));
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
    // Arm the VRF and Leios BLS seams from the composition root (ADR-0008), the way Ed25519 and
    // Blake2b are armed. Best-effort on purpose: the facades would otherwise discover the same
    // backends on first use, so this only makes the choice explicit and moves any load failure to
    // startup instead of the first header. Neither has a pure-JVM fallback, so a failure here is
    // logged and then surfaces as an actionable error at the first VRF/BLS operation.
    NativeCrypto.installLibsodiumVrf();
    NativeCrypto.installLibsodiumBls();
  }

  /**
   * Assemble + configure the node's mempool: size it (Leios ≈24 MiB vs the 4 MiB default, with the
   * {@code -Dcardano.bean.mempool.{bytes,txcount}} overrides), enforce bootstrap witnesses, cap tx
   * count, track the Dijkstra tip for 4→3-element admission normalization (#120), and apply the
   * admission mode (LENIENT surfaces rejects to the log observer). Extracted verbatim from the boot
   * sequence (GOD-2 decomposition); behaviour-identical. Verified by FullNodeBootHarnessTest.
   */
  private static Mempool assembleMempool(
      NodeConfig cfg,
      boolean enforceBootstrapWitnesses,
      AdmissionMode admissionMode,
      ChainDb chainDb,
      LeiosParams leiosParams) {
    // M9.2 P3 (§7): on a Leios net size the mempool so a producer can hold a Ranking Block's AND
    // its Endorser Block's txs in flight (CIP-0164 §9). w38: that size comes from the PROTOCOL
    // PARAMETERS, because the endorser block limits are governed -- see leiosMempoolBytes.
    // Off-Leios keeps the 4 MiB cardano-node default, unchanged. maxBytes is fixed at construction,
    // so this one selection governs the budget through the later setFullValidation upgrade too.
    long mempoolBytes =
        cfg.leiosWire() != NodeConfig.LeiosWire.NONE
            ? leiosMempoolBytes(leiosParams)
            : DEFAULT_MEMPOOL_BYTES;
    // Ops/stress-test override — default is the pinned value above. Set
    // -Dcardano.bean.mempool.bytes=<bytes> to raise the mempool byte budget for load testing;
    // unset keeps the parameter-derived leios size / the 4 MiB off-Leios default.
    mempoolBytes = FullNodeMain.overriddenMempoolBytes(mempoolBytes);
    Mempool mempool = Mempool.witnessesValid(mempoolBytes);
    mempool.setBootstrapWitnessEnforce(enforceBootstrapWitnesses);
    // Fix 2 (tx-count shed-cap, ops/stress-test knob) — disabled (0, unbounded by count) unless an
    // operator sets -Dcardano.bean.mempool.txcount=<N>; a zero-behaviour-change default.
    mempool.setMaxTxCount(FullNodeMain.overriddenMempoolTxCount());
    // Age backstop (ops knob) — disabled (0, never age out) unless an operator sets
    // -Dcardano.bean.mempool.maxAgeSlots=<N>. The tx-count cap above sheds only NON-local txs, so
    // an all-local pool at the cap has no victim and rejects EVERYTHING, relayed txs included,
    // with no way back (measured wedged at kept=10000 dropped=0 on magic-164, 2026-08-29). This
    // gives such a pool a way to drain without a restart; a zero-behaviour-change default.
    mempool.setMaxAgeSlots(FullNodeMain.overriddenMempoolMaxAgeSlots());
    // D2 coherence: the INBOUND ingest cap and the mempool's own tx-count cap are separate knobs,
    // and if the ingest cap is the lower of the two then every transaction admitted above it must
    // be local by construction — relayed ingest has already stopped. That is how the 2026-08-29
    // wedge was built: ingest.cap 4096 (default) under txcount 10000 (set), so the pool filled the
    // top 6000 entries with local-origin txs, which the shed policy will never evict. Neither knob
    // is wrong alone; the combination is. Say so at startup rather than leaving it to be found in
    // a flood.
    long txCountCap = FullNodeMain.overriddenMempoolTxCount();
    int ingestCap = com.zw3rk.bean.node.relay.MempoolTxConsumer.configuredCap();
    if (txCountCap > 0 && ingestCap > 0 && ingestCap < txCountCap) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️  mempool cap mismatch: relayed ingest stops at %d (-Dcardano.bean.mempool.ingest"
                  + ".cap) but the pool holds up to %d (-D%s). Every tx above %d can only be"
                  + " LOCAL-origin, and local txs are never shed to make room — an all-local pool"
                  + " at the cap rejects everything, relayed traffic included. Raise the ingest cap"
                  + " to at least the tx-count cap, or lower the tx-count cap.",
              ingestCap, txCountCap, MEMPOOL_TXCOUNT_PROP, ingestCap));
    }
    // I7 coherence (the 2026-08-29 live trap): the I6 at-cap shed armed, but the INBOUND ingest
    // gate still in front of it — at the cap every fresh relayed tx is binned BEFORE decode, so
    // the policy armed precisely to keep a full pool churning never sees one, and sustained
    // relayed ingest collapses to the pool's drain rate (measured ~30/s against ~300/s offered,
    // 65,536+ silent pre-decode drops). Neither knob is wrong alone; the combination starves the
    // shed. Say so at startup rather than leaving it to be found in a flood.
    if (mempool.atCapShedOldestArmed()
        && ingestCap > 0
        && (txCountCap <= 0 || ingestCap <= txCountCap)
        && !com.zw3rk.bean.node.relay.MempoolTxConsumer.configuredShedThrough()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️  -Dcardano.bean.mempool.atCapShedOldest is armed, but the relayed-ingest gate"
                  + " (-Dcardano.bean.mempool.ingest.cap=%d) will bin fresh relayed txs before the"
                  + " shed can run once the pool reaches it. Arm"
                  + " -Dcardano.bean.mempool.ingest.shedThrough so the mempool's at-cap shed"
                  + " governs the cap (fresh relayed txs displace the oldest), or raise the ingest"
                  + " cap above the tx-count cap.",
              ingestCap));
    }
    // #120 (indexer): on a chain past the Conway→Dijkstra fork, normalize a submitted Conway
    // 4-element tx to the native Dijkstra 3-element shape at admission, so N2N diffusion, the N2C
    // tx-monitor and the forge all serve/embed the shape the network accepts. Track the live tip
    // era exactly like the N2N diffusion era arm and the N2C served-era supplier below.
    // A-ERA-FORGE: an unknown tip era reads as "not Dijkstra", which is harmless: it only decides
    // whether a submitted tx is reshaped, and the mempool still validates the result.
    mempool.setDijkstraTip(
        () ->
            chainDb
                .tip()
                .flatMap(b -> BlockHeader.decode(b.header()).era())
                .map(era -> era == Era.DIJKSTRA)
                .orElse(false));
    // Admission policy (orthogonal to relaxed/full validation): STRICT drops invalid txs; LENIENT
    // also surfaces them to a passive observer instead of dropping silently. Set before the follow
    // loop wires the N2C/N2N ingress; preserved across setFullValidation.
    mempool.setAdmissionMode(admissionMode);
    if (admissionMode == AdmissionMode.LENIENT) {
      mempool.observe(rejectedTxLogObserver());
      LOG.log(
          System.Logger.Level.WARNING,
          "ℹ️  mempool admission mode = LENIENT (observing): invalid txs are logged, not dropped; "
              + "still never admitted to the forge/diffuse set");
    }
    return mempool;
  }

  /**
   * Fail-closed integrity gate for the persisted last-k volatile suffix. The sidecar is local but
   * unauthenticated by consensus: bind every claimed store field to the decoded header, its exact
   * parent, and the body commitment before ChainDb publishes any recovered record.
   */
  static boolean validateRecoveredVolatileBlock(
      ImmutableDb.StoredBlock block, byte[] expectedParentHash) {
    try {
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
    } catch (RuntimeException invalid) {
      return false;
    }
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
   * whose {@code block_body_hash} check is what actually covers the <em>body</em> —
   * {@code blake2b-256(header)} alone would not.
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
  static boolean verifySettledBlockContent(ImmutableDb.StoredBlock block) {
    try {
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
    } catch (RuntimeException corrupt) {
      return false;
    }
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
    return new ChainDb(
        new ImmutableDb(
            dbDir.resolve("immutable"),
            HistoryRetention.sealPolicy(immutableChunk, target),
            FullNodeMain::verifySettledBlockContent),
        securityParamK,
        dbDir.resolve("volatile-fragment"),
        FullNodeMain::validateRecoveredVolatileBlock,
        bootstrapParent,
        enforceExactChainExtensions);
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
   * a new crash for it.
   */
  static EpochSchedule followEpochSchedule(
      boolean fromGenesisSeedPresent, Optional<ShelleyGenesis> shelleyGenesis, String network) {
    if (!(fromGenesisSeedPresent && shelleyGenesis.isPresent())) {
      return EpochSchedule.forNetwork(network);
    }
    requireNoByronPrefixForFromGenesis(network);
    return EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength());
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
   * Experimental multi-peer follow ({@code --peers}): run bean's own Praos fork choice across N
   * peers' candidate chains via {@link MultiPeerFollower}, each peer's headers enforce-validated by
   * its own {@link PeerHeaderValidator} seeded from the snapshot. Requires a snapshot (the
   * validators need its nonce/pool/opcert seed). Off the default path — gated on the fork-choice
   * soak (F3). Stage 1: every peer connection now also diffuses (serves our chain + push/pull the
   * shared mempool over the same mux via {@code N2nDuplex}).
   */
  private static void followMultiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      ChainDb chainDb,
      Path dbDir,
      BlockSink followSink,
      // RCA option 3 (utxo-reorg-view-corruption): the deep-re-anchor UTxO self-heal hook, wired to
      // the trusted deep-re-anchor executor so a rollback below the settled overlay's flushed
      // frontier re-derives the live UTxO from local storage. Null off the off-heap LSM path.
      ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard,
      PoolDistributionSource liveDistribution,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      Mempool mempool,
      LiveEpochNonce liveEpochNonce,
      TipEvents tipEvents,
      java.util.function.BooleanSupplier running,
      java.util.function.Supplier<List<String>> dynamicPeers,
      java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      // #170: the shared per-peer RttTracker (built in main so the DiffusionTracker reads the same
      // instance the follower records into). Replaces the tracker this method used to construct
      // locally, so the RTT signal is now visible to the forge-pull-detail telemetry too.
      com.zw3rk.bean.network.protocols.keepalive.RttTracker rttTracker,
      NodeConfig.PeerGovernorMode peerGovernorMode,
      List<String> configuredRoots,
      java.util.function.Supplier<java.util.Set<String>> bigLedgerView,
      boolean warmPool,
      int hotTarget,
      int followPipelineDepth,
      NodeConfig.PeerRankMode peerRank,
      // #171 multi-peer producer equal-height self-abandon: on a producing node that cannot diffuse
      // its own forge (no --relay ⇒ the NAT'd leios/magic-164 edge producer), the selection
      // abandons
      // our own equal-height private fork for the network's competing branch instead of applying
      // the
      // strict VRF tiebreak (which would strand the producer on a 100%-orphan fork; see
      // MultiPeerSelection). OFF for a pure follower and for a relayed producer (preview/preprod),
      // whose forges reach the network and must keep the tiebreak they legitimately win.
      boolean abandonOwnForkAtEqualHeight,
      // From-genesis multi-peer seed (magic-164/leios): there is NO Mithril snapshot to load the
      // per-peer validators from, so on a snapshot-less net the seed comes from the producer's own
      // trusted from-genesis nonce fold (#119) + live pool distribution (#117 CertState) instead —
      // the SAME state the producer forges over, so the validators accept exactly the chain it
      // builds on. Non-null only on the snapshot-less producer path; null on the snapshot path.
      FromGenesisEpochNonce fromGenesisSeed,
      Optional<ShelleyGenesis> shelleyGenesis,
      // K-FPARAM / C-KESGEN: the node's one set of Praos constants (the forge's too).
      PraosParams praos,
      // #168 (LX2): the shared network header-format detector, fed each committed switch's
      // canonical
      // tip format so a producer in --leios-header-mode auto auto-switches its forge (null ⇒ off).
      com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector,
      java.util.function.Supplier<LeiosProducerService> leiosProducer,
      // #169 (Lat-1): the shared opportunistic-announce buffer, so the chain we serve to each
      // outbound-duplex peer rolls a forged header forward at forge-time (null ⇒ fast path off).
      PendingHeaderBuffer announceBuffer,
      // The N2C query surface (exactly one non-null — see N2cWiring.QueryDispatch) to bind the real
      // per-issuer op-cert counters into, once this method's SettledNonceCheckpointer exists:
      // closes
      // the GetCBOR(DebugChainDepState) exposure gap so `query kes-period-info` stops reading "No
      // blocks minted so far" for a pool that has, in fact, minted.
      SnapshotNodeQueryState snapshotQueryStateForOcert,
      ChainNodeQueryState chainQueryStateForOcert,
      // A1: the SAME configured BlockValidator the single-peer follow enforces with. Before this,
      // followMultiPeer took no validator at all and the multi-peer branch commit ran with no
      // ledger stage whatsoever. Null keeps the pre-A1 behaviour for callers that have none.
      BlockValidator branchBlockValidator,
      // L-A1: exact-ancestor reconstruction for branches that do not extend our tip (null ⇒ those
      // branches are STATE_UNAVAILABLE).
      AnchoredBranchLedger branchAncestorLedger) {
    // The per-peer validator seed — from the snapshot (the common case) or, on a snapshot-less net
    // (magic-164/leios), from the producer's own from-genesis nonce fold + live distribution.
    final PraosNonces seedNonces;
    final long seedEpoch;
    final Map<String, Long> seedOcert;
    final long leadershipGateEpoch; // the static-stake leadership gate's reference epoch
    final PoolDistribution poolDistr;
    // The per-peer validator's epoch schedule — genesis-derived on a snapshot-less net, per-magic
    // table otherwise. See followEpochSchedule for the full rationale and the live failure it pins;
    // same guard shape as the from-genesis branch below.
    final EpochSchedule epochs =
        followEpochSchedule(fromGenesisSeed != null, shelleyGenesis, network);
    // K-FPARAM: the genesis f, the same instance the forge elects with — no longer a compiled 1/20.
    final Ratio activeSlotCoeff = praos.activeSlotCoeff();
    final long stabilityWindow = praos.randomnessStabilisationWindow();
    final Point seedPoint;
    final long seedBlockNo;
    final SettledNonceCheckpointer nonceCheckpointer; // #78 (snapshot) / P4a (from-genesis) writer

    if (snapshotStateBytes != null) {
      PraosNonces snapNonces = SnapshotLoader.loadNonces(snapshotStateBytes);
      long snapshotEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      Map<String, Long> snapOcert = SnapshotLoader.loadOcertCounters(snapshotStateBytes);
      PoolDistribution snapDistr = SnapshotLoader.loadPoolDistr(snapshotStateBytes);
      // #78: on a resume, prefer a persisted Praos nonce checkpoint at a SETTLED tip over the
      // snapshot seed. Re-deriving η by fast-forwarding the on-disk chain from the snapshot is only
      // correct when the store is contiguous with the snapshot; a stale db (its earliest block
      // above
      // the snapshot — a multi-epoch gap) makes the fast-forward SKIP the gap's blocks and evolve a
      // wrong η that VRF-false-rejects the canonical tip and wedges the follow. Seeding from the
      // checkpoint's actual η removes the re-derivation entirely. Only honour a checkpoint on our
      // chain and not ahead of our tip (a stale checkpoint for a wiped/rolled-back store must not
      // seed a phantom point) — see resumableCheckpoint.
      // FX4: honor --db-dir — the checkpoint lives under this instance's state dir, not
      // db/<network>,
      // so co-located same-network instances don't share (and corrupt) one η checkpoint.
      Path nonceCheckpointFile = PraosNonceCheckpoint.defaultPath(dbDir);
      Optional<PraosNonceCheckpoint> onDiskCk =
          PraosNonceCheckpoint.readForResume(nonceCheckpointFile);
      Optional<PraosNonceCheckpoint> resumeCk =
          onDiskCk.flatMap(c -> resumableCheckpoint(chainDb, c));
      if (onDiskCk.isPresent() && resumeCk.isEmpty()) {
        // A checkpoint FILE exists but was filtered out: log the miss reason so a future
        // filter-miss
        // (which re-arms the #78 re-derivation wedge) is diagnosable rather than silent.
        PraosNonceCheckpoint c = onDiskCk.get();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "↻ #78 resume: nonce checkpoint at slot %d (epoch %d) NOT honoured — tip slot %s,"
                    + " settled slot %s, get()=%b. Falling back to the snapshot seed (a multi-epoch"
                    + " η re-derivation may follow).",
                c.slot(),
                c.epoch(),
                chainDb.tip().map(t -> Long.toString(t.slotNo())).orElse("<empty>"),
                chainDb.settledTip().map(t -> Long.toString(t.slotNo())).orElse("<empty>"),
                chainDb.get(c.hash()).isPresent()));
      }
      seedNonces = resumeCk.map(PraosNonceCheckpoint::nonces).orElse(snapNonces);
      seedEpoch = resumeCk.map(PraosNonceCheckpoint::epoch).orElse(snapshotEpoch);
      seedOcert = resumeCk.map(PraosNonceCheckpoint::opcertCounters).orElse(snapOcert);
      leadershipGateEpoch = snapshotEpoch; // static-stake gate stays keyed to the snapshot epoch
      poolDistr = snapDistr;
      seedPoint = resumeCk.map(c -> Point.at(c.slot(), c.hash())).orElse(snapshotPoint);
      seedBlockNo =
          resumeCk.flatMap(c -> chainDb.get(c.hash())).map(b -> b.blockNo()).orElse(Long.MIN_VALUE);
      if (resumeCk.isPresent()) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "↻ #78 resume: seeding per-peer Praos validators from the nonce checkpoint at slot"
                    + " %d (epoch %d) — no snapshot re-derivation",
                resumeCk.get().slot(), resumeCk.get().epoch()));
      }
      // #78 write side: fold the settled chain forward and rewrite the checkpoint at the settled
      // tip, so the NEXT resume can seed from it. Best-effort background task; a missing checkpoint
      // only costs the fast-resume, never correctness (the resume falls back under the seed-gap
      // guard).
      nonceCheckpointer =
          new SettledNonceCheckpointer(
              seedNonces,
              seedEpoch,
              seedOcert,
              seedPoint != null ? seedPoint.hash() : new byte[0],
              seedBlockNo,
              epochs,
              stabilityWindow,
              nonceCheckpointFile);
    } else if (fromGenesisSeed != null && shelleyGenesis.isPresent()) {
      // From-genesis multi-peer seed. #117's CertState replay backs the live pool distribution;
      // the per-peer validators are seeded from a SETTLED Praos checkpoint built here (P4a below),
      // not from the #119 fold engine's state at the volatile tip.
      ShelleyGenesis sg = shelleyGenesis.get();
      // P4a (lode/plan/leios-fork-recovery.md) — a state-consistent SETTLED CHECKPOINT, not the
      // volatile tip. The seed used to be assembled from three independent reads (η and epoch from
      // the live fold engine, the POINT from chainDb.tip()) with an EMPTY op-cert baseline, and
      // that point is volatile, rollback-able and possibly self-forged. PeerHeaderValidator
      // .fastForwardThrough assumes its state corresponds EXACTLY to its seed point, so the pairing
      // replays already-accounted headers across an epoch boundary; and MultiPeerFollower refuses
      // (and bans, for the process lifetime) every peer whose intersection is below that point —
      // the fork trap that made an ordinary ≤k fork terminal. Fold the SETTLED chain from η₀ into
      // one PraosNonceCheckpoint (point + η + epoch + op-cert counters at that exact point) and
      // seed from it. The settled tip is never rolled back, so ordinary ≤k forks are above it.
      Path nonceCheckpointFile = PraosNonceCheckpoint.defaultPath(dbDir);
      SettledNonceCheckpointer genesisCheckpointer =
          SettledNonceCheckpointer.fromGenesis(
              fromGenesisSeed.genesisNonces(), epochs, stabilityWindow, nonceCheckpointFile);
      genesisCheckpointer.advance(chainDb);
      Optional<PraosNonceCheckpoint> onChainCk =
          PraosNonceCheckpoint.readForResume(nonceCheckpointFile)
              .flatMap(c -> resumableCheckpoint(chainDb, c));
      // A checkpoint is only a seed if its STATE is the state AT its POINT. A file left by an
      // older bundle can pair one point with another point's η/epoch (the P4a outage: "slot
      // 2666222 (epoch 3)" for a slot in epoch 30), and seeding from it rejects every subsequent
      // header. Refuse it here too, not just at the write side.
      Optional<PraosNonceCheckpoint> settledCk =
          onChainCk.filter(c -> checkpointStateMatchesPoint(epochs, c));
      if (onChainCk.isPresent() && settledCk.isEmpty()) {
        PraosNonceCheckpoint c = onChainCk.get();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠️ from-genesis multi-peer: DISCARDING the settled checkpoint at slot %d — it"
                    + " records epoch %d but that slot is in epoch %d, so its state does not"
                    + " correspond to its point (a checkpoint from a bundle that skipped a header"
                    + " era).",
                c.slot(), c.epoch(), epochs.epochOf(c.slot())));
      }
      if (settledCk.isPresent()) {
        PraosNonceCheckpoint c = settledCk.get();
        seedNonces = c.nonces();
        seedEpoch = c.epoch();
        seedOcert = new HashMap<>(c.opcertCounters());
        seedPoint = Point.at(c.slot(), c.hash());
        seedBlockNo = chainDb.get(c.hash()).map(b -> b.blockNo()).orElse(Long.MIN_VALUE);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌐 from-genesis multi-peer: seeding per-peer Praos validators from the SETTLED"
                    + " checkpoint at slot %d (epoch %d, %d op-cert counters) — state and point are"
                    + " one object, so a ≤k fork never lands below the seed (P4a)",
                c.slot(), c.epoch(), c.opcertCounters().size()));
      } else {
        // No settled chain yet (a cold from-genesis boot) or the checkpoint could not be honoured.
        // Fall back to the pre-P4a pairing, loudly: it is the volatile tip, so a below-seed
        // intersection can still refuse a peer until the first blocks settle.
        seedNonces = fromGenesisSeed.praosNonces();
        seedEpoch = fromGenesisSeed.currentEpoch();
        seedOcert = new HashMap<>();
        Optional<ImmutableDb.StoredBlock> tip = chainDb.tip();
        seedPoint = tip.map(t -> Point.at(t.slotNo(), t.hash())).orElse(null);
        seedBlockNo = tip.map(ImmutableDb.StoredBlock::blockNo).orElse(Long.MIN_VALUE);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠️ from-genesis multi-peer: NO settled Praos checkpoint (settled tip %s) — falling"
                    + " back to the volatile-tip seed at epoch %d. A peer intersecting below it is"
                    + " refused until the chain settles (P4a).",
                chainDb.settledTip().map(t -> Long.toString(t.slotNo())).orElse("<none>"),
                seedEpoch));
      }
      leadershipGateEpoch = seedEpoch; // leadership σ tracks the live distribution from this epoch
      poolDistr =
          liveDistribution
              .poolDistributionForEpoch(seedEpoch)
              .orElseGet(() -> new PoolDistribution(List.of(), 0L));
      // Keep the checkpointer live: the periodic task below advances it as the chain settles, so
      // the NEXT boot resumes from a current settled checkpoint rather than re-folding from η₀.
      nonceCheckpointer = genesisCheckpointer;
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌐 from-genesis multi-peer: k=%d, %d pools in the leadership distribution",
              sg.securityParam(), poolDistr.pools().size()));
    } else {
      throw new IllegalStateException(
          "--peers requires either --snapshot (the per-peer header validators are seeded from the"
              + " snapshot) or the from-genesis producer seed (--producer on a snapshot-less net"
              + " with --shelley-genesis)");
    }
    // Close the GetCBOR(DebugChainDepState) exposure gap: nonceCheckpointer's folder already holds
    // the real per-issuer op-cert counters for bean's settled chain (seeded from the snapshot's own
    // PraosState.ocertCounters / the from-genesis η₀, advanced by every settled header since) —
    // bind
    // it into whichever N2C query state is live, so `query kes-period-info` stops reading "No
    // blocks
    // minted so far" for a pool that has, in fact, minted.
    if (snapshotQueryStateForOcert != null) {
      snapshotQueryStateForOcert.bindOcertCounters(nonceCheckpointer::opcertCountersSnapshot);
    } else if (chainQueryStateForOcert != null) {
      chainQueryStateForOcert.bindOcertCounters(nonceCheckpointer::opcertCountersSnapshot);
    }
    java.util.function.Supplier<PeerHeaderValidator> validatorFactory =
        () -> {
          PeerHeaderValidator v =
              PeerHeaderValidator.forSnapshot(
                  seedNonces,
                  seedEpoch,
                  seedOcert,
                  leadershipGateEpoch,
                  poolDistr,
                  epochs,
                  praos); // f, ⌈4k/f⌉, KES bounds and history depth k (KGP-RESIDUE)
          v.setLiveDistribution(liveDistribution); // G1b: leadership σ past the seed epoch
          if (snapshotQueryStateForOcert != null) { // K-OBSOLETE: upstream's ObsoleteNode check
            v.setEnactedProtocolMajor(enactedProtocolMajor(snapshotQueryStateForOcert));
          }
          return v;
        };
    if (nonceCheckpointer != null) {
      Thread.ofVirtual()
          .name("nonce-checkpoint")
          .start(
              () -> {
                while (running.getAsBoolean()) {
                  nonceCheckpointer.advance(chainDb);
                  try {
                    Thread.sleep(15_000);
                  } catch (InterruptedException e) {
                    break;
                  }
                }
                nonceCheckpointer.advance(chainDb); // final flush at shutdown
              });
    }
    // Live churn (--ledger-peers) re-selects the followed set periodically; old peer threads drain
    // while new ones start, so the concurrent count briefly exceeds the steady-state target. Give
    // the registry a churn-cycle of headroom so a freshly-selected peer is never refused at the
    // bound (reaping frees a retired peer's slot, so the steady state stays ~peers.size()).
    int maxPeers = dynamicPeers != null ? peers.size() * 2 : peers.size();
    // Share ONE RttTracker between the factory (which records per-peer KeepAlive RTT on each
    // outbound connection), the SHADOW-stage governor (which reads the smoothed EWMA to rank peer
    // quality), and — since #170 — the DiffusionTracker's per-pull RTT view. It is now passed IN
    // (constructed in main) rather than built here, so all three read the same measurements.
    // Peer-selection-governor rollout (peer-governor-rollout.md): in SHADOW mode the follow loop
    // computes + logs the governor's would-be peer decision each reconcile cycle, reading the
    // shared RTT tracker for the latency signal and treating the configured --peers roots as local
    // roots. OFF (the default) is a complete no-op — zero change to live peer selection.
    final var rttTrackerFinal = rttTracker;
    MultiPeerFollower.RttView rttView =
        peer -> {
          Optional<Duration> s = rttTrackerFinal.smoothed(peer);
          return s.isPresent()
              ? java.util.OptionalDouble.of((double) s.get().toNanos())
              : java.util.OptionalDouble.empty();
        };
    // #77 follow-path fail-open + #183 trusted-peer re-anchor: tell the follower which peers are
    // the
    // operator's trust anchors. A header-validation false-reject served by a seed (or a quorum of
    // distinct peers) fails OPEN — alert + hold, never ban-all-and-wedge (the tonight-outage
    // amplifier; FailOpenDecision) — and a >k deep-fork from a trusted seed RE-ANCHORS onto its
    // authoritative chain instead of banning it and wedging (TrustedPeerReanchorPolicy). The trust
    // anchors are the configured --peers roots AND the single --target relay (both are operator-
    // chosen), keyed by the host:port the multi-peer follow uses.
    java.util.Set<String> trustAnchors = new java.util.LinkedHashSet<>();
    if (configuredRoots != null) {
      trustAnchors.addAll(configuredRoots);
    }
    // The single --target relay bean dials is also an operator-chosen trust anchor (keyed by the
    // host:port the multi-peer follow uses). Inert when it is not in the peer set.
    if (target != null && target.host() != null) {
      trustAnchors.add(target.host() + ":" + target.port());
    }
    // REUSE-4 (2026-07-13 review §REUSE-4): all follow wiring is now supplied ONCE at
    // construction as an immutable MultiPeerConfig instead of nine post-construction setters —
    // each builder call below is the exact former follower.setXxx(...), behaviour-preserving. The
    // nullable feeds (bigLedgerView / tipEvents / leiosHeaderDetector / liveEpochNonce) normalise
    // to
    // their no-op default inside the config, so the former "if (x != null) setX(x)" guards are
    // gone.
    // #23 liveness watch: ONE shared shed switch, handed to BOTH the follow loop (which engages it
    // on a self-inflicted stall — see MultiPeerFollower.livenessTick) and the diffusion factory
    // below (whose per-peer MempoolTxProviders read it and pause serving while it is engaged). It
    // starts released, so it can only ever throttle after the watchdog fires on a sustained stall.
    LivenessShedController livenessShed = new LivenessShedController();
    // Fix 1 (adopt-side stale-own-fork re-anchor; RCA
    // lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §6): the wall-clock slot
    // the follower's fork-lock escape needs to prove bean is far behind (a 1s SlotClock anchored at
    // the net's systemStart — magic-164/leios runs 1s slots from genesis; an unknown start ⇒
    // Long.MIN_VALUE ⇒ the escape never arms). The rollout mode comes from
    // -Dcardano.bean.follow.staleForkReanchor (default OFF), staged monitor→enforce like the
    // forge-side ahead-fork veto.
    java.util.function.LongSupplier followWallClockSlot =
        networkSystemStart(target.magic(), shelleyGenesis)
            .map(
                start -> {
                  SlotClock c = new SlotClock(start, Duration.ofSeconds(1));
                  return (java.util.function.LongSupplier) () -> c.currentSlot(Clock.systemUTC());
                })
            .orElse(() -> Long.MIN_VALUE);
    MultiPeerSelection.StaleForkReanchorMode staleForkReanchorMode =
        MultiPeerSelection.StaleForkReanchorMode.parse(
            System.getProperty("cardano.bean.follow.staleForkReanchor"));
    if (staleForkReanchorMode != MultiPeerSelection.StaleForkReanchorMode.OFF) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🛡 stale-fork-reanchor (adopt-side fork-lock escape): mode=%s — a strictly-higher"
                  + " stale own-fork (far behind wall-clock + sustained drought + a fresher network"
                  + " candidate) %s",
              staleForkReanchorMode.name().toLowerCase(java.util.Locale.ROOT),
              staleForkReanchorMode == MultiPeerSelection.StaleForkReanchorMode.ENFORCE
                  ? "is actively re-anchored onto the fresher network candidate"
                  : "logs a would-re-anchor line (monitor)"));
    }
    MultiPeerConfig followConfig =
        MultiPeerConfig.builder()
            // Peer-selection-governor SHADOW rollout: reads the shared RTT tracker; the configured
            // --peers roots are the governor's protected local roots. OFF (default) is a no-op.
            .peerGovernor(
                peerGovernorMode,
                rttView,
                configuredRoots == null
                    ? java.util.Set.of()
                    : java.util.Set.copyOf(configuredRoots))
            .seedPeers(java.util.Set.copyOf(trustAnchors))
            // #64: warm/hot follow-loop split (--warm-pool). OFF (default) keeps every connected
            // peer
            // hot — byte-identical to the flat connect-all follow.
            .warmPool(warmPool, hotTarget)
            // adoption-latency.md: pipelined ChainSync depth. 1 (default) is the legacy synchronous
            // consume (byte-identical); >1 keeps that many MsgRequestNext in flight per peer,
            // cutting
            // the recovery lag that makes the producer forge on a stale, orphaned tip.
            .pipelineDepth(followPipelineDepth)
            // #110: keep the deep-rollback guard (and each candidate fragment's window) in
            // lock-step with the committed store's k. K-KPARAM: read it back OFF the store rather
            // than re-deriving it, so the follower's BAN-vs-re-anchor verdict cannot drift from
            // the bound the store itself enforces — whatever network this is.
            .securityParamK(chainDb.maxRollbackDepth())
            // adoption-latency.md Part B / Increment 3: tip-delivery-ranked retention + slow-tip
            // eviction. ADOPTION (default) is byte-identical; TIP_DELIVERY anchors to the fastest
            // tip
            // deliverers. Never touches chain adoption.
            .peerRank(peerRank)
            // #59: live big-ledger backbone the FLAG/ENFORCE trim never sheds (null -> Set::of
            // no-op).
            .bigLedgerView(bigLedgerView)
            // #137: publish adopted tips so the producer's event-driven late-spin is woken the
            // instant
            // the follow recovers. Harmless (no awaiter) when not producing.
            .tipEvents(tipEvents)
            // #168 (LX2): observe each committed switch's canonical-tip header format for the
            // auto-detect forge switch. Harmless when not producing.
            .leiosHeaderDetector(leiosHeaderDetector)
            // Producer η feed: publish the selected chain's η after each adoption (the
            // multi-peer equivalent of NodeFollower feeding the HeaderMonitor). No-op (null ->
            // empty)
            // when not producing.
            .liveEpochNonce(liveEpochNonce)
            // #197: the network's block density (f / slot-seconds; 0.05 across the nets bean
            // follows — 1 s slots) lets the stall response and the #23 liveness watch tell a WEDGE
            // (zero blocks over a freeze whose expectation clears BLIND_RECOVERY_EXPECTED_BLOCKS —
            // the Cause-B all-peers ChainSync freeze) from a genuinely quiet stretch, so a blunt
            // reconnect / diffusion shed is taken only on evidence. Recalibrated 2026-08-12: the
            // evidence is the expectation over the freeze ACTUALLY OBSERVED, not over the fixed
            // 150 s window — the latter was the constant 7.5 on every net bean runs, which made the
            // escalation unconditional and cost ~3.4 blunt reconnects/day on ordinary 154-217 s
            // mainnet inter-block gaps.
            .activeSlotsPerSecond(
                activeSlotCoeff.numerator().doubleValue()
                    / activeSlotCoeff.denominator().doubleValue())
            // #23 liveness watch: feed the read-only mempool depth (the "is the node busy?" signal)
            // and the shared shed switch. If a ~50 tx/s flood freezes the tip while the mempool
            // stays non-empty, the follow loop sheds tx-diffusion (via livenessShed, read by the
            // factory below) until the tip advances — so a full mempool can never wedge the node.
            .mempoolDepth(
                mempool == null
                    ? null
                    // PERF-11: the LOCK-FREE depth. mempool::size is synchronized, and wiring the
                    // selection tick to it let transaction ingest block chain selection — every
                    // BLOCKED thread in a flood jstack was this probe waiting on the mempool
                    // monitor. Depth is a heuristic; one committed mutation of staleness is fine.
                    : mempool::sizeLockFree)
            .livenessShed(livenessShed)
            // RCA option 3: the deep-re-anchor UTxO self-heal hook (null ⇒ no self-heal, off the
            // off-heap LSM path). The follower passes it to the trusted deep-re-anchor executor.
            .deepReanchorGuard(deepReanchorGuard)
            // Fix 1 (adopt-side stale-own-fork re-anchor): the wall-clock source + rollout mode.
            .wallClockSlot(followWallClockSlot)
            .staleForkReanchor(staleForkReanchorMode)
            .build();
    MultiPeerFollower follower =
        new MultiPeerFollower(
            chainDb,
            new ReorgCoordinator(chainDb, followSink),
            new MultiPeerSelection(
                com.zw3rk.bean.consensus.ChainOrder.conway(), abandonOwnForkAtEqualHeight),
            validatorFactory,
            maxPeers,
            // Stage 1 diffusion: every peer connection also serves our chain (forged blocks
            // diffuse)
            // and pushes/pulls the shared mempool over the same mux (N2nDuplex via the factory).
            MultiPeerFollower.tcpFactory(
                target.magic(),
                // #169 (Lat-1): serve outbound-duplex peers from the fast path too, so a multi-peer
                // producer (e.g. leios) rolls its forged header forward at forge-time.
                new ChainDbChainReader(chainDb, false, announceBuffer),
                mempool,
                diffusion,
                consumers,
                rttTracker,
                // LF-8 (#187): tag diffused txids/txs with the LIVE tip era arm, so a leios
                // producer
                // past the Conway→Dijkstra fork diffuses its (reshaped, 3-element) mempool txs
                // under
                // the Dijkstra arm — else the peer routes the 3-element body to its Conway GenTx
                // decoder, DeserialiseFailure-s, and the pool-reg tx never lands. Mirrors the
                // single-peer NodeFollower path's () -> currentEraIndex(chainDb).
                () -> NodeFollower.currentEraIndex(chainDb),
                // #23: the SAME shed switch the follow loop engages — while it is engaged every
                // outbound duplex pauses TxSubmission2 serving, shedding the load starving
                // consensus.
                livenessShed::shedding),
            seedPoint, // #78: the fold's seed point — the nonce checkpoint's settled tip, or the
            // snapshot base — so a resume never re-derives η across a stale-db gap
            5_000,
            followConfig);
    // A2.4 of the de-static plan: follower.ingestActivity(...) is deliberately left unwired
    // here — its default is already TxIngestActivity.shared(), byte-identical to today, and
    // threading a registry through this method's already-large parameter list for a value that
    // resolves to the same object was not worth it.
    // #76: publish the follower so the sticky wrapper (built before the follower existed) can read
    // per-peer tip-delivery recency through followerRef. Null when --peers is static (no wrapper).
    if (followerRef != null) {
      followerRef.set(follower);
    }
    // A1: install the ledger gate on every reorg executor this follower builds. Default posture is
    // MONITOR (-Dcardano.bean.multipeer.ledgerGate=off|monitor|enforce): every live bean follower
    // runs this path, so enforcing by default would change consensus admission everywhere at once.
    // Monitor is persist-only and is deliberately NOT a claim that the branch was validated.
    // L-A1: the decision lives in MultiPeerBranchLedgerGate.configure so a test drives the same
    // code, and EVERY outcome is logged — including the two that used to be silent (no validator,
    // and mode=off), because a safety gate that is quietly not installed reads exactly like one
    // that is.
    MultiPeerBranchLedgerGate.Mode gateMode = MultiPeerBranchLedgerGate.configuredMode();
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            branchBlockValidator,
            gateMode,
            StrictWireValidation.enforcementConfigured(),
            branchAncestorLedger);
    if (gate != null) {
      follower.setBranchLedgerValidator(gate);
    }
    LOG.log(
        gate == null ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        MultiPeerBranchLedgerGate.installReport(gateMode, branchBlockValidator != null));
    // Register an announcing RB from the ChainSync HEADER rather than waiting for its block to be
    // applied — the header is validated whole slots earlier, and on magic-164 that lag ran 4-6
    // slots against a [announce+3, announce+7] vote window. Gated OFF by default inside the
    // follower (-Dcardano.bean.leios.announce.fromHeader); wiring it here is inert until armed.
    follower.setLeiosAnnouncementSink(leiosProducer);
    // AR4-02: wire the receive-side body-size ceiling from the served (enactment-tracked) pparams.
    // A memoized supplier re-parses only when the served CBOR changes (Enact rewrites it), so the
    // per-block cost is a reference compare. 0 (unwired query state) leaves the ceiling disabled.
    if (snapshotQueryStateForOcert != null) {
      final SnapshotNodeQueryState qs = snapshotQueryStateForOcert;
      follower.setMaxBlockBodySize(
          new java.util.function.LongSupplier() {
            private byte[] cachedCbor;
            private long cachedMax;

            @Override
            public synchronized long getAsLong() {
              byte[] cbor = qs.protocolParametersCbor();
              if (cbor == null) {
                return 0;
              }
              if (cbor != cachedCbor) {
                try {
                  cachedMax =
                      com.zw3rk.bean.ledger.conway.SnapshotLoader.protocolParamsFromArray(cbor)
                          .maxBlockBodySize();
                } catch (RuntimeException e) {
                  cachedMax = 0; // unparsable ⇒ do not enforce (never wedge the follow)
                }
                cachedCbor = cbor;
              }
              return cachedMax;
            }
          });
    }
    // #177 (recalibrated to peer-ahead-by-height): the follow loop's FAST stall watchdog now keys
    // on a peer being ahead BY HEIGHT (a validated candidate chain higher than our frozen tip) —
    // read from the follower's own registry — rather than a wall-clock slot lag, so no wall-clock
    // source needs wiring here. The old SlotClock source mis-fired on a low-density net (a current
    // head is legitimately far behind wall-clock every inter-block gap) and reconnect-thrashed.
    if (dynamicPeers != null) {
      long reconcileMillis = 60_000L;
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⛓⛓ multi-peer follow with bean's own Praos fork choice + LIVE ledger-peer churn "
                  + "(re-selecting every %ds; experimental --ledger-peers) + N2N diffusion: "
                  + "%d initial peer(s): %s",
              reconcileMillis / 1000, peers.size(), peers));
      follower.follow(dynamicPeers, running, reconcileMillis);
    } else {
      // FOLLOW-9 (2026-07-13 review §A): the static --peers overload now routes through the same
      // dynamic reconcile loop as --ledger-peers (a constant supplier), so it carries the full
      // stall-
      // watchdog + health-tick + reconnect recovery machinery — no longer the watchdog-less join.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⛓⛓ multi-peer follow over %d peer(s) with bean's own Praos fork choice "
                  + "+ N2N block/mempool diffusion + stall-watchdog/health recovery (--peers): %s",
              peers.size(), peers));
      follower.follow(peers, running);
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
   * The live per-pool active stake (pool cold-key credential → lovelace) for the current epoch —
   * the SPO tally input the recurring-RATIFY monitor (HE-B1) needs. Keyed by {@code
   * Credential.keyHash} to match the snapshot's {@code poolStakes} keying ({@link
   * SnapshotGovStateLoader#buildInputs}). Empty when the distribution is not yet available (the
   * monitor then computes a degenerate SPO ratio, surfaced by the soak).
   */
  private static Map<Credential, Long> livePoolStakes(LedgerStateTracker tracker) {
    long epoch = tracker.ledgerState().currentEpoch();
    return tracker
        .poolDistributionForEpoch(epoch)
        .map(
            pd -> {
              Map<Credential, Long> m = new HashMap<>();
              for (PoolDistribution.PoolStake p : pd.pools()) {
                m.put(Credential.keyHash(p.poolId()), p.totalStake());
              }
              return m;
            })
        .orElseGet(Map::of);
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
    if (mempool == null || liveUtxoView == null || genesis == null) {
      return false;
    }
    com.zw3rk.bean.ledger.conway.ProtocolParams pparams = genesis.protocolParams();
    mempool.setFullValidation(
        liveUtxoView,
        pparams,
        networkId,
        SlotTime.of(genesis.systemStartInstant().toEpochMilli(), 0));
    // BEAN-AR2-26: the genesis protocol major. A later Dijkstra tip overrides it with 12 inside the
    // mempool (the Dijkstra era is exactly PV12), which is how a from-genesis magic-164 producer
    // reaches PV12 without a served pparams or a recurring-enact sink.
    seedMempoolProtocolMajor(mempool, genesis.protocolMajor());
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 from-genesis mempool ARMED: full phase-1 validation with genesis pparams (minFee"
                + " %d/%d, maxTxSize %d, maxBlockBodySize %d) over the live UTxO view",
            pparams.minFeeA(), pparams.minFeeB(), pparams.maxTxSize(), pparams.maxBlockBodySize()));
    // BEAN-AR-20260818-23: these parameters are FROZEN at genesis for the life of the process. The
    // only live-refresh sinks are snapshot-governance-gated and do not run on this path, and
    // PreConwayUpdateState has no production caller — so if this network ever enacts a parameter
    // update, bean keeps admitting and packing against the old scalars and orphans its own blocks.
    // Stated at the moment the assumption is made, because the failure is silent and slow: nothing
    // downstream notices the net aging past "freshly created".
    //
    // This is a WARNING, not a fix. Refreshing properly means giving this path the enacted
    // parameters, which is the same missing plumbing as -41; detecting it means observing enactment
    // from here, which this call site has no hook for. Deliberately not faked with a heuristic.
    LOG.log(
        System.Logger.Level.INFO,
        "⚠️  from-genesis mempool pparams are frozen at GENESIS and never refresh. Valid only while"
            + " this network has enacted no protocol-parameter update; after one, bean will admit"
            + " and forge against stale scalars (BEAN-AR-20260818-23)");
    return true;
  }

  /**
   * #204: seed the forge's mempool-readiness point, after every boot replay path has completed.
   *
   * <p>The gate refuses to forge on a tip the mempool has not been reconciled with, so without a
   * seed a freshly-started producer would forge nothing — not even an empty block — until its first
   * followed block. But seeding from the chain tip alone would be worse than not seeding: during
   * boot the chain store legitimately leads the derived state, which is precisely the stale-state
   * situation the gate exists to catch, and naming that tip would assert a reconciliation that
   * never happened.
   *
   * <p>So publish only a point the chain store and <b>every</b> piece of derived state demonstrably
   * share. Checking the reward-account tracker alone is not enough: a partial or failed {@code
   * ResumeUtxoReplay} can leave the tracker at the tip while the live UTxO trails it, and arming on
   * that seeds the forge with a UTxO view that predates the tip it will build on. Each present
   * point must equal the tip exactly, slot and hash. An absent tracker is not a disagreement —
   * withdrawal admission fails closed without one, so UTxO agreement alone still safely arms
   * withdrawal-free forging. An empty store with nothing folded anywhere is the empty chain: a
   * real, verified point ({@link Mempool#ORIGIN}), not an unknown one. Anything else stays unset —
   * fail-closed until the first followed block reconciles everything and publishes for itself.
   */
  private static void seedMempoolReadiness(
      Mempool mempool,
      ChainDb chainDb,
      LedgerStateTracker tracker,
      boolean utxoPresent,
      com.zw3rk.bean.ledger.conway.LedgerPoint utxoPoint) {
    if (mempool == null || chainDb == null) {
      return;
    }
    com.zw3rk.bean.ledger.conway.LedgerPoint trackerPoint =
        tracker == null ? null : tracker.appliedPoint().orElse(null);
    com.zw3rk.bean.ledger.conway.LedgerPoint tipPoint =
        chainDb
            .tip()
            .map(b -> new com.zw3rk.bean.ledger.conway.LedgerPoint(b.slotNo(), b.hash()))
            .orElse(null);

    com.zw3rk.bean.ledger.conway.LedgerPoint seed =
        startupReadinessSeed(tipPoint, tracker != null, trackerPoint, utxoPresent, utxoPoint);
    if (seed != null) {
      mempool.publishRevalidatedAt(seed);
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 mempool readiness seeded at "
              + (Mempool.ORIGIN.equals(seed) ? "ORIGIN (empty chain)" : seed)
              + " — verified startup reconciliation (ledger="
              + (tracker == null ? "absent" : String.valueOf(trackerPoint))
              + " utxo="
              + (utxoPresent ? String.valueOf(utxoPoint) : "absent")
              + ")");
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ mempool readiness NOT seeded: chain tip "
              + (tipPoint == null ? "EMPTY" : tipPoint)
              + " but derived state at ledger="
              + trackerPoint
              + " utxo="
              + utxoPoint
              + " — forging stays gated until the first followed block reconciles them (#204)");
    }
  }

  /**
   * The point the forge may be armed at during startup, or {@code null} to stay gated — the whole
   * readiness-seed decision as a pure function, so every branch is testable without a chain store
   * (#204). {@link #seedMempoolReadiness} only gathers the inputs, logs, and publishes this.
   *
   * <ul>
   *   <li><b>Empty chain</b> ({@code chainTip == null}) → {@link Mempool#ORIGIN}, but only when
   *       every <em>present</em> derived component is also empty. Derived state that has folded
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
      boolean trackerEmpty = !trackerPresent || trackerPoint == null;
      boolean utxoEmpty = !utxoPresent || utxoPoint == null;
      return trackerEmpty && utxoEmpty ? Mempool.ORIGIN : null;
    }
    boolean trackerAgrees = !trackerPresent || chainTip.equals(trackerPoint);
    boolean utxoAgrees = !utxoPresent || chainTip.equals(utxoPoint);
    boolean anyPresent = trackerPresent || utxoPresent;
    return anyPresent && trackerAgrees && utxoAgrees ? chainTip : null;
  }

  /** The slot length assumed when no shelley genesis was supplied: one second, as on every net. */
  private static final long DEFAULT_SLOT_LENGTH_MILLIS = 1000;

  /** The S_RB assumed when no shelley genesis was supplied — the deployed magic-164 value. */
  private static final long DEFAULT_MAX_RB_BODY_SIZE = 90_000;

  /**
   * The Leios parameters this run uses.
   *
   * <p>Under {@code prototype-2026w36} they come from the network's {@code dijkstra-genesis.json},
   * with the three period lengths converted from MILLISECONDS to slot counts against the shelley
   * genesis {@code slotLength} (see {@link LeiosParams#fromDijkstraGenesis}). Under {@code
   * prototype-2026w35} there is nothing to read — that generation states none of these on chain or
   * in genesis, upstream hardcodes them, and so does bean.
   *
   * <p>A w36 genesis on a network whose slot length bean cannot represent is a hard failure, not a
   * fallback: reading a millisecond figure as a slot count, or guessing the slot length, silently
   * mis-times every vote window and certifies nothing. (bean models {@code slotLength} as whole
   * seconds, which every Cardano network uses.)
   */
  private static LeiosParams resolveLeiosParams(
      LeiosPrototype prototype,
      Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis,
      long slotLengthMs,
      long maxRankingBlockBodySize) {
    if (prototype != LeiosPrototype.W36 || dijkstraGenesis.map(g -> g.leios().isEmpty()).orElse(true)) {
      return devnetLeiosParams();
    }
    if (slotLengthMs <= 0) {
      throw new IllegalStateException(
          "prototype-2026w36 states the Leios periods in milliseconds and bean holds them in"
              + " slots, but the shelley genesis slotLength is "
              + slotLengthMs
              + " ms — refusing to guess a conversion that would mis-time every vote window");
    }
    return dijkstraGenesis.get().leiosParams(slotLengthMs, maxRankingBlockBodySize);
  }

  /**
   * L-GOVPARAM: the per-epoch governed-parameter schedule, or {@code null} where nothing is
   * governed ({@code prototype-2026w35}, or a genesis stating no Leios parameters) — exactly the
   * cases {@link #resolveLeiosParams} answers with the compiled values.
   */
  private static com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosScheduleFor(
      LeiosPrototype prototype,
      Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis,
      long slotLengthMs,
      long maxRankingBlockBodySize) {
    if (prototype != LeiosPrototype.W36 || dijkstraGenesis.map(g -> g.leios().isEmpty()).orElse(true)) {
      return null;
    }
    return new com.zw3rk.bean.node.leios.LeiosParamsSchedule(
        dijkstraGenesis.get().leios().get(), slotLengthMs, maxRankingBlockBodySize);
  }

  /**
   * The compiled {@code prototype-2026w35} Leios parameters: L_hdr=1, L_vote=4, L_diff=40 slots,
   * S_RB=90 000 B, S_EB=65 536 B, S_EB-tx=12 MB, σ_c=1/1, τ=3/4. Upstream hardcodes the same
   * quantities for that generation ({@code LeiosDemoTypes.hs}), so there is nothing to read from
   * genesis; from w36 they are governed and {@link #resolveLeiosParams} reads them.
   */
  private static LeiosParams devnetLeiosParams() {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);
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

  private static LeiosProducerService buildLeiosProducerService(
      LedgerStateTracker tracker,
      List<Path> poolKeysDirs,
      String network,
      Mempool mempool,
      EpochSchedule epochs,
      long leiosMaxKeyAgeEpochs,
      java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch) {
    if (tracker == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 --leios-produce: no ledger-state tracker (no stake distribution) — Leios production"
              + " disabled");
      return null;
    }
    try {
      long epoch = tracker.ledgerState().currentEpoch();
      Optional<PoolDistribution> pd = tracker.poolDistributionForEpoch(epoch);
      if (pd.isEmpty() || pd.get().pools().isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 --leios-produce: no active pool stake at epoch %d — Leios production disabled",
                epoch));
        return null;
      }
      // This bean's own pool ids — the cold-key Blake2b-224 hashes of each --pool-keys dir.
      List<Path> keyDirs =
          poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
      // prototype-2026w32: each pool's own BLS voting key lives beside its other credentials.
      // Absent ⇒ that pool is a non-voting producer, exactly as a stock node started without
      // --shelley-bls-key. PRESENT but unloadable is a configuration error, and it must NOT
      // degrade to non-voting: see LeiosPoolCredentials for why the two failures are kept apart.
      final LeiosPoolCredentials credentials;
      try {
        credentials =
            LeiosPoolCredentials.load(
                keyDirs,
                dir -> Blake2b.hash224(PoolKeys.loadFrom(dir).coldVerificationKey()),
                System.err::println);
      } catch (java.io.IOException badLeiosKey) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 --leios-produce: Leios production disabled — " + badLeiosKey.getMessage());
        return null;
      }
      // A failed leios_key join means the committee cannot be keyed, so there is nothing safe to
      // vote under (BEAN-ADR-20260817-10). Fail closed.
      Optional<LeiosBlsStakeDistribution> w32Input =
          leiosW32Distribution(tracker, pd.get(), epoch, leiosMaxKeyAgeEpochs);
      if (w32Input.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 --leios-produce: Leios production disabled — the leios_key join failed, so the"
                + " committee cannot be keyed and this node must not vote");
        return null;
      }
      // The committee is bound to the epoch its distribution was read for (`epoch`, above) and to
      // the SAME slot→epoch schedule the follow and forge paths use — so a vote or a certificate is
      // only ever produced for a slot inside that epoch. Without the binding a leader slot won just
      // past a boundary, before the 15-second refresher poll fires, gets the PREVIOUS epoch's
      // certificate and forges a block every peer rejects.
      LeiosProducerService producer =
          LeiosProducerService.build(
                  epoch,
                  epochs::epochOf,
                  w32Input.get(),
                  credentials.operatorSecretsByPoolIdHex(),
                  credentials.localPoolIds(),
                  leiosParamsForEpoch.apply(epoch), // L-GOVPARAM: what is in force NOW
                  mempool,
                  new LeiosProducerStore())
              .orElse(null);
      if (producer != null) {
        producer.setParamsSource(leiosParamsForEpoch);
      }
      return producer;
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 --leios-produce: Leios production disabled (build failed): " + e);
      return null;
    }
  }

  /**
   * The committee input: the epoch distribution joined with each pool's on-chain {@code leios_key}
   * ({@link LeiosBlsStakeLoader#join}).
   *
   * <p>Seats are ordered by the <b>relative</b> stake σ — the ledger's {@code individualPoolStake}
   * out of {@code nesPd}, which upstream {@code getLeiosCommittee} sorts on ({@code
   * Shelley/Ledger/Ledger.hs:1009} → {@code mkCommitteeEveryoneVotes}, {@code
   * LeiosDemoTypes.hs:680}) — carried as the exact {@code stakeNumerator/stakeDenominator}
   * rational. Each entry also carries the absolute lovelace stake for the quorum weight, which must
   * NOT order the seats: σ and the total rank pools differently, so ordering by the total can give
   * bean a seat table that disagrees with the network's.
   *
   * <p>The parameters lookup is {@code currentPoolParametersOf} — the live registration map. That
   * is consistent with the distribution it is joined against, whose per-pool VRF key hash also
   * comes from the live {@code registeredPools} rather than the frozen snapshot; see {@link
   * LeiosBlsStakeLoader} for the residual divergence from upstream's snapshot-frozen {@code
   * PoolDistr}.
   *
   * <p>The result also carries {@code pd.totalActiveStake()} — the ledger's own quorum denominator,
   * which is LARGER than Σ(entry stake) whenever a pool was filtered out of the distribution and so
   * must travel with the entries rather than be recomputed from them ({@link
   * LeiosBlsStakeDistribution}).
   *
   * @return the joined distribution, or {@link Optional#empty()} when the join <b>failed</b>. A
   *     failure is deliberately <em>not</em> flattened to an empty list: it means the committee
   *     cannot be keyed, so the caller must treat it as "do not vote" rather than as an empty
   *     committee ({@code BEAN-ADR-20260817-10}).
   */
  /**
   * {@code maxKeyAgeEpochs} for this network, derived from the KES genesis constants exactly as
   * cardano-ledger#6047 derives it — it is not a governed protocol parameter. Without a Shelley
   * genesis there is nothing to derive it from, and the answer is "no expiry": a Leios voting key
   * that never expires costs at worst a stale seat, while a guessed bound could expire a key the
   * network still honours and silently un-key our own pools.
   */
  static long leiosMaxKeyAgeEpochs(Optional<ShelleyGenesis> shelleyGenesis) {
    return shelleyGenesis
        .map(
            g ->
                LeiosVotingKeys.maxKeyAgeEpochs(
                    g.maxKesEvolutions(), g.slotsPerKesPeriod(), g.epochLength()))
        .orElse(Long.MAX_VALUE);
  }

  /**
   * L-CERT / L-CERTFOLLOW: the certificate verifier every node uses. It builds each epoch's
   * committee from {@code tracker} with the producer's seating code, but from the keys frozen in
   * the {@code set} snapshot (C2) and the committee size of the epoch before (C3) — see {@link
   * LeiosLedgerCertVerifier}. {@code null} with no tracker or no resolvable epoch schedule; the
   * caller then wires {@link EbFoldingBlockSink.CertVerifier#NOT_WIRED}.
   */
  static LeiosLedgerCertVerifier ledgerCertVerifier(
      LedgerStateTracker tracker,
      boolean fromGenesisSeedPresent,
      Optional<ShelleyGenesis> shelleyGenesis,
      String network,
      java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch) {
    if (tracker == null) {
      return null;
    }
    final EpochSchedule epochs;
    try {
      epochs = followEpochSchedule(fromGenesisSeedPresent, shelleyGenesis, network);
    } catch (RuntimeException noSchedule) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios cert: no epoch schedule, certificates stay UNVERIFIABLE: " + noSchedule);
      return null;
    }
    long maxKeyAge = leiosMaxKeyAgeEpochs(shelleyGenesis);
    return new LeiosLedgerCertVerifier(
        epochs::epochOf,
        LeiosLedgerCertVerifier.fromLedger(
            tracker::currentEpoch,
            epoch -> {
              // Under the tracker's fold monitor: the status loop warms the cache off the follow
              // thread, and the join reads several ledger maps that must describe one state.
              synchronized (tracker) {
                return tracker
                    .poolDistributionForEpoch(epoch)
                    .filter(pd -> !pd.pools().isEmpty())
                    .flatMap(pd -> leiosCertCommitteeDistribution(tracker, pd, epoch, maxKeyAge));
              }
            },
            leiosParamsForEpoch,
            com.zw3rk.bean.ledger.conway.LeiosPrototype.active()));
  }

  /**
   * The committee input for certificate observation: the epoch distribution joined with the keys
   * frozen in the {@code set} snapshot (C2, {@link LeiosLedgerCertVerifier#frozenKeyLookup}) and
   * nothing else — no dedicated tag-19 keys, which upstream's {@code spssBlsKey}-only seating does
   * not read either (R2). The producer's vote committee still joins against the live registration
   * and the tag-19 keys ({@link #leiosW32Distribution}); changing which votes the producer accepts is
   * outside this change.
   */
  private static Optional<LeiosBlsStakeDistribution> leiosCertCommitteeDistribution(
      LedgerStateTracker tracker, PoolDistribution pd, long epoch, long maxKeyAge) {
    try {
      LedgerState ledger = tracker.ledgerState();
      return Optional.of(
          LeiosBlsStakeLoader.join(
              pd,
              LeiosLedgerCertVerifier.frozenKeyLookup(ledger, epoch, maxKeyAge),
              // R2: frozen keys ONLY, as upstream seats from spssBlsKey alone. The live tag-19
              // registrations stay in the VOTE committee's join (leiosW32Distribution).
              LeiosVotingKeys.NONE,
              -1));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios cert: could not join frozen leios_keys with the stake distribution: " + e);
      return Optional.empty();
    }
  }

  private static Optional<LeiosBlsStakeDistribution> leiosW32Distribution(
      LedgerStateTracker tracker,
      PoolDistribution pd,
      long distributionEpoch,
      long leiosMaxKeyAgeEpochs) {
    try {
      LedgerState ledger = tracker.ledgerState();
      // The dedicated tag-19 registrations (cardano-ledger#6048), filtered to those the network
      // considers active for THIS epoch: two boundaries after registration, and not yet expired.
      // Without that filter bean would key a seat up to two epochs before every other node does
      // and disagree with the network about which certificates are valid — see LeiosVotingKeys.
      LeiosVotingKeys votingKeys =
          new LeiosVotingKeys(ledger.poolLeiosKeys(), leiosMaxKeyAgeEpochs);
      return Optional.of(
          LeiosBlsStakeLoader.join(
              pd, ledger::currentPoolParametersOf, votingKeys, distributionEpoch));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios w32: could not join leios_key with the stake distribution: " + e);
      return Optional.empty();
    }
  }

  /**
   * #116 committee freeze fix: a virtual thread that keeps the {@link LeiosProducerService}'s
   * committee in step with the live tip stake. It polls the tracker's current epoch and, when the
   * epoch advances and a non-empty per-epoch distribution is available, re-selects the committee
   * from it ({@link LeiosProducerService#refreshCommittee}). On a from-genesis node the tracker
   * boots at epoch 0 (committee = the bootstrap pool only); as the follow catches up to the tip the
   * committee is refreshed so it reflects the real stake — without this it stays size 1 forever.
   * Defensive: a refresh failure is logged and skipped, never propagated (Leios must not stop the
   * node).
   *
   * <p>The decision logic — which epochs count as handled, what a failed {@code leios_key} join
   * means, and the {@code BEAN-ADR-20260817-10} bounded retry after which bean stops voting rather
   * than continue on a stale w32 seat table — lives in {@link LeiosCommitteeRefresher}, where tests
   * drive it directly. This method is only the poll loop.
   */
  private static void startLeiosCommitteeRefresher(
      LedgerStateTracker tracker,
      LeiosProducerService producer,
      java.util.function.BooleanSupplier running,
      long leiosMaxKeyAgeEpochs) {
    LeiosCommitteeRefresher refresher = new LeiosCommitteeRefresher(producer);
    Thread.ofVirtual()
        .name("leios-committee-refresh")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  long epoch = tracker.ledgerState().currentEpoch();
                  if (refresher.pending(epoch)) {
                    Optional<PoolDistribution> pd = tracker.poolDistributionForEpoch(epoch);
                    if (pd.isPresent() && !pd.get().pools().isEmpty()) {
                      PoolDistribution dist = pd.get();
                      refresher.onEpoch(
                          epoch,
                          () -> leiosW32Distribution(tracker, dist, epoch, leiosMaxKeyAgeEpochs));
                    }
                  }
                } catch (RuntimeException e) {
                  LOG.log(System.Logger.Level.WARNING, "🌿 Leios committee refresh skipped: " + e);
                }
                try {
                  Thread.sleep(15_000); // re-check ~ every 15s; epoch boundaries are far rarer
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            });
  }

  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      String shelleyGenesisJson) {
    return buildLedgerStateTracker(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        magic,
        shelleyGenesis,
        shelleyGenesisJson,
        Optional.empty());
  }

  /**
   * As above, but on a #157 TRUST resume ({@code resume} present) restore the ledger state from the
   * checkpoint at its settled point instead of snapshot-seeding — {@link
   * LedgerState#restore(LedgerState.Snapshot)} + re-derive the incremental UTxO stake from the
   * resumed overlay ({@code snapshotUtxo::forEachLiveOutput}, the codec omits it) — then wrap it in
   * a tracker with the SAME epoch schedule + reward constants the snapshot path uses, so the boot
   * replay folds only {@code (settledPoint, tip]} on top. Any restore failure falls through to the
   * snapshot seed (fail-safe), never a null tracker on a producer.
   */
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      String shelleyGenesisJson,
      Optional<LedgerCheckpointResume.Validated> resume) {
    return buildLedgerStateTracker(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        magic,
        shelleyGenesis,
        shelleyGenesisJson,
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
   *     tracker's per-block inverse log, which must cover every rollback the committed store
   *     admits (K-KPARAM: it used to be mainnet's 2160 on every network)
   */
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      String network,
      long magic,
      Optional<ShelleyGenesis> shelleyGenesis,
      String shelleyGenesisJson,
      Optional<LedgerCheckpointResume.Validated> resume,
      java.util.OptionalLong genesisGovActionLifetime,
      int undoDepthK) {
    Optional<SnapshotLedgerStateFactory.GenesisBootstrap> genesisBootstrap =
        snapshotStateBytes == null && shelleyGenesis.isPresent() && shelleyGenesisJson != null
            ? Optional.of(
                new SnapshotLedgerStateFactory.GenesisBootstrap(
                    shelleyGenesis.orElseThrow().epochLength(),
                    shelleyGenesis.orElseThrow().slotCoeffInverse(),
                    shelleyGenesis.orElseThrow().maxLovelaceSupply(),
                    ledgerState -> {
                      ShelleyGenesis genesis = shelleyGenesis.orElseThrow();
                      GenesisStakeDistribution.seedInto(ledgerState, shelleyGenesisJson);
                      GenesisStakeDistribution.seedRewards(
                          ledgerState,
                          shelleyGenesisJson,
                          genesis.maxLovelaceSupply(),
                          genesis.rewardParams());
                      // sigma-8b: arm proposal-deposit tracking from genesis (see the
                      // conway-genesis sibling read in run()).
                      genesisGovActionLifetime.ifPresent(ledgerState::seedGovActionLifetime);
                    }))
            : Optional.empty();
    return SnapshotLedgerStateFactory.build(
        snapshotStateBytes,
        snapshotUtxo,
        network,
        networkSystemStart(magic).isPresent(),
        genesisBootstrap,
        resume,
        snapshotRewardSlotCoeffInverse(snapshotStateBytes, shelleyGenesis),
        MAX_LOVELACE_SUPPLY,
        undoDepthK);
  }

  /**
   * The ENACTED protocol major of the served pparams, for the accept-side {@code ObsoleteNode}
   * check (K-OBSOLETE). Governance keeps the served pparams current ({@code GovernanceEnactor}); a
   * header's own major is only a signal and is never read here.
   */
  static java.util.function.LongSupplier enactedProtocolMajor(SnapshotNodeQueryState served) {
    return () -> Enact.protocolVersionOf(served.protocolParametersCbor()).major();
  }

  /**
   * The protocol major an enacted pparams array carries, or {@code null} when it cannot be read —
   * the fork history then records no major for that epoch rather than a guess (L-A4r).
   */
  private static Integer enactedMajorOrNull(byte[] pparamsArray) {
    try {
      return Math.toIntExact(Enact.protocolVersionOf(pparamsArray).major());
    } catch (RuntimeException unreadable) {
      return null;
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

  private static RelayHealthCheck.Endpoint relayHealthEndpoint(Relay relay) {
    return switch (relay) {
      case Relay.Host host -> new RelayHealthCheck.Host(host.dnsName(), host.port());
      case Relay.Address address -> new RelayHealthCheck.Address(address.ip(), address.port());
      case Relay.Srv srv -> new RelayHealthCheck.Srv(srv.dnsName());
    };
  }

  /** Discover one optional destination without coupling this node artifact to its provider. */
  private static List<TipEventSinkV1> loadTipEventSinks(
      String providerId, TipEventSinkContextV1 context) {
    List<TipEventSinkV1> sinks = new java.util.ArrayList<>();
    try {
      for (TipEventSinkProviderV1 provider : ServiceLoader.load(TipEventSinkProviderV1.class)) {
        if (providerId.equals(provider.id())) {
          List<TipEventSinkV1> opened = provider.open(context);
          if (opened != null) {
            sinks.addAll(opened);
          }
        }
      }
    } catch (ServiceConfigurationError | RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "tip-event provider failed softly: " + e);
      return List.of();
    }
    return List.copyOf(sinks);
  }
}
