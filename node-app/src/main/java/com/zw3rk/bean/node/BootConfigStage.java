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

import static com.zw3rk.bean.node.GovernanceBoot.loadConwayGenesis;
import static com.zw3rk.bean.node.LeiosBootWiring.DEFAULT_MAX_RB_BODY_SIZE;
import static com.zw3rk.bean.node.LeiosBootWiring.DEFAULT_SLOT_LENGTH_MILLIS;
import static com.zw3rk.bean.node.LeiosBootWiring.leiosScheduleFor;
import static com.zw3rk.bean.node.LeiosBootWiring.resolveLeiosParams;
import static com.zw3rk.bean.node.PeerDiscoveryWiring.resolveLedgerPeerTarget;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Boot stage 1 of {@link FullNodeMain#run}: parse the configuration, read the genesis files, arm
 * the process-wide era switches, and resolve the network's constants and state directory.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}; the stage runs first, before any
 * ledger state or fold site exists.
 */
final class BootConfigStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  /** The Dijkstra-intake metric section is registered once per process (LF2). */
  private static final java.util.concurrent.atomic.AtomicBoolean DIJKSTRA_INTAKE_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** The KES wire-only counter is registered once per process. */
  private static final java.util.concurrent.atomic.AtomicBoolean KES_WIRE_ONLY_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** The enact skipped-update-keys counter is registered once per process. */
  private static final java.util.concurrent.atomic.AtomicBoolean ENACT_SKIPPED_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  private BootConfigStage() {}

  /**
   * Boot step: arm the Dijkstra transaction-level projection for this process. It must run before
   * the first fold site is built. Moved verbatim from {@link FullNodeMain#run}; {@link #resolve}
   * runs it with {@code --leios} and on a flagless released 12.0.0 follower boot.
   */
  static void armTransactionLevelProjection() {
    // HOW THIS NODE FOLDS A TRANSACTION'S LEVELS. `consensus` and `ledger-dijkstra` are both
    // ADR-0009 layer 4, so a consensus fold may not call the Dijkstra decoder; it calls the
    // ledger-conway TxLevelProjection seam instead, and this is where the composition root supplies
    // the Dijkstra implementation. Armed in a process that runs the Dijkstra era (--leios, or a
    // flagless released 12.0.0 boot): the projection claims ONLY bodies that actually carry
    // sub_transactions (body key 23), which exist on no pre-Dijkstra chain. Without either the
    // node is a Conway node and keeps the Conway identity (LF2). Without this line on a Dijkstra
    // chain a hierarchy is contained rather than
    // folded — the follow survives, but σ carries a counted hole and forging stays quarantined (the
    // 2026-09-16 magic-164 posture).
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  /**
   * Whether a flagless ({@code --leios} off) boot is a released 12.0.0 Dijkstra follower
   * (cardano-node #6822): an explicit {@code --protocol-major} at the Dijkstra major, or a
   * dijkstra-genesis declaring the released generation — a W49 key set the network date rule
   * ({@link LeiosPrototype#forGenesis}) leaves at {@code W49}. Live Musashi (magic 164, systemStart
   * at/after the W51 respin) reads {@code W51A} there and is NOT lifted flaglessly; its {@code
   * --leios} boot is unchanged. A document whose key set declares no released shape (the retired
   * w36 count, a W42 playground genesis) is not a released follower.
   */
  private static boolean isReleasedFlaglessV12(
      NodeConfig cfg,
      Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis,
      Optional<ShelleyGenesis> shelleyGenesis) {
    if (cfg.producerProtocolMajor() >= Era.DIJKSTRA.protocolMajorLow()) {
      return true;
    }
    if (dijkstraGenesis.isEmpty()) {
      return false;
    }
    LeiosPrototype keyLine;
    try {
      keyLine = dijkstraGenesis.get().prototype();
    } catch (IllegalArgumentException notAReleasedShape) {
      return false;
    }
    LeiosPrototype detected =
        shelleyGenesis
            .map(
                g -> LeiosPrototype.forGenesis(keyLine, g.networkMagic(), g.systemStartInstant()))
            .orElse(keyLine);
    return detected == LeiosPrototype.W49;
  }

  /**
   * LF2 (step 5): without {@code --leios} there is no BLS verifier, so a tag-19 certificate ({@code
   * bls_key_registration_cert}) must be refused, never admitted unverified ({@link
   * LeiosKeyRegistrationRule#require} admits one with no verifier installed). A Conway node has no
   * such certificate: {@code decodeRecordSum "ConwayTxCert"} stops at tag 18 ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726, 728-764} at cardano-ledger {@code
   * a8202cd7f3}; {@code :647-654, 656-692} at {@code cardano-ledger-conway-1.22.1.0}). X23 (batch
   * b190) refuses it in the certificate decoder below decoder version 12, and the intake refuses
   * Dijkstra data without the flag (LF2 step 7); this verdict closes the rule paths for whatever
   * reaches them regardless of either (mempool admission, block apply, forge retention, dry-run).
   */
  static void installTag19RefusalWithoutLeios() {
    LeiosKeyRegistrationRule.install(
        (blsPubKey, blsPop) -> {
          throw new ValidationException(
              "bls_key_registration_cert (tag 19) is a Dijkstra-era certificate; this node runs"
                  + " without --leios, has no BLS verifier and refuses every one");
        });
  }

  /** The context this stage hands to the stages after it. */
  record BootConfig(
      AdmissionMode admissionMode,
      Path ancillaryVkey,
      NodeConfig cfg,
      List<String> configuredRoots,
      Optional<ConwayGenesis> conwayGenesis,
      Path dbDir,
      boolean enforceBootstrapWitnesses,
      boolean enforceExactChainExtensions,
      boolean enforcePinnedSnapshotRoots,
      boolean enforceValidation,
      java.util.OptionalLong genesisGovActionLifetime,
      // The whole shelley-genesis funding/staking document, parsed ONCE and shared by the UTxO
      // seed and the ledger-state tracker seed so no stage re-reads the document. The holder parses
      // lazily on the first seed (a snapshot boot never parses) and the tracker seed releases it,
      // so the million-entry maps never outlive the boot. Empty when no shelley genesis was given.
      GenesisInjectionHolder genesisInjection,
      int hotTarget,
      boolean insecureSnapshot,
      Path leadershipIcal,
      int ledgerPeerTarget,
      LeiosParams leiosParams,
      java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch,
      com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule,
      RefScriptCapSchedule refScriptCapSchedule,
      int listenPort,
      int metricsPort,
      String network,
      NodeConfig.PeerGovernorMode peerGovernorMode,
      List<String> peers,
      java.util.List<Path> poolKeysDirs,
      PraosParams praos,
      boolean producerMode,
      int producerProtocolMajor,
      int securityParamK,
      Optional<ShelleyGenesis> shelleyGenesis,
      Path shelleyGenesisFile,
      Path snapshotState,
      Path socket,
      NetworkTarget target,
      boolean warmPool,
      // #202: the header VRF-key binding posture, read ONCE here
      // (-Dcardano.bean.peer.vrfKeyBinding)
      // and handed to every header validator and to /metrics; carries the monitor counter.
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      // Fast-sync plan W0: the per-phase sync timers, read ONCE here (-Dcardano.bean.sync.timers,
      // default off) and handed to the boot replay, the follow composite and the checkpoint loop.
      // SyncTimers.OFF unless the flag is set.
      com.zw3rk.bean.node.sync.SyncTimers syncTimers,
      // rc-2026w44: the network's node config, read ONCE here (NodeConfigFile); the egress budget
      // and the other node settings bean honours read it.
      NodeConfigFile nodeConfig) {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static BootConfig resolve(String[] args) throws Exception {
    NodeConfig cfg = NodeConfig.parse(args);
    String network = cfg.network();
    Path socket = cfg.socket();
    Path snapshotState = cfg.snapshotState();
    Path shelleyGenesisFile = cfg.shelleyGenesis();
    // rc-2026w44: the network's published node config (--node-config, else
    // -Dcardano.bean.nodeConfig, else the config.json beside the shelley genesis), found and parsed
    // ONCE here — BEFORE any genesis file is read, because genesis resolution (Item 4) and hash
    // verification (Item 5) read this document.
    final NodeConfigFile nodeConfig =
        NodeConfigFile.locate(cfg.nodeConfigFile(), System::getProperty, shelleyGenesisFile);
    LOG.log(System.Logger.Level.INFO, nodeConfig.describe());
    // Item 4: no --shelley-genesis, but the node config names ShelleyGenesisFile — adopt it when
    // it resolves cleanly (readable). Absent/unreadable keeps the historical null, so every boot
    // and test that relies on a missing --shelley-genesis failing behaves exactly as before.
    final Path resolvedShelleyGenesisFile =
        shelleyGenesisFile != null ? shelleyGenesisFile : shelleyGenesisFromConfig(nodeConfig);
    // T1.5 (#51): parse the shelley-genesis once when given, so the producer can seed its consensus
    // state from it on a snapshot-less net (system-start, epoch schedule, and the per-pool σ from
    // staking) — the four blockers that previously disabled production on the magic-164 devnet. The
    // raw JSON is kept too: the staking block (pools/stake) is dropped by ShelleyGenesis (a clock/
    // consensus record), and GenesisStakeDistribution re-parses it from the JSON to derive σ.
    // Item 5: the bytes are kept (not just the string) so a declared ShelleyGenesisHash is
    // verified against the raw file, exactly as hashed.
    byte[] shelleyGenesisBytes =
        resolvedShelleyGenesisFile == null
            ? null
            : BootTimers.global()
                .phase("boot.genesis-read", () -> Files.readAllBytes(resolvedShelleyGenesisFile));
    if (shelleyGenesisBytes != null) {
      NodeConfigFile.verifyGenesisHash(
          nodeConfig,
          NodeConfigFile.SHELLEY_GENESIS_HASH,
          shelleyGenesisBytes,
          resolvedShelleyGenesisFile.toString());
    }
    String shelleyGenesisJson =
        shelleyGenesisBytes == null
            ? null
            : new String(shelleyGenesisBytes, StandardCharsets.UTF_8);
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
    Optional<ConwayGenesis> conwayGenesis =
        loadConwayGenesis(resolvedShelleyGenesisFile, nodeConfig);
    java.util.OptionalLong genesisGovActionLifetime =
        conwayGenesis
            .map(ConwayGenesis::govActionLifetimeIfPresent)
            .orElse(java.util.OptionalLong.empty());
    Optional<ShelleyGenesis> shelleyGenesis =
        shelleyGenesisJson == null
            ? Optional.empty()
            : BootTimers.global()
                .phase(
                    "boot.genesis-parse",
                    () -> Optional.of(ShelleyGenesis.parse(shelleyGenesisJson)));
    // The funding/staking injection, parsed ONCE with the sidecar directory (the same resolution
    // the off-heap UTxO seed uses, so both seeds read one file one way). The UTxO seed, the
    // tracker seed and the rewards seed share this instance instead of re-parsing the document.
    // Lazy: the holder parses on the first seed, so a snapshot boot (which seeds from the snapshot,
    // never from genesis) never parses; the tracker seed releases it, so the maps never outlive
    // the boot.
    GenesisInjectionHolder genesisInjection =
        GenesisInjectionHolder.forBoot(
            shelleyGenesisJson,
            resolvedShelleyGenesisFile == null
                ? null
                : resolvedShelleyGenesisFile.toAbsolutePath().getParent());
    // Fail-closed typo guard, once, up front: an unrecognised label on a public Cardano magic is
    // a mistyped public network name, and later seams (target resolution, schedule derivation,
    // snapshot overlay) each assume a previous stage already refused it. Running the guard here —
    // right after the genesis loads, before target resolution and storage — covers explicit
    // --target, seed, snapshot and peerless boots in one place; the seam calls stay as defence
    // in depth.
    shelleyGenesis.ifPresent(
        genesis -> FullNodeMain.refuseUnknownLabelOnPublicMagic(network, genesis));
    // WB-11: a fork-scheduled boot whose schedule is malformed never starts: the wrapper
    // refuses the same combinations before the JVM starts (exit 2), and the dry run re-checks
    // them, so reaching here means the operator bypassed both. Fail closed instead of degrading
    // to a forge that would stamp the wrong era. A coherent earlier-born schedule (no birth
    // era, not malformed) proceeds degraded, mirroring the wrapper.
    refuseMalformedSchedule(nodeConfig.keys(), nodeConfig.loaded(), shelleyGenesis);
    // WHICH LEIOS WIRE THIS NODE SPEAKS, taken from the network's own configuration rather than
    // from a flag that can drift from it: dijkstra-genesis.json sits next to the shelley genesis.
    // A 24-key document is W42 with refInputsCostPerMultiAssetPolicy and W49 with
    // refInputsCostPerMultiAssetByte (the rc-2026w49 rename); any other count is refused.
    // -Dcardano.bean.leios.prototype
    // may only assert that reading; a contradiction refuses boot.
    //
    // cardano-node 12.0.0 (#6821): the Dijkstra genesis is no longer ExperimentalHardForks-gated,
    // so it is read unconditionally when configured/present — a flagless follower needs its
    // parameters (DijkstraW41Parameters, ref-script caps, the PlutusV4 cost model) seeded BEFORE
    // the hard fork, exactly as a --leios boot seeds them. What --leios still gates is the
    // prototype lines (W42/W49/W51/W51A), N2N V17 and Leios production (below). A present but
    // non-released document (the retired w36 shape, a W42 playground genesis) loads and is then
    // set aside again on the flagless path (the NONE branch discards it), so no schedule or
    // generation is taken from it.
    Optional<com.zw3rk.bean.node.genesis.DijkstraGenesis> dijkstraGenesis =
        com.zw3rk.bean.node.genesis.DijkstraGenesis.readSibling(
            resolvedShelleyGenesisFile, nodeConfig);
    // LF2 (step 5, gate G4) as amended by 12.0.0 (#6821/#6822): the generation, the BLS round
    // trip and the Dijkstra level projection are armed in a process that runs the Dijkstra era —
    // under --leios (the prototype lines) OR flaglessly on a released 12.0.0 network
    // (releasedFlaglessV12 below). Only a boot that is neither arms nothing: readers fall back to
    // NONE, the level projection stays the Conway identity, no BLS backend is needed, and the
    // reference-script caps stay Conway's constants.
    // rc-2026w44: the vote-window override (-Dcardano.bean.leios.vote.opensMs / .windowMs) is
    // parsed HERE, at boot, so a malformed, negative or oversized value refuses to start. The
    // producer build reads the same properties, but it runs inside a catch that only disables Leios
    // production, which would turn a typo into a silently non-voting node.
    if (cfg.leios() || cfg.leiosProduce()) {
      LOG.log(
          System.Logger.Level.INFO,
          com.zw3rk.bean.node.leios.LeiosVoteWindowWatch.fromSystemProperties().describe());
    }
    // Released 12.0.0 follower (cardano-node #6822): without --leios, a boot whose network
    // declares the released Dijkstra generation — a W49-keyed dijkstra-genesis the date rule
    // leaves at W49 (live Musashi magic-164 still reads W51A and is NOT lifted), or an explicit
    // --protocol-major 12 — arms the V12_0-compatible era rules below (W49 header codec rules,
    // definite-strings + Word16 cap via arm(), the tx-level projection, BLS PoP verification)
    // while --leios keeps gating the prototype lines, N2N V17 and --leios-produce/--leios-wire.
    final boolean releasedFlaglessV12 =
        !cfg.leios() && isReleasedFlaglessV12(cfg, dijkstraGenesis, shelleyGenesis);
    final LeiosPrototype leiosPrototype;
    final com.zw3rk.bean.crypto.BlsVote.PopDst leiosPopDst;
    if (cfg.leios() || releasedFlaglessV12) {
      if (!cfg.leios()) {
        leiosPrototype = LeiosPrototype.V12_0;
        LOG.log(
            System.Logger.Level.INFO,
            "released 12.0.0 follower: V12_0 era rules armed flaglessly (no --leios: no Leios"
                + " prototype line, N2N stays V16, no Leios production)"
                + (dijkstraGenesis.isPresent()
                    ? " from the released dijkstra-genesis"
                    : " from --protocol-major " + cfg.producerProtocolMajor()));
        cfg.leiosHeaderMode().requireConsistentWith(leiosPrototype);
        LeiosPrototype.arm(leiosPrototype);
        com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.useRules(
            com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules.W49);
        if (dijkstraGenesis.isPresent()) {
          com.zw3rk.bean.ledger.conway.DijkstraW41Parameters.installInitialEntries(
              dijkstraGenesis.get().parameterEntries());
        }
        leiosPopDst = com.zw3rk.bean.node.leios.LeiosPopVerifier.installProcessWide();
        BootConfigStage.armTransactionLevelProjection();
      } else {
        LeiosPrototype keyLine =
            dijkstraGenesis
                .map(com.zw3rk.bean.node.genesis.DijkstraGenesis::prototype)
                .orElseThrow(
                    () ->
                        new IllegalArgumentException(
                            "--leios requires dijkstra-genesis.json beside the shelley genesis:"
                                + " a 24-key document is W42 (refInputsCostPerMultiAssetPolicy)"
                                + " or W49 (refInputsCostPerMultiAssetByte)"));
        // rc-2026w51 kept the W49 key set: the network's own shelley-genesis (magic 164,
        // systemStart >= 2026-12-18T00:00:00Z) tells the respun chain apart (owner decision
        // 2026-12-19). -Dcardano.bean.leios.prototype=w51 forces W51 on a W49 key set; w49 on a
        // genesis the date rule reads as W51 refuses boot (LeiosPrototype#reconcile).
        LeiosPrototype detected =
            shelleyGenesis
                .map(
                    g -> LeiosPrototype.forGenesis(keyLine, g.networkMagic(), g.systemStartInstant()))
                // Without a shelley-genesis the date rule cannot run: refuse rather than arm the
                // key-set reading (W49) on what may be the respun chain (fail closed).
                .orElseThrow(
                    () ->
                        new IllegalArgumentException(
                            "--leios needs the shelley-genesis (networkMagic, systemStart) to"
                                + " decide the Leios generation; none was resolved"));
        leiosPrototype = LeiosPrototype.reconcile(detected);
        LOG.log(
            System.Logger.Level.INFO,
            "Leios generation armed: "
                + leiosPrototype
                + " (dijkstra-genesis key set "
                + keyLine
                + (detected != keyLine
                    ? "; magic "
                        + LeiosPrototype.MUSASHI_NETWORK_MAGIC
                        + " systemStart at or after "
                        + LeiosPrototype.W51_SYSTEM_START
                        + " is "
                        + detected
                    : "")
                + (leiosPrototype != detected ? "; forced by -D" + LeiosPrototype.PROPERTY : "")
                + ")");
        // Under W42+ the era decides the forged header shape (the 12-field header w42 left
        // unchanged, which W49 keeps). A v1 mode that contradicts it stops the boot here.
        cfg.leiosHeaderMode().requireConsistentWith(leiosPrototype);
        // A 24-key genesis is W42, W49 or (by date or force) W51/W51A. arm() accepts any of them.
        LeiosPrototype.arm(leiosPrototype);
        // The N2N handshake ceiling follows the generation: W49 offers and accepts
        // NodeToNodeV_17 with the peras version-data field at V17 (the rc-2026w49 pin's
        // minPerasVersion); every other generation stays on 16 with the field at V16.
        boolean w49 = leiosPrototype.atLeast(LeiosPrototype.W49);
        com.zw3rk.bean.network.protocols.handshake.HandshakeClient.useMaxNegotiableVersion(
            w49 ? 17 : 16);
        com.zw3rk.bean.network.protocols.handshake.Handshake.usePerasSupportFromVersion(
            w49 ? 17 : 16);
        if (leiosPrototype.atLeast(LeiosPrototype.W42)) {
          // Entries 46-53 from the genesis. Not spliced into the served array: a from-genesis
          // boot still serves its Conway parameters, and a 46-entry array stays 46 entries.
          // The W49 rename changed only the genesis key (entry 52 is the per-multi-asset-byte
          // basis under W49, the per-policy one under W42), so the served entries are read alike.
          com.zw3rk.bean.ledger.conway.DijkstraW41Parameters.installInitialEntries(
              dijkstraGenesis.orElseThrow().parameterEntries());
        }
        // W42 and W49 share the header bytes (the leios-main respin changes the header hash and
        // the BLS certificate formats, not the header encoding), so both decode identically under
        // the rc-2026w41 rules ({@code isLeiosRules}); the armed rules still name the exact
        // generation, because a Dijkstra header's identity hash differs: whole-header under W41,
        // body-and-signature under W49. Arming W49 (and only W49) flips {@code
        // BlockHeader#headerHash},
        // {@code HeaderFacts} and {@code EraHeaderPoint#fromSegwitHeader} to the W49 identity
        // together.
        com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.useRules(
            leiosPrototype.atLeast(LeiosPrototype.W49)
                ? com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules.W49
                : leiosPrototype.atLeast(LeiosPrototype.W42)
                    ? com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules.W41
                    : com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.Rules.UP_TO_W36);
        // D-POP: the tag-19 proof-of-possession check every LedgerValidator in this process runs —
        // mempool admission, block apply, forge retention, dry-run — and every
        // DijkstraLedgerValidator without its own. ledger-conway cannot depend on the BLS binding, so
        // the composition root supplies it, once, before any validator is built. It resolves the PoP
        // tag and probes the BLS backend here, so a bad -Dcardano.bean.leios.pop.dst or a missing
        // backend stops the boot instead of escaping applyBlockTransaction on the first tag-19
        // certificate.
        leiosPopDst = com.zw3rk.bean.node.leios.LeiosPopVerifier.installProcessWide();
        BootConfigStage.armTransactionLevelProjection();
        // rc-2026w44: the network's node config says whether a producer scales its EBs
        // (LeiosAdaptiveEndorsements); the producer wiring resolves it.
        com.zw3rk.bean.node.forge.ForgeEbSizing.installNetworkConfig(
          com.zw3rk.bean.node.forge.ForgeEbSizing.fromNodeConfig(nodeConfig));
      }
    } else {
      // Not a released follower and no --leios: a present-but-unreleased dijkstra-genesis (the
      // w36 sibling beside a public shelley genesis, a W42 playground file) is set aside whole —
      // no generation, no ref-script schedule, no w41 entries are taken from it (LF2 posture).
      dijkstraGenesis = Optional.empty();
      leiosPrototype = LeiosPrototype.NONE; // what LeiosPrototype.active() answers unarmed
      leiosPopDst = null;
      installTag19RefusalWithoutLeios();
      // LF2 (step 7, gate G2): the count of Dijkstra items refused where they entered, on /metrics.
      if (DIJKSTRA_INTAKE_METRICS.compareAndSet(false, true)) {
        com.zw3rk.bean.node.perf.MetricsSections.shared()
            .register(
                "dijkstra-intake", com.zw3rk.bean.network.protocols.era.DijkstraIntake::prometheus);
      }
    }
    // An enacted parameter change dropped for want of a wide enough served array is otherwise
    // visible only as a WARNING in the log: export the cumulative count on /metrics.
    // M5: the KES wire-only count is the evidence for flipping -Dcardano.bean.kesCanonicalOnly.
    if (KES_WIRE_ONLY_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("kes-wire-only", com.zw3rk.bean.consensus.HeaderValidator::prometheus);
    }
    if (ENACT_SKIPPED_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("enact-skipped-update-keys", com.zw3rk.bean.ledger.conway.Enact::prometheus);
    }
    // S_RB and the slot length have no Leios-genesis key: the maximum ranking-block body is the
    // shelley genesis maxBlockBodySize, and the period lengths are MILLISECONDS that only the
    // shelley genesis slotLength can turn into the slot counts LeiosParams holds.
    long slotLengthMs =
        shelleyGenesis.map(ShelleyGenesis::slotLengthMillis).orElse(DEFAULT_SLOT_LENGTH_MILLIS);
    long maxRankingBlockBodySize =
        shelleyGenesis
            .map(g -> g.pparamScalars().getOrDefault("maxBlockBodySize", DEFAULT_MAX_RB_BODY_SIZE))
            .orElse(DEFAULT_MAX_RB_BODY_SIZE);
    final LeiosParams leiosParams =
        resolveLeiosParams(leiosPrototype, dijkstraGenesis, slotLengthMs, maxRankingBlockBodySize);
    // L-GOVPARAM: from W42 the Leios parameters are governed, so the genesis file is only where
    // they START. The schedule overlays every enacted ParameterChange (keys 40-48) per entering
    // epoch; the RATIFY monitor feeds it and the producer reads through it. Under w35 there is
    // nothing governed and the compiled parameters stand (identity source).
    final java.util.function.LongFunction<LeiosParams> leiosParamsForEpoch;
    final com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule =
        leiosScheduleFor(leiosPrototype, dijkstraGenesis, slotLengthMs, maxRankingBlockBodySize);
    leiosParamsForEpoch =
        leiosParamsSchedule != null ? leiosParamsSchedule::paramsFor : epoch -> leiosParams;
    // DIJKSTRA-PP31-FROMGENESIS: the governed reference-script caps (update keys 34/35) a
    // from-genesis boot has no served Dijkstra array for — the genesis values, then every enacted
    // change. Every generation carries them (w35's file is exactly the four ref-script keys).
    final RefScriptCapSchedule refScriptCapSchedule =
        dijkstraGenesis.map(RefScriptCapSchedule::of).orElse(null);
    LOG.log(
        System.Logger.Level.WARNING,
        cfg.leios()
            ? "🌿 leios wire: "
                + leiosPrototype
                + " pop_dst="
                + leiosPopDst
                + " ("
                + dijkstraGenesis
                    .map(g -> g.describe(slotLengthMs, maxRankingBlockBodySize))
                    .orElse("no dijkstra-genesis beside the shelley genesis")
                + ")"
            : releasedFlaglessV12
                ? "🌿 leios wire: off (flagless 12.0.0 follower) — V12_0 era rules armed,"
                    + " pop_dst="
                    + leiosPopDst
                    + " ("
                    + dijkstraGenesis
                        .map(g -> g.describe(slotLengthMs, maxRankingBlockBodySize))
                        .orElse("no dijkstra-genesis beside the shelley genesis")
                    + "); no Leios prototype line, no N2N V17, no Leios production"
                : "🌿 leios: off (no --leios) — no generation armed (readers use NONE, not a Leios"
                + " generation), no BLS verifier, the Conway transaction-level projection; a tag-19"
                + " certificate is refused");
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

    // Peerless boot: a custom --network label (a devnet workbench label) with no --target resolves
    // to a magic-only target whose magic is the shelley genesis networkMagic — no upstream to dial
    // (FollowStage parks instead of self-dialling). Named networks resolve to their relay exactly
    // as
    // before; an unknown label with no genesis to take the magic from still refuses fail-closed.
    NetworkTarget target =
        targetSpec != null
            ? NetworkTarget.fromSpec(targetSpec)
            : NetworkTarget.resolveOrPeerless(
                network,
                shelleyGenesis
                    .map(g -> java.util.OptionalLong.of(g.networkMagic()))
                    .orElse(java.util.OptionalLong.empty()));
    if (targetSpec == null && target.isPeerless() && peers.isEmpty()) {
      // No --target and no --peers on a custom (workbench) label: the boot fell back to a
      // magic-only target whose magic is the shelley genesis networkMagic — no upstream to dial
      // (FollowStage parks instead of self-dialling). WARN, not INFO: an unseeded boot that
      // dials nothing and only serves locally would otherwise look like a stall. With --peers
      // present the multi-peer path dials them, so no warning fires there.
      LOG.log(
          System.Logger.Level.WARNING,
          "🫘 peerless fallback: network label '"
              + network
              + "' is not a named network and no --target was given, so this node dials nothing"
              + " (magic "
              + target.magic()
              + " from the shelley genesis) — serving the local chain only");
    }
    // w44 (rc-2026w44 publishes TxSubmissionLogicV2): which tx-submission inbound logic every
    // responder runs, from the network's node config (read once above), overridable by
    // --txsub-logic / -Dcardano.bean.txsub.logic; upstream's default V1 when the key is absent.
    // Installed before any responder starts; the boot line names the version and its source. The
    // configured roots — --peers, --target, and the --relay
    // backhaul links to our own relays — are V2's local roots (fast tier). A peerless target has
    // no host, so it is not a root.
    java.util.List<String> txSubmissionRoots = new java.util.ArrayList<>(configuredRoots);
    txSubmissionRoots.addAll(cfg.relays());
    if (targetSpec != null && !target.isPeerless()) {
      txSubmissionRoots.add(target.host() + ":" + target.port());
    }
    com.zw3rk.bean.node.relay.TxSubmissionLogicSelection.install(
        cfg.txSubmissionLogic(), nodeConfig, txSubmissionRoots);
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
    // #202: the one read of -Dcardano.bean.peer.vrfKeyBinding. A value other than
    // enforce|monitor|off throws here, aborting the boot before anything is served.
    final com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding =
        com.zw3rk.bean.consensus.VrfKeyBinding.parse(
            System.getProperty(com.zw3rk.bean.consensus.VrfKeyBinding.PROPERTY));
    LOG.log(
        System.Logger.Level.INFO,
        "🛡 peer-header posture: leadership="
            + PeerHeaderValidator.defaultLeadershipMode().name().toLowerCase(java.util.Locale.ROOT)
            + " vrfKeyBinding="
            + vrfKeyBinding.mode().name().toLowerCase(java.util.Locale.ROOT));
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
    installQuarantine(dbDir);
    // OWNER 2026-12-18 (B): on a producer, txids whose bodies broke a tx-submission2 session are
    // not fetched again for a while, so a relay re-offering them cannot cycle the backhaul after
    // the violation closes it. Other boots run without the set (PoisonTxIds javadoc).
    if (producerMode
        && Boolean.parseBoolean(System.getProperty("cardano.bean.txsub.poison.enabled", "true"))) {
      com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds.install(
          com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds.fromSystemProperties());
    }
    if (socket == null) {
      socket = dbDir.resolve("node.socket");
    }
    if (socket.getParent() != null) {
      Files.createDirectories(socket.getParent());
    }
    // P3-C: non-blocking background JIT warmup for the cold block #1. Strictly after
    // Ed25519.setBackend: installBootGuards (FullNodeMain.run, before this stage) installs the
    // libsodium verifier, and the warmup verifies a signature (which latches the verifier), so
    // launching it any earlier would risk latching the BouncyCastle default. Daemon,
    // best-effort (-Dcardano.bean.jitWarmup=false opts out).
    NodeJitWarmup.startAsync();
    return new BootConfig(
        admissionMode,
        ancillaryVkey,
        cfg,
        configuredRoots,
        conwayGenesis,
        dbDir,
        enforceBootstrapWitnesses,
        enforceExactChainExtensions,
        enforcePinnedSnapshotRoots,
        enforceValidation,
        genesisGovActionLifetime,
        genesisInjection,
        hotTarget,
        insecureSnapshot,
        leadershipIcal,
        ledgerPeerTarget,
        leiosParams,
        leiosParamsForEpoch,
        leiosParamsSchedule,
        refScriptCapSchedule,
        listenPort,
        metricsPort,
        network,
        peerGovernorMode,
        peers,
        poolKeysDirs,
        praos,
        producerMode,
        producerProtocolMajor,
        securityParamK,
        shelleyGenesis,
        resolvedShelleyGenesisFile,
        snapshotState,
        socket,
        target,
        warmPool,
        vrfKeyBinding,
        com.zw3rk.bean.node.sync.SyncTimers.fromSystemProperty(),
        nodeConfig);
  }

  /**
   * Item 4: the shelley genesis from {@code config.json}'s {@code ShelleyGenesisFile} when no
   * {@code --shelley-genesis} was passed. Adopted only when it resolves cleanly to a readable
   * file (relative to the config's directory unless absolute); anything else keeps the
   * historical null so boots and tests that rely on a missing shelley genesis failing behave
   * exactly as before.
   */
  private static Path shelleyGenesisFromConfig(NodeConfigFile nodeConfig) {
    if (nodeConfig == null || !nodeConfig.loaded()) {
      return null;
    }
    Path file;
    try {
      file =
          nodeConfig.resolveGenesisFile(
              NodeConfigFile.SHELLEY_GENESIS_FILE, "shelley-genesis.json", null);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 --node-config ShelleyGenesisFile is not a valid path (" + e + ") — ignoring");
      return null;
    }
    if (file != null && Files.isReadable(file)) {
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 shelley genesis from --node-config ShelleyGenesisFile: "
              + file
              + " (no --shelley-genesis given)");
      return file;
    }
    return null;
  }

  /**
   * WB-11 (Fable-B1-N3): the JVM-level twin of the wrapper's schedule refusal. A fork-scheduled
   * boot whose schedule is malformed throws instead of starting; an unscheduled boot, an unloaded
   * config, and a coherent earlier-born schedule all pass through. Package-visible for unit testing
   * the boot refusal without starting the node.
   */
  static void refuseMalformedSchedule(
      java.util.Map<?, ?> configKeys,
      boolean configLoaded,
      java.util.Optional<ShelleyGenesis> shelleyGenesis) {
    if (shelleyGenesis.isPresent() && configLoaded) {
      com.zw3rk.bean.node.genesis.BirthEra.Verdict birth =
          com.zw3rk.bean.node.genesis.BirthEra.infer(
              configKeys, shelleyGenesis.get().protocolMajor());
      if (com.zw3rk.bean.node.genesis.BirthEra.isScheduled(configKeys) && birth.malformed()) {
        throw new IllegalArgumentException("refusing to boot: " + birth.refusal());
      }
    }
  }

  /**
   * OWNER 2026-12-18: the raw bytes of every peer message that breaks a mini-protocol are kept for
   * analysis in {@code <db-dir>/quarantine} ({@link com.zw3rk.bean.network.mux.Quarantine}).
   * {@code -Dcardano.bean.quarantine.enabled=false} turns it off, {@code .dir} moves it; the caps
   * are {@code .maxItemBytes}, {@code .maxFiles}, {@code .maxTotalBytes} and {@code .queue}.
   */
  static void installQuarantine(Path dbDir) {
    String prefix = com.zw3rk.bean.network.mux.Quarantine.PROPERTY_PREFIX;
    if (!Boolean.parseBoolean(System.getProperty(prefix + "enabled", "true"))) {
      com.zw3rk.bean.network.mux.Quarantine.install(null);
      LOG.log(System.Logger.Level.INFO, "quarantine: disabled");
      return;
    }
    String override = System.getProperty(prefix + "dir");
    Path dir =
        (override == null || override.isBlank() ? dbDir.resolve("quarantine") : Path.of(override))
            .toAbsolutePath();
    com.zw3rk.bean.network.mux.Quarantine.Config config =
        com.zw3rk.bean.network.mux.Quarantine.Config.fromSystemProperties();
    com.zw3rk.bean.network.mux.Quarantine.install(
        com.zw3rk.bean.network.mux.Quarantine.onDisk(dir, config, BuildVersion.gitShort()));
    LOG.log(
        System.Logger.Level.INFO,
        "quarantine: "
            + dir
            + " (maxItemBytes="
            + config.maxItemBytes()
            + " maxFiles="
            + config.maxFiles()
            + " maxTotalBytes="
            + config.maxTotalBytes()
            + " queue="
            + config.queueCapacity()
            + ")");
  }
}
