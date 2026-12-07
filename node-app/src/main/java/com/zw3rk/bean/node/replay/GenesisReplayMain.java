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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.diagnostics.phase2.EpochCostModelTable;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import com.zw3rk.bean.node.mithril.history.StreamedChunkWindow;
import com.zw3rk.bean.node.sync.ValidationTimers;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Drive the from-genesis validating replay ({@link MultiEraReplay}) over a local ImmutableDB
 * (genesis-sync goal #5) — the runnable tool behind {@code make genesis-replay}. Seeds the Byron
 * AVVM genesis UTxO, then replays chunks in chain order, validating vkey witnesses and ADA value
 * conservation while carrying the UTxO across the Byron→Shelley boundary and on through the segwit
 * eras, reporting progress, throughput, and any violation.
 *
 * <pre>
 *   --immutable &lt;dir&gt;        the ImmutableDB chunk directory (…/db/immutable)
 *   --byron-genesis &lt;file&gt;   byron-genesis.json (its avvmDistr/nonAvvmBalances seed the UTxO)
 *   --chunks &lt;N&gt;             stop after chunk N-1 (default: all chunks)
 *   --key-deposit &lt;n&gt;        protocol stake-key deposit (default 2_000_000, mainnet)
 *   --pool-deposit &lt;n&gt;       protocol pool deposit (default 500_000_000, mainnet)
 *   --progress &lt;N&gt;           print a progress line every N chunks (default 100)
 *   --phase2                 also cross-check Conway phase-2 (Plutus) validity vs is_valid
 *   --lsdh                   also judge each tx's script_data_hash (WS74); implies --phase2
 *   --lsdh-only              as --lsdh, without evaluating any script
 *   --conway-snapshot &lt;dir&gt;  a Conway snapshot dir (its state seeds the deployed V3 cost model)
 *   --network &lt;net&gt;          mainnet|preprod|preview — the SlotTime for the ScriptContext interval
 *   --requires-network-magic &lt;RequiresNoMagic|RequiresMagic&gt;  the node configuration's setting,
 *                            for the Byron network-magic check (default: the known network's,
 *                            else not known; see ByronTxRules)
 * </pre>
 *
 * <p><b>Streaming chunk source.</b> {@code --mithril-stream} replaces {@code --immutable}: the
 * chunks {@code 0..N} come from the Mithril CDN, each verified against the certified digest list
 * (all three files of every immutable chunk, exactly as the history decode scan does), through a
 * bounded on-disk window, and are deleted once replayed. The replay sees the same bytes as from an
 * ImmutableDB directory; only a host with a small disk is needed. See {@link
 * com.zw3rk.bean.node.mithril.history.StreamedChunkWindow}.
 *
 * <pre>
 *   --mithril-stream            stream chunks from the Mithril CDN (needs --network; no --immutable)
 *   --to-chunk &lt;N&gt;             last chunk, inclusive (default: the digest list's last)
 *   --window &lt;n&gt;               chunks in flight or spooled ahead of the replay (default 64)
 *   --fetch-threads &lt;n&gt;        parallel archive fetches (default 4, at most --window; each holds ~3 chunk copies in heap)
 *   --stream-work-dir &lt;dir&gt;    where verified chunks wait (default: &lt;java.io.tmpdir&gt;/genesis-replay-stream)
 *   --fetch-retry-minutes &lt;n&gt;  retry one chunk's network failure for up to n minutes (default 30)
 *   --digests-file &lt;file&gt; | --digests-url &lt;url&gt;   the certified digest list (default: the network's
 *                              public aggregator)
 *   --cdn-template &lt;url&gt;       archive URL template with {immutable_file_number} (default: public CDN)
 *   --aggregator &lt;url&gt;         the aggregator that certifies the list (default: public)
 * </pre>
 *
 * {@code --chunks N} still caps the replay at chunks {@code 0..N-1} in either mode. The Byron
 * genesis (and the other genesis files) may be gzip-compressed ({@code .gz}).
 *
 * <p>Exits non-zero if any dangling input, witness violation, or conservation violation is seen —
 * so it doubles as a from-genesis validation gate. With {@code --phase2} it additionally re-checks
 * every Conway script-bearing tx's phase-2 validity against the chain's {@code is_valid} flag
 * (ADR-0027, Incr 1; see {@link Phase2GenesisSoak}) and exits non-zero on a <b>dangerous</b>
 * divergence (bean VALID where the chain rejected — the enforce-safety property).
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by its own {@code main()}
 * only. Its output is a replay report — a <b>harness result, not consensus evidence</b>: the node
 * never consults it to accept, reject, forge or serve anything, and a divergence here cannot by
 * itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class GenesisReplayMain {

  private static final System.Logger LOG = System.getLogger(GenesisReplayMain.class.getName());

  private GenesisReplayMain() {}

  /**
   * The refusal message when {@code --phase2} runs from a per-epoch cost-model source (EXACT table
   * or CHAIN-DERIVED fold) on a network with no vendored enacted-PV schedule, else {@code null}.
   * Package-visible for the fail-closed regression.
   */
  static String phase2Refusal(boolean phase2, String network, boolean perEpochCostSource) {
    if (!phase2 || !perEpochCostSource || EnactedProtocolVersion.forNetwork(network) != null) {
      return null;
    }
    return EnactedProtocolVersion.refusalMessage(network);
  }

  /**
   * The gate's fold. The pool deposit is known (never -1): with it unknown the value rule exempts
   * every pool-registration transaction from conservation (ZD209).
   */
  static MultiEraReplay newReplay(long keyDeposit, long poolDeposit) {
    // Pre-size the UTxO map for the mainnet tip (~12M live entries) to avoid resizes.
    return new MultiEraReplay(keyDeposit, poolDeposit, 16_000_000);
  }

  private static void usage() {
    LOG.log(
        System.Logger.Level.WARNING,
        "usage: GenesisReplayMain (--immutable <dir> | --mithril-stream --network <net>"
            + " [--to-chunk N --window N --fetch-threads N --stream-work-dir <dir>])"
            + " --byron-genesis <file>"
            + " [--chunks N] [--key-deposit n] [--pool-deposit n] [--progress N]"
            + " [--phase2 --network <net>"
            + " (--shelley-genesis <f> --alonzo-genesis <f> --conway-genesis <f> [--conway-pv N]"
            + " | --conway-snapshot <dir>)]");
  }

  /** The value of the flag before index {@code i}; a trailing flag is a usage error (AD70). */
  private static String value(String[] args, int i) {
    if (i >= args.length) {
      throw new IllegalArgumentException("missing value for " + args[args.length - 1]);
    }
    return args[i];
  }

  public static void main(String[] args) throws Exception {
    Path immutable = null;
    Path byronGenesis = null;
    Path dumpUtxo = null;
    int maxChunks = Integer.MAX_VALUE;
    long keyDeposit = 2_000_000L;
    long poolDeposit = GenesisFoldSeed.MAINNET_POOL_DEPOSIT;
    int progressEvery = 100;
    boolean phase2 = false;
    boolean lsdh = false; // WS74: judge every phase-2-era tx's script_data_hash (L-SDH)
    boolean lsdhOnly = false; // WS74: --lsdh without evaluating any script
    Path conwaySnapshot = null;
    String network = null;
    Path shelleyGenesis = null;
    Path alonzoGenesis = null;
    Path conwayGenesis = null;
    long conwayProtocolMajor = 10; // deployed-Conway PV at the Conway boundary (override per net)
    boolean mithrilStream = false;
    long toChunk = -1;
    int window = 64;
    int fetchThreads = 4;
    Path streamWorkDir = null;
    int fetchRetryMinutes = 30;
    Path digestsFile = null;
    String digestsUrl = null;
    String cdnTemplate = null;
    String aggregator = null;
    // Unjudged outcomes are reported beside dangerous and fail the run only above this max.
    // The default never fails a run on unjudged alone.
    long unjudgedMax = Long.MAX_VALUE;
    com.zw3rk.bean.ledger.byron.ByronTxRules.NetworkMagicSetting networkMagic = null;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--immutable" -> immutable = Path.of(value(args, ++i));
          case "--byron-genesis" -> byronGenesis = Path.of(value(args, ++i));
          case "--dump-utxo" -> dumpUtxo = Path.of(value(args, ++i));
          case "--chunks" -> maxChunks = Integer.parseInt(value(args, ++i));
          case "--key-deposit" -> keyDeposit = Long.parseLong(value(args, ++i));
          case "--pool-deposit" -> poolDeposit = Long.parseLong(value(args, ++i));
          case "--progress" -> progressEvery = Integer.parseInt(value(args, ++i));
          case "--phase2" -> phase2 = true;
          case "--lsdh" -> {
            phase2 = true;
            lsdh = true;
          }
          case "--lsdh-only" -> {
            phase2 = true;
            lsdh = true;
            lsdhOnly = true;
          }
          case "--conway-snapshot" -> conwaySnapshot = Path.of(value(args, ++i));
          case "--network" -> network = value(args, ++i);
          case "--shelley-genesis" -> shelleyGenesis = Path.of(value(args, ++i));
          case "--alonzo-genesis" -> alonzoGenesis = Path.of(value(args, ++i));
          case "--conway-genesis" -> conwayGenesis = Path.of(value(args, ++i));
          case "--conway-pv" -> conwayProtocolMajor = Long.parseLong(value(args, ++i));
          case "--mithril-stream" -> mithrilStream = true;
          case "--to-chunk" -> toChunk = Long.parseLong(value(args, ++i));
          case "--window" -> window = Integer.parseInt(value(args, ++i));
          case "--fetch-threads" -> fetchThreads = Integer.parseInt(value(args, ++i));
          case "--stream-work-dir" -> streamWorkDir = Path.of(value(args, ++i));
          case "--fetch-retry-minutes" -> fetchRetryMinutes = Integer.parseInt(value(args, ++i));
          case "--digests-file" -> digestsFile = Path.of(value(args, ++i));
          case "--digests-url" -> digestsUrl = value(args, ++i);
          case "--cdn-template" -> cdnTemplate = value(args, ++i);
          case "--aggregator" -> aggregator = value(args, ++i);
          case "--unjudged-max" -> unjudgedMax = Long.parseLong(value(args, ++i));
          case "--requires-network-magic" -> networkMagic = networkMagicSetting(value(args, ++i));
          default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
        }
      }
    } catch (IllegalArgumentException e) {
      // AD70: a dangling flag, a non-numeric value or an unknown flag is the usage error (exit 2).
      System.err.println("error: " + e.getMessage());
      usage();
      System.exit(2);
      return;
    }
    if (mithrilStream && (immutable != null || network == null)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "--mithril-stream replaces --immutable and needs --network <mainnet|preprod|preview>");
      System.exit(2);
      return;
    }
    if (mithrilStream && Boolean.getBoolean("cardano.bean.replay.offheap")) {
      LOG.log(
          System.Logger.Level.WARNING,
          "--mithril-stream does not support -Dcardano.bean.replay.offheap=true");
      System.exit(2);
      return;
    }
    if ((immutable == null && !mithrilStream) || byronGenesis == null) {
      usage();
      System.exit(2);
      return;
    }
    // --phase2 needs a cost-model source, in priority order: the EXACT vendored per-epoch table for
    // the network (ADR-0027 G2.5/G4 — just needs --network), OR the gov-derived tracker's genesis
    // files (--shelley/alonzo/conway-genesis), OR a static --conway-snapshot. The tracker may ALSO
    // take --conway-snapshot as the cost-model base override (snapshot wins).
    boolean perEpoch = shelleyGenesis != null && alonzoGenesis != null && conwayGenesis != null;
    boolean hasExactTable = network != null && EpochCostModelTable.forNetwork(network) != null;
    if (phase2 && !hasExactTable && !perEpoch && conwaySnapshot == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "--phase2 requires a cost-model source: a vendored exact per-epoch table (--network with"
              + " a vendored table, e.g. preprod), OR the genesis files (--shelley-genesis"
              + " --alonzo-genesis --conway-genesis), OR --conway-snapshot (static)");
      System.exit(2);
      return;
    }
    // Fail closed (NDC-1 gate tooling): both the EXACT-table and the CHAIN-DERIVED branches cost
    // each block under the enacted protocol major; without a vendored schedule they would silently
    // use the block HEADER's advertised major, which runs ahead of the enacted major across every
    // hard-fork window (the preview/mainnet false HARMFUL / safe-direction artifact).
    String refusal = phase2Refusal(phase2, network, hasExactTable || perEpoch);
    if (refusal != null) {
      LOG.log(System.Logger.Level.ERROR, refusal);
      System.exit(2);
      return;
    }
    // No EXACT vendored per-epoch table for this network ⇒ the CHAIN-DERIVED fold
    // (ChainDerivedCostModels) is the cost-model source when the genesis files are supplied. It
    // derives the cost models from the chain itself (alonzo-genesis V1, conway-genesis V3, the
    // snapshot's stable V1/V2, on-chain Conway governance + any pre-Conway cost_models update PPU)
    // —
    // byte-exact for those parts. It can only APPROXIMATE the hard-fork-introduced coefficient
    // growths that live in the node binary (the Babbage-pv7 V1/V2 at e13, the pv8 "Valentine" V1/V2
    // at e51, the Conway V3 growths at e180/e289) — NOT on the chain — with the stable/initial
    // value; that residue is SAFE-DIRECTION only (bean too strict), never dangerous, so the HARD
    // safety gate holds on any network. Warn so a residual safe-direction divergence over those
    // narrow windows is not mistaken for a bug; the vendored koios table (preprod) closes it to the
    // byte-exact TARGET.
    if (phase2 && network != null && !EpochCostModelTable.isVendored(network)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "ℹ phase-2 on network '"
              + network
              + "' has no vendored exact per-epoch cost-model table — using the CHAIN-DERIVED fold"
              + " (genesis config + on-chain governance/PPUs). Byte-exact for the on-chain parts"
              + " (Alonzo V1, Conway-initial V3, stable V1/V2 from a snapshot, on-chain gov); the"
              + " hard-fork-config coefficient growths (Babbage-pv7/Valentine V1/V2, Conway V3"
              + " e180/e289) are approximated with the stable value — SAFE-DIRECTION only, never"
              + " dangerous. Vendor a koios per-epoch table for the byte-exact TARGET over those"
              + " windows.");
    }

    // Require the libsodium Ed25519 verifier: ~3.4x faster per verify than BouncyCastle (the
    // replay's 76%-of-time hot path) AND it matches cardano-node's cofactorless accept set (CRY-1).
    // The replay's witness verdicts are per-signature Ed25519.verify calls, so a silent
    // BouncyCastle fallback would validate against a different accept set. Fail loudly instead,
    // as FullNodeMain does (POOLCRY-1).
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b(); // ~1.5x faster per-tx txid hashing, byte-identical

    ByronGenesis genesis = ByronGenesis.parse(readGenesisText(byronGenesis));
    // Pre-size the UTxO map for the mainnet tip (~12M live entries) to avoid resizes during the
    // run.
    MultiEraReplay replay = newReplay(keyDeposit, poolDeposit);
    ValidationTimers validationTimers = ValidationTimers.fromSystemProperty();
    replay.setValidationTimers(validationTimers);
    int seeded = 0;
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
      // With its address, so the Byron minimum-fee rule knows a redeem (AVVM) output (HC12).
      replay.seedOutput(e.txId(), e.outputIndex(), e.lovelace(), e.address().toCbor());
      seeded++;
    }
    replay.installByronTxRules(
        genesis.txRules(),
        networkMagic != null
            ? networkMagic
            : com.zw3rk.bean.ledger.byron.ByronTxRules.NetworkMagicSetting.ofKnownNetwork(
                genesis.protocolMagic()));
    System.out.printf(
        "[genesis-replay] seeded %d genesis outputs (magic %d); replaying %s…%n",
        seeded,
        genesis.protocolMagic(),
        maxChunks != Integer.MAX_VALUE
            ? maxChunks + " chunks"
            : mithrilStream ? "the Mithril-streamed chunks" : "all chunks");

    // ADR-0027 Incr 1/2.5 — the optional from-genesis phase-2 cross-check + the network SlotTime so
    // the ScriptContext validity interval is built in POSIX time (the 8b228174 fix). The soak
    // observes each chunk's Conway blocks AFTER the coin-only fold applies.
    Phase2GenesisSoak phase2Soak = null;
    if (phase2) {
      SlotTime slotTime = network != null ? SlotTime.forNetwork(network) : null;
      // A static fallback cost model from the snapshot, when one is supplied — also serves as the
      // tracker's cost-model base override.
      byte[] snapshotState =
          conwaySnapshot != null ? Files.readAllBytes(conwaySnapshot.resolve("state")) : null;
      byte[] snapshotPParams =
          snapshotState != null ? SnapshotLoader.rawProtocolParams(snapshotState) : null;
      ProtocolParams staticFallback =
          snapshotState != null ? SnapshotLoader.loadProtocolParams(snapshotState) : null;
      // ADR-0027 G2.5/G4 — prefer the EXACT vendored per-epoch cost-model table (the captured
      // on-chain cost_models per epoch, koios ground truth) when one is vendored for this network.
      // It is byte-exact — it carries the hard-fork-introduced coefficient changes the gov-derived
      // tracker only approximates (preprod e180: V3 251→297; e289: V1/V2/V3 grow ahead of the pv11
      // HF) — so the soak's safe-direction residual collapses to ~0, and it needs NO governance
      // fold
      // (a pure per-epoch lookup). The block header still drives the per-block PV (the FIX-2 V1/V2
      // variant). This is a SOAK-HARNESS source only; the production follow path is untouched. The
      // gov-tracker stays the fallback when no table is vendored.
      EpochCostModelTable exactTable =
          network != null ? EpochCostModelTable.forNetwork(network) : null;
      // ADR-0027 G4 — the ENACTED protocol-version source for the block's epoch (koios-verified).
      // The block header advertises an upgrade BEFORE consensus enacts it, so across a hard-fork
      // window the header PV runs ahead of the enacted PV; the cost-model variant (V3 C vs E) must
      // use the ENACTED version. Vendored per network (today preprod); null ⇒ fall back to the
      // header PV.
      EnactedProtocolVersion enactedPv =
          network != null ? EnactedProtocolVersion.forNetwork(network) : null;
      // Invariant (see phase2Refusal): a per-epoch cost source always has a schedule here.
      // Opt-in concurrent phase-2 evaluation (-Dcardano.bean.phase2.parallel=N). Unset/0 keeps the
      // sequential path (today's exact behaviour). N>0 offloads each script tx's CEK evaluation to
      // a
      // fixed pool of N workers — sound because the soak replays SETTLED history (each verdict is a
      // pure function of the tx + its frozen resolved UTxO + the per-epoch cost model + the PV, and
      // the fold advances state on the chain's recorded is_valid, never bean's recomputed verdict).
      // Only the EXACT-table source is parallelised (it needs no governance fold); the gov-tracker
      // and static paths stay sequential.
      int phase2Parallel = Integer.getInteger("cardano.bean.phase2.parallel", 0);
      if (exactTable != null) {
        // The enacted-PV source (G4): the koios-verified per-epoch enacted PV when vendored for the
        // network, else null ⇒ the soak falls back to the block-header PV.
        Phase2GenesisSoak.EnactedPv enactedPvSource = enactedPv != null ? enactedPv::forSlot : null;
        phase2Soak =
            new Phase2GenesisSoak(
                staticFallback,
                exactTable::forSlot,
                enactedPvSource,
                slotTime,
                200,
                phase2Parallel);
        System.out.printf(
            "[phase2] enabled — EXACT per-epoch cost models (vendored koios %s, epochs %d-%d,"
                + " %d change points), enacted-PV=%s, SlotTime=%s, eval=%s%n",
            network,
            exactTable.firstEpoch(),
            exactTable.lastEpoch(),
            exactTable.segmentCount(),
            enactedPv != null ? "vendored " + network + " enacted-PV schedule" : "block header",
            network != null ? network : "raw-slot (no --network)",
            phase2Parallel > 0 ? phase2Parallel + " worker(s)" : "sequential");
      } else if (perEpoch) {
        // ADR-0027 G2.5/G4 — CHAIN-DERIVED per-epoch cost models (the principled, network-agnostic
        // source — no vendored koios table). It folds the cost models straight out of the chain the
        // soak already replays from genesis: PlutusV1 from the alonzo-genesis config (the Alonzo HF
        // seed), the deployed (stable) V1/V2 from the optional Conway snapshot, PlutusV3 from
        // conway-genesis, and EVERY Conway cost_models change from the on-chain governance fold
        // (the
        // same state machine the live follow uses) + any pre-Conway on-chain cost_models update
        // PPU.
        // So --network preview/mainnet are oracle-grade WITHOUT vendoring a per-network table — the
        // cost models are on the chain, and we fold them. (See ChainDerivedCostModels for the one
        // residue it cannot derive from the chain alone: the intra-Babbage HF-config V1/V2, which
        // can
        // only over-strict — safe-direction — never dangerous; the vendored table covers it
        // exactly.)
        // The enacted-PV source (the FIX-2 V1/V2 variant) is used when vendored for the network.
        ChainDerivedCostModels fold =
            ChainDerivedCostModels.fromGenesis(
                readGenesisText(shelleyGenesis),
                readGenesisText(byronGenesis),
                readGenesisText(alonzoGenesis),
                readGenesisText(conwayGenesis),
                network,
                conwayProtocolMajor,
                snapshotPParams);
        Phase2GenesisSoak.EnactedPv enactedPvSource = enactedPv != null ? enactedPv::forSlot : null;
        phase2Soak =
            new Phase2GenesisSoak(
                staticFallback, fold, enactedPvSource, slotTime, 200, phase2Parallel);
        System.out.printf(
            "[phase2] enabled — CHAIN-DERIVED per-epoch cost models (folded from genesis: V1 from"
                + " alonzo-genesis, V1/V2 stable from %s, V3 from conway-genesis + Conway gov),"
                + " enacted-PV=%s, SlotTime=%s, eval=%s%n",
            snapshotPParams != null ? "snapshot" : "(none — Alonzo-genesis V1 only)",
            enactedPv != null ? "vendored " + network + " enacted-PV schedule" : "block header",
            network != null ? network : "raw-slot (no --network)",
            phase2Parallel > 0 ? phase2Parallel + " worker(s)" : "sequential");
      } else {
        // Static V3 cost model from the snapshot (the A6/preprod windowed approach, Incr 1/G2).
        phase2Soak = new Phase2GenesisSoak(staticFallback, slotTime, 200);
        System.out.printf(
            "[phase2] enabled — STATIC V3 cost model from %s, SlotTime=%s%n",
            conwaySnapshot, network != null ? network : "raw-slot (no --network)");
      }
      if (lsdh) {
        phase2Soak.enableScriptIntegrityReplay(lsdhOnly);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[l-sdh] enabled — the block path's script_data_hash judgement per tx, at the"
                    + " block's protocol major and at PV%d%s",
                com.zw3rk.bean.ledger.conway.Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
                lsdhOnly ? " (no script evaluation)" : ""));
      }
    }

    if (phase2Soak != null) {
      phase2Soak.setValidationTimers(validationTimers);
    }
    String lastEra = "";
    int chunk = 0;
    // Chunk source: heap byte[] (Files.readAllBytes + ofArray, default) or off-heap reused direct
    // buffers (FileChannel.read + ofBuffer; -Dcardano.bean.replay.offheap=true). The off-heap path
    // keeps the ~25 MB/chunk bytes off the Java heap, but a controlled bench showed decoding it is
    // only decode-neutral (not faster) — so this flag exists to A/B the end-to-end effect on a
    // quiet
    // box, not as a default. See lode/research/performance/genesis-sync-profile.md.
    boolean offHeap = Boolean.getBoolean("cardano.bean.replay.offheap");
    final Path dir = immutable;
    ByteBuffer[] bufs = null;
    if (offHeap) {
      int max = maxChunkSize(dir, maxChunks);
      bufs = new ByteBuffer[] {ByteBuffer.allocateDirect(max), ByteBuffer.allocateDirect(max)};
    }
    // The streaming source: verified Mithril chunks through a bounded on-disk window. Opened (and
    // the digest list certified) before the first chunk is asked for; closed in the finally below.
    StreamedChunkWindow opened = null;
    if (mithrilStream) {
      try {
        opened =
            StreamedChunkWindow.openLive(
                new StreamedChunkWindow.LiveOptions(
                    network,
                    digestsFile,
                    digestsUrl,
                    cdnTemplate,
                    aggregator,
                    Duration.ofMinutes(fetchRetryMinutes),
                    fetchThreads,
                    window,
                    toChunk,
                    maxChunks == Integer.MAX_VALUE ? Long.MAX_VALUE : maxChunks,
                    streamWorkDir != null
                        ? streamWorkDir
                        : Path.of(System.getProperty("java.io.tmpdir"), "genesis-replay-stream")),
                System.out);
      } catch (java.io.IOException | IllegalArgumentException e) {
        // Uncertified digest list, unreachable aggregator, a work directory that is an
        // ImmutableDB, bad options: none of these is "the chain did not validate" (exit 1).
        LOG.log(
            System.Logger.Level.ERROR, "[genesis-replay] FAILED to open the mithril stream: " + e);
        System.exit(2);
      }
    }
    final StreamedChunkWindow stream = opened;
    // Default-off measurement hook (-Dcardano.bean.replay.heapProbe=N): see HeapProbe.
    final HeapProbe heapProbe = HeapProbe.fromSystemProperties();
    // The clock starts after the stream is open: opening certifies the digest list (a minute of
    // certificate-chain verification) and must not be counted in the replay's tx/s.
    long start = System.nanoTime();
    LOG.log(
        System.Logger.Level.INFO,
        "[genesis-replay] chunk source: "
            + (stream != null
                ? "mithril stream (verified, window " + window + ")"
                : offHeap ? "off-heap direct" : "heap byte[]"));
    // Prefetch the next chunk on a background thread while the current is validated — I/O is ~11%
    // of
    // the run on a fast disk, and the next read fully overlaps the ~1s/chunk apply.
    ExecutorService io =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "chunk-prefetch");
              t.setDaemon(true);
              return t;
            });
    final ByteBuffer[] fbufs = bufs;
    Future<MemorySegment> pending = io.submit(() -> nextSeg(dir, stream, 0, offHeap, fbufs));
    try {
      for (; chunk < maxChunks; chunk++) {
        MemorySegment seg;
        try {
          seg = pending.get();
        } catch (java.util.concurrent.ExecutionException e) {
          if (e.getCause() instanceof StreamedChunkWindow.VerificationFailure vf) {
            // Never replay past a chunk that does not match the certified digests.
            LOG.log(
                System.Logger.Level.ERROR,
                "[genesis-replay] FAILED verification at chunk " + chunk + ": " + vf);
            io.shutdownNow();
            stream.close();
            System.exit(2);
          }
          if (stream != null && e.getCause() instanceof java.io.IOException io2) {
            // A fetch that failed past the retry window (CDN outage, spool disk full, aggregator
            // unreachable) is not a validation failure: exit 2, keep exit 1 for "did not validate".
            LOG.log(
                System.Logger.Level.ERROR,
                "[genesis-replay] FAILED fetch at chunk " + chunk + ": " + io2,
                io2); // with the cause chain: IOException("closed", cause) hides its cause
            io.shutdownNow();
            stream.close();
            System.exit(2);
          }
          throw e;
        }
        if (seg == null) {
          break; // no more chunks
        }
        int nextChunk = chunk + 1;
        pending =
            nextChunk < maxChunks
                ? io.submit(() -> nextSeg(dir, stream, nextChunk, offHeap, fbufs))
                : CompletableFuture.completedFuture(null);
        // Apply the whole chunk in one batch so its witnesses verify in a single large parallel
        // pass (the throughput path — small per-block batches do not saturate the cores). Slice the
        // chunk into zero-copy block views (no per-block byte[] copy; lever #20) and hand them
        // straight to the fold, reusing the same slices we scan here for the era banner.
        List<ImmutableChunk.BlockSlice> slices = ImmutableChunk.blockSlices(seg);
        for (ImmutableChunk.BlockSlice blk : slices) {
          // Byron is two block arms (0 EBB / 1 main); name both "Byron" so the era line prints
          // once.
          String era =
              blk.eraTag() < 2
                  ? "Byron"
                  : Era.forBlockArm(blk.eraTag())
                      .map(Era::displayName)
                      .orElse("arm " + blk.eraTag());
          if (!era.equals(lastEra)) {
            lastEra = era;
            System.out.printf("  → entering %s (chunk %d)%n", era, chunk);
          }
        }
        replay.applyChunkSlices(slices);
        // ADR-0027 Incr 1: cross-check Conway phase-2 vs is_valid on the same chunk, in chain
        // order,
        // AFTER the coin-only fold — so the two UTxO views stay in lock-step.
        if (phase2Soak != null) {
          phase2Soak.observeChunk(slices);
        }
        if (progressEvery > 0 && chunk % progressEvery == 0 && chunk > 0) {
          printProgress(replay, chunk, start);
        }
        if (heapProbe != null && chunk > 0 && heapProbe.due(chunk)) {
          heapProbe.sample(chunk, replay, phase2Soak, start);
        }
      }
    } finally {
      io.shutdownNow();
      if (stream != null) {
        stream.close();
      }
    }

    double seconds = (System.nanoTime() - start) / 1e9;
    long totalTx = replay.byronTxApplied() + replay.txApplied();
    System.out.printf(
        "[genesis-replay] done: chunks=%d byronTx=%d segwitTx=%d conservationChecked=%d"
            + " liveUtxo=%d in %.1fs (%.0f tx/s)%n",
        chunk,
        replay.byronTxApplied(),
        replay.txApplied(),
        replay.conservationChecked(),
        replay.utxoSize(),
        seconds,
        totalTx / Math.max(seconds, 1e-9));
    if (dumpUtxo != null) {
      long t0 = System.nanoTime();
      java.util.HexFormat hex = java.util.HexFormat.of();
      try (java.io.BufferedWriter w = Files.newBufferedWriter(dumpUtxo)) {
        StringBuilder sb = new StringBuilder(80);
        replay.forEachUtxo(
            (txId, index, coin) -> {
              sb.setLength(0);
              sb.append(hex.formatHex(txId))
                  .append('#')
                  .append(index)
                  .append(' ')
                  .append(coin)
                  .append('\n');
              try {
                w.write(sb.toString());
              } catch (IOException ioe) {
                throw new java.io.UncheckedIOException(ioe);
              }
            });
      }
      System.out.printf(
          "[genesis-replay] dumped %d UTxO entries (txid#ix coin) to %s in %.1fs%n",
          replay.utxoSize(), dumpUtxo, (System.nanoTime() - t0) / 1e9);
    }

    long violations =
        replay.danglingInputs()
            + replay.witnessViolations()
            + replay.conservationViolations()
            + replay.byronRuleViolations();
    System.out.printf(
        "[genesis-replay] violations: dangling=%d witness=%d conservation=%d byronRule=%d%n",
        replay.danglingInputs(),
        replay.witnessViolations(),
        replay.conservationViolations(),
        replay.byronRuleViolations());
    System.out.printf(
        "[genesis-replay] byron rules (HC12): judged=%d abstained=%d refused=%d%s; %s%n",
        replay.byronRuleJudged(),
        replay.byronRuleAbstained(),
        replay.byronRuleViolations(),
        replay.byronRuleViolations() == 0 ? "" : " first=" + replay.firstByronRuleViolation(),
        replay.byronRuleParameters());
    for (String event : replay.byronUpdateEvents()) {
      System.out.println("[genesis-replay] byron update: " + event);
    }
    // ADR-0027 Incr 1: the phase-2 summary. A DANGEROUS divergence (bean VALID, chain rejected)
    // fails the run — it violates the enforce-safety property the from-genesis soak gates.
    // Unjudged outcomes are a separate count. They fail the run only when they exceed
    // --unjudged-max (default: no limit).
    long dangerous = 0;
    long lsdhMismatches = 0;
    long unjudged = 0;
    if (phase2Soak != null) {
      // Drain the worker pool (no-op when sequential) so every submitted phase-2 task has completed
      // BEFORE the summary reads the counters.
      phase2Soak.close();
      phase2Soak.printSummary();
      phase2Soak.printScriptIntegritySummary();
      // AD71: the L-SDH mismatches (bean would REJECT a chain-accepted tx) fail the run but are
      // not "dangerous" (bean ACCEPTS what the chain rejected); they are counted on their own.
      dangerous = phase2Soak.dangerous();
      lsdhMismatches = phase2Soak.scriptIntegrityMismatches();
      unjudged = phase2Soak.unjudged();
      System.out.printf(
          "[genesis-replay] phase2 gate: dangerous=%d lsdh-mismatches=%d unjudged=%d"
              + " unjudged-max=%d%n",
          dangerous,
          lsdhMismatches,
          unjudged,
          unjudgedMax);
    }
    if (runFailed(violations, dangerous, lsdhMismatches, unjudged, unjudgedMax)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[genesis-replay] FAILED — violations={0} dangerous={1} lsdh-mismatches={4} unjudged={2}"
              + " (max {3})",
          violations,
          dangerous,
          unjudged,
          unjudgedMax,
          lsdhMismatches);
      System.exit(1);
    }
    validationTimers.finish("genesis-replay");
    LOG.log(
        System.Logger.Level.INFO,
        "[genesis-replay] OK — validated from genesis with no violations");
  }

  /** The {@code --requires-network-magic} value, in the node configuration's words. */
  static com.zw3rk.bean.ledger.byron.ByronTxRules.NetworkMagicSetting networkMagicSetting(
      String value) {
    try {
      return com.zw3rk.bean.ledger.byron.ByronTxRules.NetworkMagicSetting.parse(value);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("--requires-network-magic: " + e.getMessage(), e);
    }
  }

  /**
   * Whether the from-genesis run fails. A replay violation and a dangerous phase-2 divergence each
   * fail on their own. Unjudged outcomes fail only when they exceed {@code unjudgedMax}; they are
   * not added into {@code dangerous}.
   */
  static boolean runFailed(long violations, long dangerous, long unjudged, long unjudgedMax) {
    return runFailed(violations, dangerous, 0, unjudged, unjudgedMax);
  }

  /**
   * As above, with the L-SDH mismatch count (AD71): bean would reject a transaction the chain
   * accepted. It fails the run, but is not folded into {@code dangerous} (the accept-invalid
   * direction), so the failure is not mislabelled.
   */
  static boolean runFailed(
      long violations, long dangerous, long lsdhMismatches, long unjudged, long unjudgedMax) {
    return violations != 0 || dangerous != 0 || lsdhMismatches != 0 || unjudged > unjudgedMax;
  }

  /**
   * Fetch chunk {@code c} as a {@link MemorySegment} to decode, or {@code null} at end of the
   * ImmutableDB. Heap path: {@code Files.readAllBytes} → {@code ofArray}. Off-heap path: read into
   * the reused direct buffer {@code bufs[c&1]} (ping-ponged, so the prefetch of {@code c+1} fills
   * the other buffer while the foreground decodes this one) → {@code ofBuffer}.
   */
  private static MemorySegment nextSeg(
      Path dir, StreamedChunkWindow stream, int c, boolean offHeap, ByteBuffer[] bufs)
      throws IOException {
    if (stream != null) {
      byte[] a = stream.take(c); // null past the last chunk, like a missing file
      return a == null ? null : MemorySegment.ofArray(a);
    }
    if (offHeap) {
      ByteBuffer b = readChunkInto(dir, c, bufs[c & 1]);
      return b == null ? null : MemorySegment.ofBuffer(b);
    }
    byte[] a = readChunkOrNull(dir, c);
    return a == null ? null : MemorySegment.ofArray(a);
  }

  /** A genesis file as text; a {@code .gz} file is gunzipped (the vendored mainnet Byron one). */
  static String readGenesisText(Path file) throws IOException {
    if (file.getFileName().toString().endsWith(".gz")) {
      try (java.io.InputStream in = new java.util.zip.GZIPInputStream(Files.newInputStream(file))) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    return Files.readString(file, StandardCharsets.UTF_8);
  }

  /**
   * Read chunk {@code c}'s bytes, or {@code null} if it does not exist (end of the ImmutableDB).
   */
  private static byte[] readChunkOrNull(Path dir, int c) throws IOException {
    Path p = dir.resolve(String.format("%05d.chunk", c));
    return Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
  }

  /**
   * Read chunk {@code c} into the reused off-heap {@code buf} (flipped, ready), or {@code null}.
   */
  private static ByteBuffer readChunkInto(Path dir, int c, ByteBuffer buf) throws IOException {
    Path p = dir.resolve(String.format("%05d.chunk", c));
    if (!Files.isRegularFile(p)) {
      return null;
    }
    buf.clear();
    try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
      if (ch.size() > buf.capacity()) {
        throw new IOException(
            "chunk " + c + " (" + ch.size() + " B) exceeds buffer (" + buf.capacity() + " B)");
      }
      while (buf.hasRemaining() && ch.read(buf) >= 0) {
        // read until the buffer is full or EOF (-1)
      }
    }
    buf.flip();
    return buf;
  }

  /**
   * The largest chunk size in {@code [0, maxChunks)} — to size the reused off-heap read buffers.
   */
  private static int maxChunkSize(Path dir, int maxChunks) throws IOException {
    long max = 0;
    for (int c = 0; c < maxChunks; c++) {
      Path p = dir.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(p)) {
        break;
      }
      max = Math.max(max, Files.size(p));
    }
    return Math.toIntExact(
        Math.max(max, 1)); // avoid a zero-capacity buffer when there are no chunks
  }

  private static void printProgress(MultiEraReplay replay, int chunk, long start) {
    double seconds = (System.nanoTime() - start) / 1e9;
    long totalTx = replay.byronTxApplied() + replay.txApplied();
    System.out.printf(
        "    chunk %d: byronTx=%d segwitTx=%d liveUtxo=%d (%.0f tx/s) viol(d=%d,w=%d,c=%d)%n",
        chunk,
        replay.byronTxApplied(),
        replay.txApplied(),
        replay.utxoSize(),
        totalTx / Math.max(seconds, 1e-9),
        replay.danglingInputs(),
        replay.witnessViolations(),
        replay.conservationViolations());
  }
}
