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

import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.TxObserver;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.forge.ForgeServeMain;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.forge.ProducerService;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotUtxo;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.node.relay.RelayHealthCheck;
import com.zw3rk.bean.node.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * invalid submissions to a sentry observer rather than dropping them (still never forging them).
 */
public final class FullNodeMain {

  private FullNodeMain() {}

  /** The security parameter k — the maximum rollback depth (Praos). */
  private static final int SECURITY_PARAM_K = 2160;

  /** Total ada supply in lovelace (45e9 ADA) — the reward calculation's {@code maxSupply}. */
  private static final long MAX_LOVELACE_SUPPLY = 45_000_000_000_000_000L;

  /**
   * Inverse of the active-slot coefficient f = 1/20 (Preview/Preprod/mainnet) for the reward calc.
   */
  private static final long SLOT_COEFF_INVERSE = 20L;

  /** Default mempool byte budget (4 MiB), matching cardano-node's default. */
  private static final long DEFAULT_MEMPOOL_BYTES = 4L << 20;

  /** The node's command-line configuration, parsed once from {@code args} by {@link #parseArgs}. */
  private record NodeConfig(
      String network,
      Path socket,
      Path snapshotState,
      Path leadershipIcal,
      boolean enforceValidation,
      List<String> peers,
      int ledgerPeerTarget,
      boolean insecureSnapshot,
      Path ancillaryVkey,
      boolean producerMode,
      List<Path> poolKeysDirs,
      int producerProtocolMajor,
      int listenPort,
      int metricsPort,
      String targetSpec,
      AdmissionMode admissionMode) {}

  /**
   * Parse the command-line arguments into a {@link NodeConfig}. Defaults come from the documented
   * BEAN_* environment variables; see the per-field comments for each flag's meaning. Extracted
   * from {@code main} so argument parsing is one self-contained, testable responsibility.
   */
  private static NodeConfig parseArgs(String[] args) {
    String network = "preview";
    Path socket = null;
    Path snapshotState = null; // optional Conway snapshot `state` file → real pparams over N2C
    // --leadership-ical <file>: emit our pools' leadership schedule for the UPCOMING epoch
    // (computed
    // from the live η + σ the producer forges with) to an iCalendar file, refreshed each epoch.
    // Requires --producer + --ledger-peers (the live next-epoch η source). null ⇒ off.
    Path leadershipIcal = null;
    // CONS-2 enforce flip: when set, the phase-1 block monitor REJECTS a followed block whose
    // transactions bean's phase-1 (incl. the TX-8/9/10 + GOV checks) would reject, instead of only
    // logging the divergence. OFF by default — gate it on a divergence-clean soak (see
    // BlockValidator). Settable via --enforce-validation or BEAN_ENFORCE_VALIDATION=1.
    boolean enforceValidation = isEnvTrue(System.getenv("BEAN_ENFORCE_VALIDATION"));
    // --peers host:port,host:port (experimental): follow MULTIPLE peers and run bean's own Praos
    // fork choice across their candidate chains (MultiPeerFollower) instead of trusting one peer
    // (NodeFollower). OFF by default — gate it on the fork-choice soak. Requires --snapshot (the
    // per-peer header validators are seeded from the snapshot). Stage 1: each peer connection also
    // diffuses (serves our chain so forged blocks propagate + push/pull the shared mempool).
    List<String> peers = List.of();
    // --ledger-peers N (P2P): curate the multi-peer follow set from the ledger — the --peers roots
    // plus N stake-weighted, DNS-resolved ledger-pool relays (GovernorPeerProvider). Requires
    // --snapshot (the ledger-state tracker supplies pool stake + relays). 0 ⇒ off.
    int ledgerPeerTarget = 0;
    // ADR-0013 track 1: verify the snapshot's Mithril ancillary signature before trusting it. When
    // the snapshot carries an ancillary manifest + key, verification is fail-closed (a bad/absent
    // signature aborts the boot). --insecure-snapshot (or BEAN_INSECURE_SNAPSHOT=1) skips it — for
    // devnets and hand-built snapshots. --mithril-ancillary-vkey overrides the key location.
    boolean insecureSnapshot = isEnvTrue(System.getenv("BEAN_INSECURE_SNAPSHOT"));
    Path ancillaryVkey = null;
    // --producer (G7): forge blocks as a stake pool on the followed/validated tip, using the live η
    // + this pool's live σ. Loads the pool keys from --pool-keys (default wallet/<network>). Forges
    // only slots the pool leads — needs active stake on a real network (a sole-pool devnet leads
    // every eligible slot). Requires --snapshot (the producer seeds η/σ from it).
    boolean producerMode = false;
    // --pool-keys accepts one or more key dirs (comma-separated, or the flag repeated): one
    // producer
    // per pool, all sharing the ChainDb + the live follow-η, each with its own σ/VRF/opcert (Q3
    // multi-pool — delegate stake to several bean pools for more leader slots). Empty ⇒
    // wallet/<net>.
    java.util.List<Path> poolKeysDirs = new java.util.ArrayList<>();
    // The protocol-version major to forge at (must equal the network's enacted major, e.g. 11 on
    // current Preview). A real CLI arg, NOT a -D: gradle does not forward arbitrary -D system
    // properties to the node's forked JVM (only a hardcoded allow-list), so -D silently does
    // nothing. -1 ⇒ fall back to ForgeServeMain.forgeProtocolMajor() (the devnet default / its own
    // -D, which the standalone forge-serve task does honour).
    int producerProtocolMajor = -1;
    // --listen <port> (Stage 3 inbound): accept inbound N2N peers and serve each our selected chain
    // (RelayServer) so the network can sync our forged blocks by dialing us — the reliable
    // diffusion
    // path for a registered, reachable relay address. 0 ⇒ off (outbound-only; Stage 0 still
    // diffuses
    // best-effort over the outbound duplex). Behind NAT, pair with a public forward (e.g. the
    // x.zw3rkpool.com tunnel) that delivers inbound connections to this port.
    int listenPort = 0;
    // --metrics-port <port> (live performance, lode/plan/live-performance-framework.md §4 C8):
    // expose the bean.block propagation/adoption CDFs + resource gauges on /metrics (Prometheus
    // text via the JDK httpserver — no new dependency) and print a periodic one-line summary. 0 ⇒
    // off (zero overhead: no RecordingStream is opened; the per-block follow log is unchanged).
    int metricsPort = parseIntEnv(System.getenv("BEAN_METRICS_PORT"), 0);
    // --target host:port:magic overrides the named-network relay — to follow a specific relay or a
    // local devnet (e.g. 127.0.0.1:3001:42), as the multi-node perf-cluster harness does. --network
    // stays the label (db dir + era config); without --snapshot a devnet target is follow-only.
    String targetSpec = null;
    // --admission-mode strict|lenient: how the mempool disposes of an invalid tx. STRICT (default)
    // drops it; LENIENT surfaces it (incl. malformed/invalid) to a sentry observer instead of
    // dropping silently — the substrate for a passive listener. Neither admits invalid txs to the
    // forge/diffuse set. Settable via BEAN_ADMISSION_MODE.
    AdmissionMode admissionMode = AdmissionMode.parse(System.getenv("BEAN_ADMISSION_MODE"));
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--target" -> targetSpec = args[++i];
        case "--socket" -> socket = Path.of(args[++i]);
        case "--listen" -> listenPort = Integer.parseInt(args[++i]);
        case "--metrics-port" -> metricsPort = Integer.parseInt(args[++i]);
        case "--snapshot" -> snapshotState = Path.of(args[++i]);
        case "--leadership-ical" -> leadershipIcal = Path.of(args[++i]);
        case "--enforce-validation" -> enforceValidation = true;
        case "--peers" -> peers = List.of(args[++i].split(","));
        case "--ledger-peers" -> ledgerPeerTarget = Integer.parseInt(args[++i]);
        case "--insecure-snapshot" -> insecureSnapshot = true;
        case "--mithril-ancillary-vkey" -> ancillaryVkey = Path.of(args[++i]);
        case "--producer" -> producerMode = true;
        case "--pool-keys" -> {
          for (String d : args[++i].split(",")) {
            if (!d.isBlank()) {
              poolKeysDirs.add(Path.of(d.trim()));
            }
          }
        }
        case "--protocol-major" -> producerProtocolMajor = Integer.parseInt(args[++i]);
        case "--admission-mode" -> admissionMode = AdmissionMode.parse(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    return new NodeConfig(
        network,
        socket,
        snapshotState,
        leadershipIcal,
        enforceValidation,
        peers,
        ledgerPeerTarget,
        insecureSnapshot,
        ancillaryVkey,
        producerMode,
        poolKeysDirs,
        producerProtocolMajor,
        listenPort,
        metricsPort,
        targetSpec,
        admissionMode);
  }

  /**
   * A sentry observer for {@link AdmissionMode#LENIENT}: log every non-accepted submission (the raw
   * verdict, tx id when decodable, and reason) to stderr instead of dropping it silently. The door
   * a richer passive listener replaces with a persisting sink; the mempool still keeps these txs
   * out of the forge/diffuse set. Cheap and exception-free (the mempool ignores observer failures).
   */
  private static TxObserver sentryLogObserver() {
    java.util.HexFormat hex = java.util.HexFormat.of();
    return obs -> {
      if (obs.verdict() != TxObserver.Verdict.ACCEPTED) {
        System.err.printf(
            "[sentry] %-9s %s — %s%n",
            obs.verdict(), obs.txId().map(hex::formatHex).orElse("<undecodable>"), obs.reason());
      }
    };
  }

  /**
   * The snapshot artefacts loaded once at boot: the ledger-state bytes, its chain point/base, and
   * the UTxO-HD tables path. All null when no {@code --snapshot} was given.
   */
  private record SnapshotBundle(
      byte[] stateBytes, Point point, Path tablesFile, LedgerPoint basePoint) {}

  /**
   * Verify (ADR-0013 track 1, fail-closed unless {@code insecureSnapshot}) and load the Conway
   * snapshot named by {@code snapshotState} — its ledger-state bytes, chain point and sibling
   * UTxO-HD tables path. Extracted from {@code main} so snapshot loading is one step. Returns an
   * all-null bundle when no snapshot was given.
   */
  private static SnapshotBundle loadSnapshotBundle(
      Path snapshotState, Path ancillaryVkey, boolean insecureSnapshot) throws Exception {
    // A snapshot may be given as its directory (containing state + tables) or the state file. Load
    // the ledger state (for real pparams over N2C) and its chain point — the place to start
    // following so we catch up from the snapshot, not from genesis.
    byte[] snapshotStateBytes = null;
    Point snapshotPoint = null;
    Path tablesFile = null;
    LedgerPoint basePoint = null;
    if (snapshotState != null) {
      // ADR-0013 track 1: verify the Mithril ancillary signature over the ledger-state files we are
      // about to load — fail closed — unless explicitly told the snapshot is untrusted.
      MithrilSnapshotVerification.verifyOrWarn(snapshotState, ancillaryVkey, insecureSnapshot);
      boolean dir = Files.isDirectory(snapshotState);
      Path stateFile = dir ? snapshotState.resolve("state") : snapshotState;
      snapshotStateBytes = Files.readAllBytes(stateFile);
      // The UTxO table sits beside the state file (UTxO-HD `tables`) — serve query utxo from it.
      Path siblingTables =
          (dir ? snapshotState : snapshotState.getParent()) == null
              ? null
              : (dir ? snapshotState : snapshotState.getParent()).resolve("tables");
      if (siblingTables != null
          && (Files.isRegularFile(siblingTables) || Files.isDirectory(siblingTables))) {
        tablesFile = siblingTables;
      }
      basePoint = SnapshotLoader.loadChainPoint(snapshotStateBytes);
      if (basePoint != null) {
        snapshotPoint = Point.at(basePoint.slot(), basePoint.hash());
      }
    }
    return new SnapshotBundle(snapshotStateBytes, snapshotPoint, tablesFile, basePoint);
  }

  public static void main(String[] args) throws Exception {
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
    NodeConfig cfg = parseArgs(args);
    String network = cfg.network();
    Path socket = cfg.socket();
    Path snapshotState = cfg.snapshotState();
    Path leadershipIcal = cfg.leadershipIcal();
    boolean enforceValidation = cfg.enforceValidation();
    List<String> peers = cfg.peers();
    int ledgerPeerTarget = cfg.ledgerPeerTarget();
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
    Path dbDir = Path.of("db", network);
    Files.createDirectories(dbDir);
    if (socket == null) {
      socket = dbDir.resolve("node.socket");
    }
    if (socket.getParent() != null) {
      Files.createDirectories(socket.getParent());
    }

    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), SECURITY_PARAM_K);
    // Relaxed mempool (witness-only) — admits a self-contained signed tx with no ledger loaded, so
    // a
    // client can submit and have us diffuse it; full Conway phase-1 follows a loaded snapshot.
    Mempool mempool = Mempool.witnessesValid(DEFAULT_MEMPOOL_BYTES);
    // Admission policy (orthogonal to relaxed/full validation): STRICT drops invalid txs; LENIENT
    // also surfaces them to a sentry observer instead of dropping silently. Set before the follow
    // loop wires the N2C/N2N ingress; preserved across setFullValidation.
    mempool.setAdmissionMode(admissionMode);
    if (admissionMode == AdmissionMode.LENIENT) {
      mempool.observe(sentryLogObserver());
      System.err.println(
          "ℹ️  mempool admission mode = LENIENT (sentry): invalid txs are logged, not dropped; "
              + "still never admitted to the forge/diffuse set");
    }
    ChainDbChainReader reader = new ChainDbChainReader(chainDb);
    SnapshotBundle snap = loadSnapshotBundle(snapshotState, ancillaryVkey, insecureSnapshot);
    byte[] snapshotStateBytes = snap.stateBytes();
    Point snapshotPoint = snap.point();
    Path tablesFile = snap.tablesFile();
    LedgerPoint basePoint = snap.basePoint();
    int networkId = target.magic() == 764824073L ? 1 : 0; // mainnet = 1, testnets = 0
    // Build (or reuse) the off-heap UTxO from the snapshot table once: a sorted mmap index over the
    // raw Conway TxOut bytes (ADR-0010). It backs both full validation and query utxo without
    // materialising the millions-strong UTxO on the heap — the M6a footprint differentiator. Cached
    // under db/<net>/utxo; rebuilt only when the snapshot's tables file is newer than the index.
    final RawUtxoStore rawUtxo;
    if (tablesFile != null) {
      Path utxoDir = dbDir.resolve("utxo");
      Path idxFile = utxoDir.resolve("utxo.idx");
      boolean fresh =
          Files.isRegularFile(idxFile)
              && Files.getLastModifiedTime(idxFile).compareTo(Files.getLastModifiedTime(tablesFile))
                  >= 0;
      rawUtxo =
          fresh
              ? RawUtxoStore.open(utxoDir)
              : RawUtxoBootstrap.fromTables(tablesFile, networkId, utxoDir);
      System.out.printf(
          "%s off-heap UTxO: %d entries (%s)%n",
          fresh ? "opened" : "built", rawUtxo.size(), utxoDir);
    } else {
      rawUtxo = null;
    }
    // The node's live UTxO: the snapshot's table kept current by the blocks we follow (the follow
    // loop applies each block into its overlay). The overlay (post-snapshot creates/spents) is
    // checkpointed to db/<net>/utxo-overlay, so a restart resumes near the tip rather than
    // re-following from the snapshot. Serve query tip from the followed chain; with a snapshot, its
    // real pparams + (kept-current) UTxO.
    Path overlayFile = dbDir.resolve("utxo-overlay");
    SnapshotUtxo snapshotUtxo =
        tablesFile != null ? new SnapshotUtxo(tablesFile, networkId, overlayFile, basePoint) : null;
    if (snapshotUtxo != null && rawUtxo != null) {
      // Serve query utxo's by-txin lookups from the off-heap index (O(log n)) instead of a scan.
      snapshotUtxo.attachBaseStore(rawUtxo);
    }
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
      ProtocolParams pparams = SnapshotLoader.loadProtocolParams(snapshotStateBytes);
      // Wire the network SlotTime so the mempool's phase-2 builds validRange in POSIX (the ledger's
      // unit), not raw slots — else a time-locked tx falsely fails phase-2 and is wrongly rejected.
      mempool.setFullValidation(
          snapshotUtxo.liveView(), pparams, networkId, SlotTime.forNetwork(network));
      blockValidator =
          new BlockValidator(snapshotUtxo.liveView(), pparams, networkId, enforceValidation);
      // Phase-2: convert validity-interval slots → POSIX time in the ScriptContext (the ledger's
      // unit) so time-checking validators agree with the network.
      blockValidator.setSlotTime(SlotTime.forNetwork(network));
      System.err.println(
          enforceValidation
              ? "⚠ phase-1 block validation: ENFORCE mode — bean will REJECT blocks failing"
                  + " phase-1 (only safe after a divergence-clean soak)"
              : "phase-1 block validation: monitor mode (logs divergences, never rejects)");
      if (basePoint != null) {
        mempool.setCurrentSlot(
            basePoint.slot()); // seed validity-interval admission at the snapshot
      }
      // TX-4: judge validity intervals against the wall-clock slot (as cardano-node's mempool
      // does),
      // not just the chain tip — a lagging follower must still reject txs already expired in real
      // time and admit ones whose start slot has passed. Preview/Preprod run 1-second slots from
      // genesis so a linear SlotClock is exact; mainnet's Byron 20s-slot era breaks that mapping,
      // so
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
                  HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
                  HeaderMonitor.randomnessStabilisationWindow(
                      HeaderMonitor.securityParam(target.magic())),
                  HeaderMonitor.SLOTS_PER_KES_PERIOD,
                  HeaderMonitor.MAX_KES_EVOLUTIONS);
          System.out.printf(
              "🔎 Praos header monitor armed for epoch %d%n",
              SnapshotLoader.loadEpoch(snapshotStateBytes));
        } catch (RuntimeException e) {
          System.err.println("Praos header monitor disabled: " + e);
        }
      }
    }

    // (The experimental mmap-backed LedgerDb / MmappedUtxo has been retired per ADR-0010 / STOR-9 —
    // it was lossy, and RawUtxoStore is the clean off-heap successor; storage is a ledger-free
    // leaf.)

    // A reloaded overlay may put us past the snapshot: resume from its point and align the ChainDb
    // to it; if the ChainDb can't be aligned, discard the overlay and rebuild from the snapshot.
    if (snapshotUtxo != null
        && basePoint != null
        && snapshotUtxo.currentPoint() != null
        && snapshotUtxo.currentPoint().slot() > basePoint.slot()
        && !snapshotUtxo.currentPoint().equals(basePoint)) { // full point comparison (slot + hash)
      LedgerPoint resume = snapshotUtxo.currentPoint();
      var tip = chainDb.tip();
      boolean aligned =
          tip.isEmpty()
              || Arrays.equals(tip.get().hash(), resume.hash())
              || chainDb.rollbackTo(resume.hash());
      if (aligned) {
        snapshotPoint = Point.at(resume.slot(), resume.hash());
        System.out.printf("↻ resuming the live UTxO from slot %d (checkpoint)%n", resume.slot());
      } else {
        snapshotUtxo.reset(
            basePoint); // ChainDb lacks the checkpoint's block → rebuild from snapshot
      }
    }
    SnapshotNodeQueryState snapshotQueryState =
        snapshotStateBytes != null
            ? new SnapshotNodeQueryState(snapshotStateBytes, snapshotUtxo, reader)
            : null;
    NodeQueryState queryState =
        snapshotQueryState != null ? snapshotQueryState : new ChainNodeQueryState(reader);
    LocalStateQueryDispatcher queries = new LocalStateQueryDispatcher(target.magic(), queryState);

    AtomicBoolean running = new AtomicBoolean(true);
    // Diffusion timing (perf D10): the producer registers each forged block; the serve paths
    // (RelayServer inbound + MultiPeerFollower outbound duplex) feed it announce/pull timings via
    // LoggingChainReader → it writes forge-diffusion.csv. A single shared instance.
    DiffusionTracker diffusion = new DiffusionTracker();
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
                    diffusion)
                : null) {
      localClient.start();
      if (relay != null) {
        relay.start();
        System.out.printf(
            "📡 N2N relay listening on port %d — inbound peers sync our chain (forged blocks"
                + " diffuse to whoever dials us)%n",
            relay.port());
      }
      // Live performance metrics surface (opt-in via --metrics-port; lode/plan/live-performance-
      // framework.md §4 C8). LiveMetrics opens its own RecordingStream over the bean.block events
      // and
      // aggregates the propagation/adoption CDFs; MetricsServer exposes them on /metrics; a
      // periodic
      // thread logs the one-line summary. All null (and zero overhead) when the port is 0. Declared
      // final here so the shutdown hook can close them.
      final LiveMetrics liveMetrics = metricsPort > 0 ? new LiveMetrics(2048) : null;
      final MetricsServer metricsServer =
          liveMetrics != null ? new MetricsServer(metricsPort, liveMetrics::snapshot) : null;
      if (liveMetrics != null) {
        liveMetrics.start();
        metricsServer.start();
        startSummaryLoop(liveMetrics, running::get);
        System.out.printf(
            "📈 live metrics on http://localhost:%d/metrics (one-line summary every 10s)%n",
            metricsServer.port());
      }
      Path servedSocket = socket;
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    running.set(false);
                    if (metricsServer != null) {
                      metricsServer.close();
                    }
                    if (liveMetrics != null) {
                      liveMetrics.close();
                    }
                    if (snapshotUtxo != null) {
                      snapshotUtxo.persist(); // checkpoint the live UTxO so the next start resumes
                    }
                    if (rawUtxo != null) {
                      rawUtxo.close(); // release the mmap'd off-heap UTxO segments
                    }
                    chainDb.close();
                  },
                  "node-shutdown"));
      System.out.printf(
          "🫘 cardano-bean full node: following %s (%s:%d)%s, diffusing the mempool over N2N, "
              + "serving N2C on %s — point `cardano-cli ... --socket-path %s` here%n",
          network,
          target.host(),
          target.port(),
          snapshotPoint != null ? " from snapshot slot " + snapshotPoint.slotNo() : " from genesis",
          servedSocket.toAbsolutePath(),
          servedSocket);

      // Decode the snapshot's governance seed (tabled proposals + votes, committee, prev-action
      // roots, and the pulser's pre-computed DRep/SPO stake distributions). Defensive: a decode
      // failure disables governance enactment but never stops the node following.
      GovernanceSeed govSeed =
          snapshotStateBytes != null && snapshotQueryState != null
              ? decodeGovernanceSeed(snapshotStateBytes, snapshotQueryState, network, basePoint)
              : null;

      // Keep the on-chain governance state current with the followed chain — the live inputs for
      // the RATIFY/ENACT engine (increment 6a). Seeded from the snapshot's ConwayGovState so the
      // proposals + votes that predate the bootstrap are present (the DRep-vote-delegation state is
      // not needed here — the DRep stake distribution comes from the pulser snapshot, not from
      // re-deriving delegations). The follow path folds later votes on top. Defensive (never throws
      // out, so it cannot stall the follow loop); no precise rollback undo yet — see its Javadoc.
      GovernanceTracker governanceTracker =
          snapshotUtxo != null
              ? (govSeed != null
                  ? new GovernanceTracker(govSeed.seed().govState(), VoteDelegationState.EMPTY)
                  : new GovernanceTracker())
              : null;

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
      // ProposalDepositIncorrect false-reject → an enforce-mode follower halts). Final locals so
      // the
      // enact consumer can capture them (blockValidator is reassigned above, so not effectively
      // final); either may be null when no snapshot/validation is wired.
      final BlockValidator blockValidatorForEnact = blockValidator;
      final Mempool mempoolForEnact = mempool;
      GovernanceEnactor govEnactor =
          govSeed != null && governanceTracker != null
              ? new GovernanceEnactor(
                  govSeed.epochs(),
                  govSeed.bootstrapEpoch(),
                  govSeed.seed(),
                  govSeed.committeeHotAuthorizations(),
                  govSeed.committeeMinSize(),
                  governanceTracker::govState,
                  snapshotQueryState::protocolParametersCbor,
                  pp -> {
                    snapshotQueryState.enact(pp); // N2C-served pparams (GetCurrentPParams)
                    ProtocolParams enacted = SnapshotLoader.protocolParamsFromArray(pp);
                    if (blockValidatorForEnact != null) {
                      blockValidatorForEnact.refreshProtocolParams(enacted); // phase-1 validation
                    }
                    if (mempoolForEnact != null) {
                      mempoolForEnact.setProtocolParams(enacted); // mempool admission
                    }
                  })
              : null;
      if (govSeed != null) {
        System.out.printf(
            "⚖️  governance enactment armed for the epoch %d boundary (committee %d members,"
                + " %d DReps, %d pools in the ratification distributions)%n",
            govSeed.bootstrapEpoch() + 1,
            govSeed.seed().committeeMembers().size(),
            govSeed.seed().dRepDistribution().perDRep().size(),
            govSeed.seed().poolStakes().size());
      }

      // Plan 1b/1c: keep the live cert/stake/pool state, per-epoch pool distribution, and
      // pots/rewards current with the followed chain — seeded from the snapshot. This is the source
      // the Praos leadership validation will consume past the snapshot epoch (removing the header
      // monitor's epoch-boundary pause) and the epoch reward engine. Seeding the incremental stake
      // scans the snapshot UTxO once (O(n)); gated to Preview/Preprod (linear epoch schedule, f =
      // 1/20). Defensive: any seeding failure disables the tracker, never the node.
      LedgerStateTracker ledgerStateTracker =
          buildLedgerStateTracker(snapshotStateBytes, snapshotUtxo, network, target.magic());

      // P2P (--ledger-peers): curate the multi-peer follow set from the governor's sources — the
      // --peers roots plus stake-weighted, DNS-resolved ledger-pool relays. The governor selects;
      // the multi-peer follower connects. The selection is wrapped in a supplier so the follow
      // re-samples it periodically (LIVE churn — eclipse resistance): each cycle re-rolls the
      // stake-weighted sample and re-resolves DNS, and snapshot pools that re-register on-chain
      // gain relays (the snapshot reward-state row carries none) and so become selectable.
      java.util.function.Supplier<List<String>> ledgerPeerSupplier = null;
      if (ledgerPeerTarget > 0 && ledgerStateTracker != null) {
        final List<String> roots = peers; // the --peers roots (may be empty)
        final var dns =
            new com.zw3rk.bean.network.protocols.peerselection.SystemDnsResolver();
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
            producerMode ? ownPoolIds(poolKeysDirs, network) : java.util.Set.of();
        ledgerPeerSupplier =
            () ->
                com.zw3rk.bean.node.p2p.GovernorPeerProvider.peers(
                    roots, tracker.ledgerState(), dns, peerTarget, rng, ownPoolIds);
        peers = ledgerPeerSupplier.get(); // seed the initial follow set (also sizes the registry)
        System.out.printf(
            "🌐 governor peer set: %d peers (config roots + ledger pools%s), live churn ON%n",
            peers.size(),
            ownPoolIds.isEmpty() ? "" : ", excluding " + ownPoolIds.size() + " own pool(s)");
      }
      // Sticky follow set (#61): keep ~75% of peers across reconciles so they stay hot and our
      // forged blocks have peers to diffuse to the instant we forge (the orphan cause #60 was a
      // 0-pull block whose peers were all freshly churned/cold); re-roll 25% each cycle for eclipse
      // resistance and to pick up newly-registered relays.
      final java.util.function.Supplier<List<String>> dynamicPeers =
          ledgerPeerSupplier == null
              ? null
              : com.zw3rk.bean.node.p2p.StickyPeers.wrap(
                  ledgerPeerSupplier, ledgerPeerTarget, 0.25);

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
        blockValidator.setGovStateSource(governanceTracker::govState);
        System.err.println("✓ GOV vote validation wired (DisallowedVoters, monitor mode)");
      }

      // master: the composed governance/UTxO/ledger-state sink the follow loop feeds.
      BlockSink followSink =
          composeFollowSink(
              snapshotUtxo, governanceTracker, pvEnactor, govEnactor, ledgerStateTracker, mempool);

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
      LatencyStats latency =
          new LatencyStats(); // realtime-path telemetry (forge/adopt/serve + lag)
      if (producerMode) {
        startBlockProducer(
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
            snapshotQueryState != null ? snapshotQueryState::protocolParametersCbor : null,
            mempool,
            enforceValidation,
            liveEpochNonce, // multi-peer η source; null ⇒ single-peer uses the HeaderMonitor
            // Network-tip source for the caught-up gate: the best tip peers announce (published on
            // liveEpochNonce). Null bridge (single-peer) ⇒ unknown ⇒ the gate stays open
            // (fail-open).
            liveEpochNonce != null ? liveEpochNonce::networkTipSlot : () -> Long.MIN_VALUE,
            latency,
            diffusion,
            running::get);
      }

      // --leadership-ical: emit our pools' leadership schedule from the live state, one file per
      // epoch (leadership-<epoch>.ics beside the --ical path) — the current epoch and the next.
      // Each epoch's η comes from liveEpochNonce (the next epoch's once past the
      // randomness-stabilisation window), and σ from the ledger tracker's self-frozen mark — so the
      // running node writes the schedules directly (no Mithril snapshot at the prior epoch needed).
      // A virtual thread polls until both epochs' inputs are available and re-emits when the epoch
      // advances. Needs the multi-peer η source (liveEpochNonce).
      if (leadershipIcal != null && producerMode && liveEpochNonce != null) {
        Optional<Instant> sysStart = networkSystemStart(target.magic());
        if (sysStart.isEmpty()) {
          System.err.println(
              "--leadership-ical disabled: no system start configured for " + network);
        } else {
          final Path icalOut = leadershipIcal;
          final LiveEpochNonce nonces = liveEpochNonce;
          final LedgerStateTracker tracker = ledgerStateTracker;
          final java.util.List<Path> keyDirs =
              poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
          final EpochSchedule scheduleEpochs = EpochSchedule.forNetwork(network);
          final Instant start = sysStart.get();
          Thread.ofVirtual()
              .name("leadership-ical")
              .start(
                  () -> {
                    long emitted = Long.MIN_VALUE;
                    while (running.get()) {
                      long cur = nonces.currentEpoch();
                      byte[] curEta = cur != Long.MIN_VALUE ? nonces.forEpoch(cur) : null;
                      byte[] nextEta = nonces.nextEpochNonce();
                      if (cur != Long.MIN_VALUE
                          && curEta != null
                          && nextEta != null
                          && cur != emitted
                          && tracker.poolDistributionForEpoch(cur + 1).isPresent()) {
                        try {
                          // One iCalendar per epoch — leadership-<epoch>.ics beside the --ical path
                          // — for the current epoch (full schedule) and the next, each with its own
                          // η.
                          Ratio asc = Ratio.of(1, SLOT_COEFF_INVERSE);
                          LeadershipScheduleEmitter.emit(
                              icalOut.resolveSibling("leadership-" + cur + ".ics"),
                              cur,
                              curEta,
                              keyDirs,
                              tracker,
                              scheduleEpochs,
                              start,
                              asc);
                          LeadershipScheduleEmitter.emit(
                              icalOut.resolveSibling("leadership-" + (cur + 1) + ".ics"),
                              cur + 1,
                              nextEta,
                              keyDirs,
                              tracker,
                              scheduleEpochs,
                              start,
                              asc);
                          emitted = cur;
                        } catch (Exception e) {
                          System.err.println("⚠ leadership-ical emit failed: " + e.getMessage());
                        }
                      }
                      try {
                        Thread.sleep(30_000);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                      }
                    }
                  });
          System.out.printf(
              "📅 --leadership-ical: emitting one schedule per epoch to %s/leadership-<epoch>.ics"
                  + " (current + next, once caught up)%n",
              icalOut.toAbsolutePath().getParent());
        }
      }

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
                          System.out.printf(
                              "🩺 [relay] %s — no registered relay known yet (id %s…)%n",
                              pool, poolId.substring(0, 12));
                          continue;
                        }
                        for (Relay poolRelay : relays) {
                          System.out.println(
                              RelayHealthCheck.probe(
                                      pool,
                                      poolId,
                                      poolRelay,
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

      // The follow loop blocks the main thread until shutdown; the N2C server + tx-diffusion run on
      // virtual threads. The shared mempool links a client submit to N2N diffusion. With a snapshot
      // we catch up from its chain point rather than re-syncing the whole chain from genesis.
      if (!peers.isEmpty()) {
        followMultiPeer(
            peers,
            target,
            network,
            chainDb,
            followSink,
            ledgerStateTracker, // G1b: the live per-epoch σ source for the per-peer validators
            snapshotStateBytes,
            snapshotPoint,
            mempool, // Stage 1: diffuse our chain + mempool over every peer connection
            liveEpochNonce, // multi-peer producer η feed (null when not producing)
            running::get,
            dynamicPeers, // --ledger-peers: re-sample the follow set live (null ⇒ static --peers)
            diffusion);
      } else {
        NodeFollower.follow(
            target.host(),
            target.port(),
            target.magic(),
            chainDb,
            running::get,
            5_000,
            mempool,
            snapshotPoint,
            followSink,
            // CONS-2: the phase-1 block monitor (logs divergences; does not block adoption).
            blockValidator,
            // CONS-1: the Praos header monitor (logs header-validation divergences; never rejects).
            headerMonitor);
      }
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
      BlockSink followSink,
      PoolDistributionSource liveDistribution,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      Mempool mempool,
      LiveEpochNonce liveEpochNonce,
      java.util.function.BooleanSupplier running,
      java.util.function.Supplier<List<String>> dynamicPeers,
      DiffusionObserver diffusion) {
    if (snapshotStateBytes == null) {
      throw new IllegalStateException(
          "--peers requires --snapshot: the per-peer header validators are seeded from the"
              + " snapshot");
    }
    PraosNonces seedNonces = SnapshotLoader.loadNonces(snapshotStateBytes);
    long snapshotEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
    Map<String, Long> seedOcert = SnapshotLoader.loadOcertCounters(snapshotStateBytes);
    PoolDistribution poolDistr = SnapshotLoader.loadPoolDistr(snapshotStateBytes);
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    long stabilityWindow =
        HeaderMonitor.randomnessStabilisationWindow(HeaderMonitor.securityParam(target.magic()));
    java.util.function.Supplier<PeerHeaderValidator> validatorFactory =
        () -> {
          PeerHeaderValidator v =
              PeerHeaderValidator.forSnapshot(
                  seedNonces,
                  snapshotEpoch,
                  seedOcert,
                  snapshotEpoch,
                  poolDistr,
                  epochs,
                  HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
                  stabilityWindow,
                  HeaderMonitor.SLOTS_PER_KES_PERIOD,
                  HeaderMonitor.MAX_KES_EVOLUTIONS,
                  2160);
          v.setLiveDistribution(liveDistribution); // G1b: leadership σ past the snapshot epoch
          return v;
        };
    // Live churn (--ledger-peers) re-selects the followed set periodically; old peer threads drain
    // while new ones start, so the concurrent count briefly exceeds the steady-state target. Give
    // the registry a churn-cycle of headroom so a freshly-selected peer is never refused at the
    // bound (reaping frees a retired peer's slot, so the steady state stays ~peers.size()).
    int maxPeers = dynamicPeers != null ? peers.size() * 2 : peers.size();
    MultiPeerFollower follower =
        new MultiPeerFollower(
            chainDb,
            new ReorgCoordinator(chainDb, followSink),
            new MultiPeerSelection(com.zw3rk.bean.consensus.ChainOrder.conway()),
            validatorFactory,
            maxPeers,
            // Stage 1 diffusion: every peer connection also serves our chain (forged blocks
            // diffuse)
            // and pushes/pulls the shared mempool over the same mux (N2nDuplex via the factory).
            MultiPeerFollower.tcpFactory(
                target.magic(), new ChainDbChainReader(chainDb), mempool, diffusion),
            snapshotPoint,
            5_000);
    // Producer η feed: publish the selected chain's η to the producer after each adoption (the
    // multi-peer equivalent of NodeFollower feeding the HeaderMonitor). No-op when not producing.
    if (liveEpochNonce != null) {
      follower.setLiveEpochNonce(liveEpochNonce);
    }
    if (dynamicPeers != null) {
      long reconcileMillis = 60_000L;
      System.out.printf(
          "⛓⛓ multi-peer follow with bean's own Praos fork choice + LIVE ledger-peer churn "
              + "(re-selecting every %ds; experimental --ledger-peers) + N2N diffusion: "
              + "%d initial peer(s): %s%n",
          reconcileMillis / 1000, peers.size(), peers);
      follower.follow(dynamicPeers, running, reconcileMillis);
    } else {
      System.out.printf(
          "⛓⛓ multi-peer follow over %d peer(s) with bean's own Praos fork choice "
              + "+ N2N block/mempool diffusion (experimental --peers): %s%n",
          peers.size(), peers);
      follower.follow(peers, running);
    }
  }

  /**
   * The genesis system start (midnight UTC) for networks whose slots are 1 second from genesis, so
   * a single linear {@link SlotClock} maps wall-clock time to the absolute slot exactly (TX-4).
   * Empty for mainnet (its Byron era used 20-second slots, so the linear mapping does not hold) and
   * any unknown network — those keep the tip-slot fallback for validity-interval admission.
   */
  private static Optional<Instant> networkSystemStart(long magic) {
    return switch ((int) magic) {
      case 1 ->
          Optional.of(
              LocalDate.of(2022, 6, 21).atStartOfDay(ZoneOffset.UTC).toInstant()); // Preprod
      case 2 ->
          Optional.of(
              LocalDate.of(2022, 10, 25).atStartOfDay(ZoneOffset.UTC).toInstant()); // Preview
      default -> Optional.empty(); // mainnet (Byron offset) / unknown: tip-slot fallback
    };
  }

  /**
   * The decoded snapshot governance seed + the network epoch schedule, assembled once at bootstrap
   * for {@link GovernanceEnactor}. {@code null} if the snapshot's governance state cannot be
   * decoded or the epoch schedule does not match the snapshot (in which case enactment is disabled
   * and the protocol version is still kept current by {@link ProtocolVersionEnactor}).
   */
  private record GovernanceSeed(
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      EpochSchedule epochs,
      long bootstrapEpoch,
      long committeeMinSize) {}

  /** Decode the governance seed, returning {@code null} (and logging) if anything is off. */
  private static GovernanceSeed decodeGovernanceSeed(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint) {
    try {
      SnapshotGovState seed =
          SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      Map<Credential, Optional<Credential>> committeeHotAuthorizations =
          SnapshotGovStateLoader.decodeCommitteeAuthorizations(
              SnapshotLoader.rawVState(snapshotStateBytes));
      long bootstrapEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      long committeeMinSize =
          SnapshotLoader.loadCommitteeMinSize(snapshotQueryState.protocolParametersCbor());
      EpochSchedule epochs = EpochSchedule.forNetwork(network);
      // Self-check the slot→epoch arithmetic against the snapshot; only engage if it matches.
      if (basePoint == null || !epochs.agreesWith(basePoint.slot(), bootstrapEpoch)) {
        System.err.printf(
            "governance enactment disabled: epoch schedule for %s does not match the snapshot"
                + " (slot %s -> epoch %d, expected %d)%n",
            network,
            basePoint == null ? "?" : basePoint.slot(),
            basePoint == null ? -1 : epochs.epochOf(basePoint.slot()),
            bootstrapEpoch);
        return null;
      }
      return new GovernanceSeed(
          seed, committeeHotAuthorizations, epochs, bootstrapEpoch, committeeMinSize);
    } catch (RuntimeException e) {
      System.err.println("governance enactment disabled: failed to decode the snapshot seed: " + e);
      return null;
    }
  }

  /** Whether an env-var value is set to a truthy token (1 / true / yes, case-insensitive). */
  private static boolean isEnvTrue(String value) {
    return value != null
        && (value.equals("1") || value.equalsIgnoreCase("true") || value.equalsIgnoreCase("yes"));
  }

  /** Parse an integer env value, falling back to {@code dflt} when unset/blank/malformed. */
  private static int parseIntEnv(String value, int dflt) {
    if (value == null || value.isBlank()) {
      return dflt;
    }
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      return dflt;
    }
  }

  /**
   * Print the live-metrics one-line summary every 10s on a virtual thread until shutdown (the
   * throttled live-performance view that augments the per-block follow log). Only started when
   * {@code --metrics-port} is set.
   */
  private static void startSummaryLoop(
      LiveMetrics metrics, java.util.function.BooleanSupplier running) {
    Thread.ofVirtual()
        .name("perf-summary")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(10_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                LiveMetrics.Snapshot s = metrics.snapshot();
                if (s.adoptedCount() > 0) {
                  System.out.println(MetricsServer.summaryLine(s));
                }
              }
            });
  }

  /**
   * Compose the {@link BlockSink} the follow loop feeds: the live UTxO ({@code SnapshotUtxo}), the
   * mmap-backed LedgerDb (when present), the governance tracker (increment 6a), the
   * protocol-version enactor (step 3), and the epoch-boundary governance enactor (the trigger).
   * Returns {@code null} in the M1 persist-only mode (no snapshot UTxO), preserving the prior
   * behaviour.
   *
   * <p>Sink order matters: the governance tracker folds a block's votes <em>before</em> the enactor
   * runs at a boundary, and the enactor's full enactment precedes the protocol-version enactor's
   * redundant version bump (both idempotent on the protocol-version field).
   */
  /**
   * Start the G7 block producer(s) (--producer): one per {@code poolKeysDirs} entry (default a
   * single {@code wallet/<network>}). Each loads its own pool keys, wires its own live σ from the
   * ledger-state tracker (by its pool id), and forges on the <b>shared</b> ChainDb with the
   * <b>shared</b> live η maintained across epochs. Multi-pool is safe on one ChainDb: {@link
   * ChainDb#addBlock} is synchronized and links on the tip, so if two pools lead the same slot only
   * one append wins and the other's forge returns empty ("tip moved under us"). Each block's body
   * is drawn from the shared mempool (a tx submitted over N2C/N2N is forged into the next bean
   * block, then drained so it is not re-forged). Defensive: any one pool's setup failure disables
   * only that pool, never the others nor the node.
   *
   * <p><b>G3 enforce-prep (validate-before-forge).</b> Before each slot, the producer consults the
   * header monitor: if bean's Praos header validation rejected the current ChainDb tip, the
   * producer either logs an advisory and forges anyway (monitor — the default, so a still-imperfect
   * validator cannot stall production) or, when {@code enforce} is set, refuses to build on that
   * tip. The hard skip is gated on {@code enforce} (== --enforce-validation) precisely because a
   * false divergence would otherwise waste a legitimate leader slot — flip it only after a
   * divergence-clean soak.
   */
  /**
   * Our own pools' ids (hex Blake2b-224 of each cold verification key), to exclude from the
   * ledger-peer sample so we never dial our own registered relay (a tunnel self-loop). Mirrors the
   * producer's key-dir resolution: the {@code --pool-keys} dirs, or {@code wallet/<network>}
   * default. A key dir that fails to load is skipped (no exclusion for it) rather than aborting the
   * follow.
   */
  private static java.util.Set<String> ownPoolIds(
      java.util.List<Path> poolKeysDirs, String network) {
    java.util.List<Path> keyDirs =
        poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
    java.util.Set<String> ids = new java.util.HashSet<>();
    for (Path d : keyDirs) {
      try {
        ids.add(
            HexFormat.of().formatHex(Blake2b.hash224(PoolKeys.loadFrom(d).coldVerificationKey())));
      } catch (Exception e) {
        System.err.println(
            "⚠ could not load pool id from " + d + " for self-exclusion: " + e.getMessage());
      }
    }
    return ids;
  }

  private static void startBlockProducer(
      java.util.List<Path> poolKeysDirs,
      int protocolMajorArg,
      String network,
      NetworkTarget target,
      ChainDb chainDb,
      LedgerStateTracker tracker,
      HeaderMonitor headerMonitor,
      byte[] snapshotStateBytes,
      java.util.function.Supplier<byte[]> servedPParams,
      Mempool mempool,
      boolean enforce,
      BlockProducer.FollowEpochNonce overrideEpochNonce,
      java.util.function.LongSupplier networkTipSlot,
      LatencyStats latency,
      DiffusionTracker diffusion,
      java.util.function.BooleanSupplier running) {
    java.util.List<Path> keyDirs =
        poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
    // The forge major. We don't NEED --protocol-major: bean knows the network's ENACTED version —
    // idx 12 of the served pparams, which the snapshot carries (from a certified Mithril snapshot,
    // so it is the real enacted value, NOT a header's higher SIGNALLED version). So with no
    // override
    // we DETECT it from the snapshot's enacted pparams. The --protocol-major arg stays as an
    // explicit
    // override (devnet / a deliberate signalling vote); the devnet default is the last resort.
    //
    // LIMITATION (hard forks): this reads the enacted major ONCE, at producer start. A hard fork
    // that ENACTS while bean is producing (enacted N→N+1 at an epoch boundary) is NOT tracked here
    // —
    // bean would keep stamping N. Two follow-ons make it hard-fork-safe: (1) read the major LIVE
    // per
    // forge from the served pparams the ProtocolVersionEnactor keeps current (an intra-era bump
    // like
    // PV11→PV12 is then handled — same Conway block format, just the version field), and (2) REFUSE
    // to forge once the enacted major exceeds bean's implemented era/version (a NEW-era fork, e.g.
    // Conway→Dijkstra, changes the block format — bean cannot produce valid blocks for an era it
    // does not implement and must stop, not stamp a version it cannot honour).
    int protocolMajor;
    if (protocolMajorArg >= 0) {
      protocolMajor = protocolMajorArg;
    } else if (snapshotStateBytes != null) {
      protocolMajor =
          (int)
              Enact.protocolVersionOf(SnapshotLoader.rawProtocolParams(snapshotStateBytes)).major();
      System.out.printf(
          "⚒️  --producer: forge protocol major %d detected from the snapshot's enacted pparams"
              + " (not tracked across a mid-run hard-fork enactment — see comment)%n",
          protocolMajor);
    } else {
      protocolMajor = ForgeServeMain.forgeProtocolMajor();
    }
    Optional<Instant> systemStart = networkSystemStart(target.magic());
    if (systemStart.isEmpty()) {
      System.err.println("--producer disabled: no system start configured for " + network);
      return;
    }
    // Caught-up gate: map wall-clock → current slot (Shelley/Praos 1s slots) to clamp the announced
    // network tip, so a peer cannot suppress forging with a future-slot tip (see ForgeSyncGate).
    SlotClock forgeSlotClock = new SlotClock(systemStart.get(), Duration.ofSeconds(1));
    // First-class realtime telemetry: every 30s, log the windowed latencies (forge/adopt/serve)
    // recorded into `latency`, plus the live tip lag — how many slots our adopted tip trails
    // wall-clock and the network's best-announced tip. A growing lag is "we're falling behind";
    // forge latency near 0 + small lag is "on the fast path". One virtual thread, ends with the
    // node.
    Thread.ofVirtual()
        .name("latency-reporter")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(30_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                long wall = forgeSlotClock.currentSlot(Clock.systemUTC());
                long tip = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
                long net = networkTipSlot.getAsLong();
                String stats = latency.drainAndFormat();
                System.out.printf(
                    "📊 lat[30s] %s | tip %d (behind wall-clock %ds, network %s)%n",
                    stats.isEmpty() ? "(no samples)" : stats,
                    tip,
                    tip < 0 ? -1 : wall - tip,
                    net < 0 ? "?" : Long.toString(Math.max(0, net - tip)));
                // Accumulated (lifetime) forge distribution — forges are minutes/hours apart, so
                // the
                // 30s window above never shows a distribution. Printed only once any forge has
                // fired.
                String forgeDist = latency.formatLifetime("forge");
                if (!forgeDist.isEmpty()) {
                  System.out.printf("📈 forge[life] %s%n", forgeDist);
                }
              }
            });
    // Shared across all pools: the FOLLOW's live, network-matching η (G1a-verified), not a
    // self-evolved one — correct across epoch boundaries on a multi-producer chain. On the
    // single-peer path the HeaderMonitor maintains η from every followed block; return it only when
    // the follow is at the slot's epoch (it lags the tip by seconds at a boundary), else null ⇒ the
    // producer skips that slot. The MULTI-PEER path supplies overrideEpochNonce instead — the same
    // network η, published from the selected chain's winning validator (the monitor is not fed
    // there; see LiveEpochNonce). A null override + null monitor ⇒ self-maintained η (sole-producer
    // devnet only — it folds just our own blocks, so it forks on a multi-producer chain).
    BlockProducer.FollowEpochNonce followEpochNonce =
        overrideEpochNonce != null
            ? overrideEpochNonce
            : (headerMonitor == null
                ? null
                : epoch ->
                    headerMonitor.currentEpoch() == epoch ? headerMonitor.liveEpochNonce() : null);
    // G3 enforce-prep: gate forging on the current tip being one bean's header validation accepted.
    // Shared across pools (it depends only on the tip + the monitor). Logs once per divergent tip
    // (throttled by hash). In enforce mode it returns false ⇒ the producer skips the slot rather
    // than building on an illegitimate tip; in monitor mode it warns but returns true (a still-
    // imperfect validator must not stall production — the hard skip waits on a clean soak).
    java.util.concurrent.atomic.AtomicReference<String> warnedDivergentTip =
        new java.util.concurrent.atomic.AtomicReference<>("");
    java.util.concurrent.atomic.AtomicBoolean warnedTooOld =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.concurrent.atomic.AtomicLong lastSyncWarnSlot =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    java.util.function.BooleanSupplier mayForge =
        () -> {
          // Caught-up gate (make forging always up-to-date): lead only when bean's adopted tip is
          // level with the network. networkTipSlot is the best a peer announced; clamp it to the
          // wall-clock slot so a future-slot lie can't suppress us, and an unknown tip never blocks
          // (fail-open). Forging on a lagging tip is a born-orphan that loses fork choice — the
          // re-fold catch-up orphans. Policy + cases in ForgeSyncGate / ForgeSyncGateTest.
          long wallClockSlot = forgeSlotClock.currentSlot(Clock.systemUTC());
          long netTip = Math.min(networkTipSlot.getAsLong(), wallClockSlot);
          long beanTip = chainDb.tip().map(b -> b.slotNo()).orElse(Long.MIN_VALUE);
          if (!ForgeSyncGate.caughtUp(beanTip, netTip, ForgeSyncGate.MAX_SLOTS_BEHIND)) {
            long w = lastSyncWarnSlot.get();
            if (wallClockSlot - w >= 30 && lastSyncWarnSlot.compareAndSet(w, wallClockSlot)) {
              System.err.printf(
                  "⚒️  not leading slot %d: %d slots behind the network tip (bean %d, network %d) —"
                      + " catching up before forging%n",
                  wallClockSlot, netTip - beanTip, beanTip, netTip);
            }
            return false;
          }
          // Hard-fork safety (new-era refuse): stop forging once the ENACTED protocol major exceeds
          // the version bean implements. A new-era fork (e.g. Conway→Dijkstra) changes the block
          // format/rules, so bean cannot produce a valid block for it — it must refuse, not stamp a
          // version it can't honour. Reads the LIVE served pparams (governance-enacted, now
          // signalling-clean — see ProtocolVersionEnactor), never a header's signalled major.
          if (servedPParams != null) {
            long enactedMajor = Enact.protocolVersionOf(servedPParams.get()).major();
            if (enactedMajor > HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR) {
              if (warnedTooOld.compareAndSet(false, true)) {
                System.err.printf(
                    "⚒️  not forging: enacted protocol major %d exceeds bean's supported %d — bean"
                        + " is too old for this era; upgrade bean (refusing rather than forging"
                        + " invalid blocks)%n",
                    enactedMajor, HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR);
              }
              return false;
            }
          }
          if (headerMonitor == null) {
            return true; // no header monitor (e.g. the --peers path) ⇒ no tip verdict to consult
          }
          var tip = chainDb.tip();
          if (tip.isEmpty() || !headerMonitor.headerDiverged(tip.get().hash())) {
            return true;
          }
          String hx = HexFormat.of().formatHex(tip.get().hash());
          boolean firstWarn = !hx.equals(warnedDivergentTip.getAndSet(hx));
          if (enforce) {
            if (firstWarn) {
              System.err.printf(
                  "⚒️  not forging: tip %s… failed bean's header validation (enforce)%n",
                  hx.substring(0, Math.min(16, hx.length())));
            }
            return false;
          }
          if (firstWarn) {
            System.err.printf(
                "⚒️  WARNING: forging on tip %s… that bean's header validation flagged"
                    + " (monitor mode; --enforce-validation to skip such tips)%n",
                hx.substring(0, Math.min(16, hx.length())));
          }
          return true;
        };
    int started = 0;
    java.util.List<String> watchedPools = new java.util.ArrayList<>(); // σ-drift monitor (#35)
    for (Path keysDir : keyDirs) {
      try {
        PoolKeys keys = PoolKeys.loadFrom(keysDir);
        String beanPoolId = HexFormat.of().formatHex(Blake2b.hash224(keys.coldVerificationKey()));
        watchedPools.add(beanPoolId);
        // This pool's live relative stake σ for an epoch, from the maintained pool distribution
        // (σ = 0 ⇒ no stake yet ⇒ leads nothing — correct before stake activation).
        // Memoized per epoch (#58): σ comes from the epoch's FROZEN stake snapshot, so it is
        // epoch-invariant, yet leadership is checked every slot — the un-cached
        // poolDistributionForEpoch re-aggregates ~649 pools each call (measured ~58 ms, ~48 % of
        // forge latency). One compute per epoch per pool instead of ~86 400.
        //
        // Correctness at the catch-up edge: while the ledger lags the wall-clock slot (e.g. just
        // after a restart), a query for a not-yet-reached epoch returns an EMPTY distribution. We
        // return null there so the memoizer does NOT cache that transient miss — otherwise the
        // epoch would be poisoned with σ=0 and bean would not forge once it caught up. A present
        // distribution with bean absent is a genuine 0 and IS cached.
        java.util.function.LongFunction<Ratio> memoizedSigma =
            EpochMemoizer.memoize(
                epoch -> {
                  java.util.Optional<com.zw3rk.bean.ledger.conway.PoolDistribution> pd =
                      tracker.poolDistributionForEpoch(epoch);
                  if (pd.isEmpty()) {
                    return null; // not available yet — recompute next slot, never memoize a miss
                  }
                  return pd.get().pools().stream()
                      .filter(p -> HexFormat.of().formatHex(p.poolId()).equals(beanPoolId))
                      .findFirst()
                      .map(p -> Ratio.of(p.stakeNumerator(), p.stakeDenominator()))
                      .orElse(Ratio.ZERO); // present but bean absent ⇒ genuine 0, safe to cache
                });
        java.util.function.LongFunction<Ratio> sigmaForEpoch =
            epoch -> {
              Ratio r = memoizedSigma.apply(epoch);
              return r != null ? r : Ratio.ZERO;
            };
        // Q2 non-empty blocks: draw the body from the shared mempool. The supplier snapshots the
        // mempool for this forge tick (capturing exactly the txs it returns); onForged then drains
        // that captured set after the block is appended, so a tx submitted over N2C/N2N is forged
        // once and not re-forged. Per-pool capture ref ⇒ each pool drains only what it forged; the
        // shared mempool is also pruned by the follower on adoption of others' blocks.
        java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedBody =
            new java.util.concurrent.atomic.AtomicReference<>(List.of());
        java.util.function.Supplier<List<com.zw3rk.bean.ledger.conway.RawTx>> pendingTxs =
            () -> {
              List<Mempool.Tx> snapshot = mempool.snapshot();
              capturedBody.set(snapshot);
              return snapshot.stream().flatMap(t -> t.toRawTx().stream()).toList();
            };
        java.util.function.Consumer<com.zw3rk.bean.consensus.ForgeLoop.Forged> onForged =
            forged -> {
              // Diffusion timing: start tracking this block's fan-out the instant it's forged, so
              // the serve paths can attribute announce/pull deltas against its forge instant.
              diffusion.register(forged.hash(), forged.slot(), forged.blockNo());
              List<Mempool.Tx> included = capturedBody.get();
              if (!included.isEmpty()) {
                mempool.remove(included.stream().map(t -> t.transaction().txId()).toList());
                System.out.printf(
                    "⚒️  block %d carried %d tx(s)%n", forged.blockNo(), included.size());
              }
            };
        ProducerService.start(
            chainDb,
            keys,
            EpochSchedule.forNetwork(network),
            new SlotClock(systemStart.get(), Duration.ofSeconds(1)),
            HeaderMonitor.SLOTS_PER_KES_PERIOD,
            HeaderMonitor.MAX_KES_EVOLUTIONS,
            protocolMajor,
            SnapshotLoader.loadNonces(snapshotStateBytes),
            SnapshotLoader.loadEpoch(snapshotStateBytes),
            HeaderMonitor.randomnessStabilisationWindow(
                HeaderMonitor.securityParam(target.magic())),
            HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
            pendingTxs,
            onForged,
            sigmaForEpoch,
            followEpochNonce,
            mayForge,
            latency,
            running);
        System.out.printf(
            "⚒️  --producer: forging as the pool in %s (id %s…, protocol major %d)%n",
            keysDir, beanPoolId.substring(0, Math.min(16, beanPoolId.length())), protocolMajor);
        started++;
      } catch (Exception e) {
        System.err.println("--producer: pool in " + keysDir + " disabled: " + e);
      }
    }
    if (started == 0) {
      System.err.println("--producer disabled: no pools could be started");
    } else if (started > 1) {
      System.out.printf("⚒️  --producer: %d pools forging on the shared chain%n", started);
    }
    startSigmaDriftMonitor(tracker, chainDb, watchedPools, running);
  }

  /**
   * σ-drift monitor (#35): a virtual-thread heartbeat that, every 10 s, reads each watched pool's
   * <em>live</em> delegated stake from the tracker and logs a {@code DROP} the moment it falls —
   * the follow-path event that (a freeze later) becomes a σ=0 leadership miss. Cross-referenced
   * with the {@code [reorg] rollback depth=…} lines, a DROP pins the exact reorg that mis-applied a
   * delegation under the multi-peer adoption (the path the offline replay harness proved correct
   * for strict forward + clean rollback, so the bug is a live transient-fork interaction). Pure
   * observation — never mutates state.
   */
  private static void startSigmaDriftMonitor(
      LedgerStateTracker tracker,
      ChainDb chainDb,
      java.util.List<String> watchedPools,
      java.util.function.BooleanSupplier running) {
    if (tracker == null || watchedPools.isEmpty()) {
      return;
    }
    Thread.ofVirtual()
        .name("sigma-drift-monitor")
        .start(
            () -> {
              java.util.Map<String, Long> last = new java.util.HashMap<>();
              long ticks = 0;
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(10_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                long tipSlot = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
                boolean fullDump = (ticks++ % 30) == 0; // a full per-pool heartbeat every ~5 min
                for (String pid : watchedPools) {
                  long stake = tracker.liveDelegatedStake(pid);
                  int cnt = tracker.liveDelegatorCount(pid);
                  boolean reg = tracker.isPoolRegistered(pid);
                  String tag = pid.substring(0, Math.min(12, pid.length()));
                  Long prev = last.put(pid, stake);
                  if (prev != null && stake < prev) {
                    System.out.printf(
                        "[σ-watch] DROP pool %s… live stake %d → %d (delegators=%d, registered=%b)"
                            + " at tip slot %d%n",
                        tag, prev, stake, cnt, reg, tipSlot);
                  }
                  // The σ=0 symptom is delegated stake present but VRF key absent (distributionOf
                  // drops such a pool). Log it the moment it holds — the precise root-cause signal.
                  if (stake > 0 && !reg) {
                    System.out.printf(
                        "[σ-watch] UNREGISTERED pool %s… liveStake=%d (delegators=%d) but NO VRF"
                            + " key → σ=0 at tip slot %d%n",
                        tag, stake, cnt, tipSlot);
                  }
                  if (fullDump) {
                    System.out.printf(
                        "[σ-watch] pool %s… liveStake=%d delegators=%d registered=%b (tip %d)%n",
                        tag, stake, cnt, reg, tipSlot);
                  }
                }
              }
            });
  }

  private static BlockSink composeFollowSink(
      SnapshotUtxo utxo,
      GovernanceTracker governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      LedgerStateTracker ledgerState,
      Mempool mempool) {
    if (utxo == null) {
      return null; // persist-only: no stateful sink
    }
    java.util.List<BlockSink> sinks = new java.util.ArrayList<>();
    sinks.add(utxo);
    // Keep the shared mempool consistent with adopted blocks (drop confirmed/now-invalid txs).
    // Ordered right after the UTxO sink so its revalidate sees this block's spends — without it the
    // mempool accumulates already-on-chain txs and the forge produces invalid (orphaned) blocks.
    if (mempool != null) {
      sinks.add(new MempoolPruneBlockSink(mempool));
    }
    if (governance != null) {
      sinks.add(governance);
    }
    if (govEnactor != null) {
      sinks.add(govEnactor);
    }
    if (pvEnactor != null) {
      sinks.add(pvEnactor);
    }
    if (ledgerState != null) {
      sinks.add(ledgerState);
    }
    return sinks.size() == 1 ? sinks.get(0) : new CompositeBlockSink(sinks);
  }

  /**
   * Build + seed the live ledger-state tracker (plan 1b/1c) from the bootstrap snapshot, or {@code
   * null} when there is no snapshot or the network is outside the Preview/Preprod gate (a linear
   * epoch schedule with f = 1/20). Seeds the mark/set/go snapshots + per-pool VRF keys (the
   * per-epoch distribution), the pots, reward params, pool parameters, previous-epoch block counts
   * and reward balances, and the incremental stake from the snapshot UTxO (a one-time O(n) scan).
   * Defensive: a seeding failure logs and returns {@code null} rather than stalling startup.
   */
  // Package-private (not private) so the σ-drift replay harness (BeanSigmaDriftReplayIT) seeds a
  // tracker byte-for-byte as production does, then replays real blocks through it.
  static LedgerStateTracker buildLedgerStateTracker(
      byte[] snapshotStateBytes, SnapshotUtxo snapshotUtxo, String network, long magic) {
    if (snapshotStateBytes == null || snapshotUtxo == null || networkSystemStart(magic).isEmpty()) {
      return null;
    }
    try {
      EpochSchedule epochs = EpochSchedule.forNetwork(network);
      long snapshotEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      LedgerState ls = new LedgerState();
      ls.seedSnapshots(
          SnapshotLoader.loadStakeSnapshot(snapshotStateBytes, 0),
          SnapshotLoader.loadStakeSnapshot(snapshotStateBytes, 1),
          SnapshotLoader.loadStakeSnapshot(snapshotStateBytes, 2),
          snapshotEpoch);
      ls.seedPoolVrf(SnapshotLoader.loadPoolDistr(snapshotStateBytes));
      // σ-drift #35: also seed the VRF key of every registered pool (full psStakePools), not just
      // those with active stake in nesPd — so a pool registered with zero stake at the snapshot
      // epoch still leads once it gains delegated stake, without depending on a followed
      // re-registration the multi-peer follow can drop.
      ls.seedPoolVrfKeys(SnapshotLoader.loadStakePoolVrfKeys(snapshotStateBytes));
      // The reward calculation uses the go snapshot (index 2) — stake + pool params,
      // snapshot-format.md.
      ls.seedPoolParams(SnapshotLoader.loadPoolParameters(snapshotStateBytes, 2));
      // P2P: seed the currently-registered pools' relays (psStakePools) for ledger-peer discovery.
      // Isolated — a relay-decode hiccup degrades peer discovery only, never the consensus tracker
      // (relays are best-effort: a bad address just yields a dropped peer).
      try {
        ls.seedPoolRelays(SnapshotLoader.loadStakePoolParams(snapshotStateBytes));
      } catch (RuntimeException e) {
        System.err.println("ledger-peer relays unavailable (peer discovery degraded): " + e);
      }
      ls.seedPots(SnapshotLoader.loadPots(snapshotStateBytes));
      ls.seedRewardParams(SnapshotLoader.loadRewardParams(snapshotStateBytes));
      ls.seedBlocksPrevEpoch(SnapshotLoader.loadBlocks(snapshotStateBytes, true));
      // Seed nesBcur too: the snapshot sits near the end of its epoch, so it already holds almost
      // the
      // whole epoch's per-pool blocks. The live follow then continues counting from the snapshot
      // point, reaching the full epoch count. Without this, the first boundary rotation carries an
      // (almost) empty count into the reward calc two epochs out, under-crediting the pools that
      // made
      // the discarded blocks — a per-pool deficit that drifts σ low (BlockCountSeedDriftIT).
      ls.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(snapshotStateBytes, false));
      java.util.Map<Credential, Long> rewardBalances = new java.util.HashMap<>();
      // Seed the live delegation map too (cred → pool): freezeLiveSnapshot iterates it to build the
      // self-frozen σ for every epoch past snapshot+1. Without it the producer leads nothing from
      // epoch+2 on (the self-frozen mark is empty). Same loadAccounts pass as the reward balances.
      java.util.Map<Credential, byte[]> delegations = new java.util.HashMap<>();
      SnapshotLoader.loadAccounts(snapshotStateBytes)
          .forEach(
              (cred, account) -> {
                rewardBalances.put(cred, account.rewards());
                if (account.poolDelegation() != null) {
                  delegations.put(cred, account.poolDelegation());
                }
              });
      ls.seedRewards(rewardBalances);
      ls.seedDelegations(delegations);
      snapshotUtxo.forEachLiveOutput(ls::seedUtxo); // incremental stake: one-time O(n) UTxO scan
      System.out.printf("📊 live ledger-state tracker seeded at epoch %d%n", snapshotEpoch);
      return new LedgerStateTracker(
          ls, epochs, SLOT_COEFF_INVERSE, epochs.shelleyEpochLength(), MAX_LOVELACE_SUPPLY);
    } catch (RuntimeException e) {
      System.err.println("live ledger-state tracker disabled: " + e);
      return null;
    }
  }
}
