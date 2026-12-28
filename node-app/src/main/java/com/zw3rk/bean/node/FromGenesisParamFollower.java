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

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The from-genesis mempool runs on the network's CURRENT protocol parameters (OWNER 2026-11-02:
 * "bean defaults to the network's protocol parameters, like upstream"). Before this, a from-genesis
 * boot armed its mempool with the shelley-genesis scalars, frozen for the life of the process
 * (BEAN-AR-20260818-23): no Alonzo-to-Dijkstra parameter (cost models, prices, execution-unit caps,
 * collateral, min-UTxO, ...) and no enacted {@code ParameterChange} except the two reference-script
 * caps.
 *
 * <p>The source is B1's {@link GenesisParamState}: the parameters the genesis files give a chain
 * born in the Dijkstra era (upstream's era translations), with every {@code ParameterChange} the
 * RATIFY monitor enacted folded in, keyed by the ENTERING epoch ({@link
 * GenesisParamState#enactedArrayFor}: every enacted key, as the ledger holds them). This class owns
 * the fold: {@link #onEnacted}, {@link #onVersion} and {@link #onRollback} are the only writers of
 * the state; the B1 shadow reads the same state.
 *
 * <p><b>The moment.</b> Upstream's mempool validates against the ledger state of its tip, ticked to
 * {@code succ (tip slot)} (ouroboros-consensus {@code Mempool/Impl/Common.hs}, {@code
 * tickLedgerState (ForgeInUnknownSlot st)}); a tick into a new epoch runs the EPOCH rule, which
 * installs the enacted parameters ({@code cgsCurPParamsL .~ nextEpochPParams}, cardano-ledger
 * {@code Dijkstra/Rules/Epoch.hs}). The mempool re-syncs on every tip change. The RATIFY monitor
 * feeds {@link #onEnacted} while the ledger tracker crosses INTO an epoch, i.e. while the first
 * block of that epoch is folded, so the mempool takes the new values with the first block of the
 * epoch, which is the tip at which upstream's ticked state is in that epoch too. (The one edge is a
 * tip in the last slot of an epoch, whose successor slot upstream already ticks across; a forge
 * there is the ledger-behind-forge-epoch case, which forges an empty body.)
 *
 * <p><b>The window before the first block of an epoch.</b> From the wall-clock start of an epoch
 * that enacts a change until its first block is folded, the mempool still judges under the previous
 * epoch's parameters, as upstream's (its tip is still in the old epoch). In that window a
 * transaction valid only under the new values is refused (a client resubmits it after the first
 * block), and one the new values make invalid can still be admitted; it is dropped by the rebuild
 * at the first block, and bean's own forge in that window signs an empty body (ledger behind the
 * forge epoch), so it never packs one. The rebuild itself runs on the fold thread under the RATIFY
 * monitor's lock; its time is in the change line ({@code rebuild held=N->M took=T ms}) and in
 * {@code bean_fromgenesis_pparams_last_rebuild_nanos}.
 *
 * <p>Every change goes through {@link Mempool#setProtocolParams}, the same path a snapshot boot's
 * enactment takes: it withholds the forge view, rebuilds the held set against the new parameters
 * (dropping what became invalid) and marks the incremental fast path unsafe until that rebuild (E42
 * Fix 2's {@link Mempool#rollbackRevalidateDeferrable} reads that mark). The mempool is only
 * touched when the decoded parameters change, so an epoch that enacts nothing costs nothing.
 *
 * <p>An explicit override keeps the old frozen posture: {@code
 * -Dcardano.bean.fromgenesis.pparams=genesis-scalars}.
 *
 * <p>Thread-safe: the follow thread writes (under the RATIFY monitor's lock), the forge and the
 * metrics read.
 */
public final class FromGenesisParamFollower {

  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  /** The override: {@code network} (default) or {@code genesis-scalars} (the frozen posture). */
  static final String PROPERTY = "cardano.bean.fromgenesis.pparams";

  static final String NETWORK = "network";
  static final String GENESIS_SCALARS = "genesis-scalars";

  /** The protocol major a chain born in the Dijkstra era states in its shelley genesis. */
  static final long ASSUMED_MAJOR = 12;

  private static final HexFormat HEX = HexFormat.of();

  /**
   * B1's state for a from-genesis boot, or why there is none.
   *
   * @param state the state, or {@code null}
   * @param why the reason it was not built, or {@code null} when it was
   * @param birth the schedule's birth era the state was built for, empty when unbuilt: the
   *     mempool's transaction-decoder floor (upstream decodes by era, not by the enacted major)
   */
  record Built(GenesisParamState state, String why, Optional<Era> birth) {
    static Built notBuilt(String why) {
      return new Built(null, why, Optional.empty());
    }
  }

  /**
   * Build B1's state from the genesis files beside {@code shelleyGenesisFile}. The birth era is
   * inferred from the staged node config's {@code Test*HardForkAtEpoch} schedule ({@link
   * com.zw3rk.bean.node.genesis.BirthEra} — the same rule the wrapper enforces, read from the
   * {@code config.json} sibling the wrapper stages); without that sibling the legacy rule judges
   * the genesis major alone. A Dijkstra birth (major 12 with a W42 dijkstra genesis) builds the
   * 54-entry Dijkstra state; a Conway birth builds the 31-entry Conway state from the alonzo (cost
   * models) and conway (governance) siblings. Never throws, except for a declared {@code
   * *GenesisHash} mismatch, which refuses the boot fail-closed instead of degrading to the frozen
   * scalars.
   */
  static Built build(Path shelleyGenesisFile, ShelleyGenesis shelley) {
    if (shelleyGenesisFile == null || shelley == null) {
      return Built.notBuilt("no shelley genesis file");
    }
    return build(
        shelleyGenesisFile,
        shelley,
        com.zw3rk.bean.node.NodeConfigFile.locate(null, System::getProperty, shelleyGenesisFile));
  }

  /**
   * As {@link #build(Path, ShelleyGenesis)}, reading the schedule from the boot's already-located
   * {@code nodeConfig} ({@code --node-config}, the property, else the sibling) instead of
   * re-locating the sibling: the forge consults the same object, so B1 and the forge never judge
   * different schedules. Never throws.
   */
  static Built build(
      Path shelleyGenesisFile,
      ShelleyGenesis shelley,
      com.zw3rk.bean.node.NodeConfigFile nodeConfig) {
    if (shelleyGenesisFile == null || shelley == null) {
      return Built.notBuilt("no shelley genesis file");
    }
    try {
      if (nodeConfig == null
          || nodeConfig.state() == com.zw3rk.bean.node.NodeConfigFile.State.FAILED) {
        return Built.notBuilt(
            "node config unusable: " + (nodeConfig == null ? "none" : nodeConfig.problem()));
      }
      // Item 5: a declared ShelleyGenesisHash is verified against the raw file bytes before
      // anything is built from the file — a mismatch refuses the boot below, it never degrades
      // to the frozen scalars.
      verifyShelleyHash(shelleyGenesisFile, nodeConfig);
      com.zw3rk.bean.node.genesis.BirthEra.Verdict birth =
          com.zw3rk.bean.node.genesis.BirthEra.infer(
              nodeConfig.loaded() ? nodeConfig.keys() : null, shelley.protocolMajor());
      if (birth.birth().isEmpty()) {
        return Built.notBuilt(birth.refusal());
      }
      if (birth.birth().get() == Era.DIJKSTRA) {
        return new Built(
            new GenesisParamState(
                com.zw3rk.bean.ledger.conway.GenesisPParams.build(
                    GenesisParamInputs.readSiblings(shelleyGenesisFile, shelley, nodeConfig))),
            null,
            birth.birth());
      }
      return new Built(
          new GenesisParamState(
              com.zw3rk.bean.ledger.conway.GenesisPParams.buildConway(
                  GenesisParamInputs.readConwaySiblings(shelleyGenesisFile, shelley, nodeConfig)),
              dijkstraCostModels(shelleyGenesisFile, nodeConfig),
              GenesisParamInputs.dijkstraTailEntries(shelleyGenesisFile, nodeConfig).orElse(null)),
          null,
          birth.birth());
    } catch (com.zw3rk.bean.node.NodeConfigFile.GenesisHashMismatchException mismatch) {
      throw mismatch;
    } catch (IOException | RuntimeException e) {
      return Built.notBuilt(e.getMessage() == null ? e.toString() : e.getMessage());
    }
  }

  /**
   * The Conway to Dijkstra cost-model translation a Conway-born chain applies when a hard fork
   * takes it into Dijkstra (upstream's {@code upgradeDijkstraPParams}): the staged dijkstra
   * genesis's PlutusV4 vector over the Conway cost models. {@code null} when no dijkstra genesis
   * is staged or it carries no PlutusV4 vector (a pre-rc-2026w41 document). A named but
   * unreadable, unparsable or hash-mismatched file throws, as every other genesis read here.
   */
  static java.util.function.UnaryOperator<byte[]> dijkstraCostModels(
      Path shelleyGenesisFile, com.zw3rk.bean.node.NodeConfigFile nodeConfig) throws IOException {
    return com.zw3rk.bean.node.genesis.DijkstraGenesis.readSibling(shelleyGenesisFile, nodeConfig)
        .flatMap(com.zw3rk.bean.node.genesis.DijkstraGenesis::w41)
        .<java.util.function.UnaryOperator<byte[]>>map(w41 -> w41::costModelsAtTranslation)
        .orElse(null);
  }

  /**
   * Item 5: fail closed when {@code config.json} pins the shelley genesis hash and the file's
   * raw bytes differ. Read here (the parsed {@link ShelleyGenesis} no longer carries the bytes),
   * so a B1 boot never folds parameters from a different genesis than the operator pinned.
   */
  private static void verifyShelleyHash(
      Path shelleyGenesisFile, com.zw3rk.bean.node.NodeConfigFile nodeConfig)
      throws IOException {
    if (nodeConfig == null
        || nodeConfig
            .protocolTextValue(com.zw3rk.bean.node.NodeConfigFile.SHELLEY_GENESIS_HASH)
            .isEmpty()) {
      return;
    }
    com.zw3rk.bean.node.NodeConfigFile.verifyGenesisHash(
        nodeConfig,
        com.zw3rk.bean.node.NodeConfigFile.SHELLEY_GENESIS_HASH,
        java.nio.file.Files.readAllBytes(shelleyGenesisFile),
        shelleyGenesisFile.toString());
  }

  /**
   * Chains that complete the era translations to Conway at genesis: the workbench's epoch-zero
   * hard-fork profiles, which start below Conway (the v8-preview bench-plutus overlay starts at
   * shelley major 8) and are Conway from the first block. The gate is the Dijkstra era below, not
   * a floor: the translations always walk from shelley, and a file without the conway-genesis
   * sibling is refused when it is read ({@link GenesisParamInputs#readConwaySiblings}), never
   * here — so a genuine Babbage-only chain still builds no state.
   */
  static boolean bornInConway(ShelleyGenesis shelley) {
    return shelley.protocolMajor() < ASSUMED_MAJOR;
  }

  /** Build the Conway seed from the same files the workbench supplies. Never throws. */
  static Built buildConway(Path shelleyGenesisFile, ShelleyGenesis shelley) {
    if (!bornInConway(shelley)) {
      return Built.notBuilt("not a Conway genesis boot");
    }
    try {
      return new Built(
          new GenesisParamState(
              com.zw3rk.bean.ledger.conway.GenesisPParams.buildConway(
                  GenesisParamInputs.readConwaySiblings(shelleyGenesisFile, shelley))),
          null,
          Optional.of(Era.CONWAY));
    } catch (IOException | RuntimeException e) {
      return Built.notBuilt(e.getMessage() == null ? e.toString() : e.getMessage());
    }
  }

  /** Whether the override asks for the frozen genesis scalars. */
  static boolean overriddenToGenesisScalars() {
    return GENESIS_SCALARS.equalsIgnoreCase(System.getProperty(PROPERTY, NETWORK).trim());
  }

  private final GenesisParamState state;
  private final Mempool mempool;

  /** What the mempool was last handed, and for which entering epoch. */
  private ProtocolParams current;

  // Written under this monitor; volatile so /metrics never waits for a rebuild (it holds the lock).
  private volatile long currentEpoch;
  private String currentHash;
  private volatile long changes;

  /** Boundaries whose parameters did not decode: the mempool kept the previous set (ERROR). */
  private volatile long decodeFailures;

  /** Changes the mempool could not take (not under full validation): retried at the next apply. */
  private volatile long notApplied;

  /** M1: the last and the summed time {@link Mempool#setProtocolParams} (its rebuild) took. */
  private volatile long lastRebuildNanos;

  private volatile long rebuildNanosTotal;

  private FromGenesisParamFollower(GenesisParamState state, Mempool mempool) {
    this.state = state;
    this.mempool = mempool;
    register();
  }

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static com.zw3rk.bean.node.perf.MetricsSections.Registration registration;

  private void register() {
    synchronized (FromGenesisParamFollower.class) {
      if (registration != null) {
        registration.close();
      }
      registration =
          com.zw3rk.bean.node.perf.MetricsSections.shared()
              .register("fromgenesis-pparams", this::prometheus);
    }
  }

  /**
   * Hand the from-genesis mempool the network's parameters at genesis and follow every enactment
   * from here, or log why not and return {@code null} (the mempool then keeps what it was armed
   * with, frozen). Call before the boot re-fold feeds the RATIFY monitor, so the re-fold brings the
   * mempool to the tip's epoch.
   *
   * @param built B1's state for this boot
   * @param mempool the node's mempool
   * @param armedFromGenesis whether {@link FullNodeMain#armFromGenesisMempool} armed it
   */
  static FromGenesisParamFollower arm(Built built, Mempool mempool, boolean armedFromGenesis) {
    // WB-11 (Astra final N2): the floor describes the ledger era, not the parameter source — arm
    // it from the boot's birth era whatever the parameter source is. The GENESIS_SCALARS override
    // and the tracker-less path keep frozen scalars, but the chain is still born in its era, so
    // Conway shapes still admit there.
    if (mempool != null && built != null) {
      built.birth().ifPresent(b -> mempool.setDecodeFloorMajor(b.protocolMajorLow()));
    }
    String why = null;
    if (mempool == null || !armedFromGenesis) {
      why = "the mempool was not armed from genesis";
    } else if (overriddenToGenesisScalars()) {
      why = "overridden (-D" + PROPERTY + "=" + GENESIS_SCALARS + ")";
    } else if (built == null || built.state() == null) {
      why = "no network parameter state: " + (built == null ? "not built" : built.why());
    }
    if (why != null) {
      if (mempool != null && armedFromGenesis) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠️  PPARAMS-SOURCE from-genesis mempool: source="
                + GENESIS_SCALARS
                + " (frozen: the shelley-genesis scalars and the reference-script caps only; an"
                + " enacted protocol-parameter update is NOT followed, BEAN-AR-20260818-23)"
                + " because "
                + why);
      }
      return null;
    }
    FromGenesisParamFollower f = new FromGenesisParamFollower(built.state(), mempool);
    // WB-11: upstream decodes transactions by era, not by the enacted ledger major (consensus
    // FromCBOR (GenTx (ShelleyBlock ... era)) decodes with eraDecoder @era): on a Conway-born
    // chain at ledger major 8 the Conway decoder reads, so Conway shapes (tag-258 sets,
    // map-form redeemers, Conway certificates) admit. The floor also drives the era-indexed
    // validation rules (withdrawals-delegated, script-integrity defaults, output addresses);
    // only the version-gated rules (bootstrap phase, DRep thresholds, cost-model variants)
    // keep seeing the enacted major. (Armed above, before the source checks, so every
    // parameter source gets it.)
    f.birth = built.birth();
    f.apply(0, "boot");
    return f;
  }

  /**
   * The schedule's birth era this follower was armed for, empty when unbuilt: the era floor for the
   * transaction decoder and the era-indexed block rules (upstream decodes and enforces those by
   * era, not by the enacted ledger major). Guarded by this monitor.
   */
  private Optional<Era> birth = Optional.empty();

  /** The {@link #birth} era, for the block validator the boot attaches. Never null. */
  synchronized Optional<Era> birthEra() {
    return birth;
  }

  /** As {@link #arm} for a test: a state built elsewhere, no override read. */
  static FromGenesisParamFollower armForTesting(GenesisParamState state, Mempool mempool) {
    FromGenesisParamFollower f = new FromGenesisParamFollower(state, mempool);
    f.apply(0, "boot");
    return f;
  }

  // B5: the MONITOR block validator the from-genesis boot builds beside the mempool. It judges
  // blocks under the same network parameters, per entering epoch. Guarded by this monitor.
  private BlockValidator blockValidator;

  /** What the validator was last handed; null forces the next apply to hand it over. */
  private ProtocolParams validatorParams;

  /** The array behind {@link #current}'s epoch, kept so an attach can hand it over at once. */
  private byte[] lastArray;

  private long lastArrayEpoch;

  /**
   * B5: also hand every parameter set to {@code validator} (the from-genesis MONITOR block
   * validator), the one now in force at once and every change after. Upstream validates each block
   * under the ledger state's own parameters; a validator left on the genesis scalars would count
   * false divergences against every enacted change. {@code null} detaches.
   */
  synchronized void attachBlockValidator(BlockValidator validator) {
    this.blockValidator = validator;
    this.validatorParams = null;
    if (validator != null) {
      // Review of B5: the MONITOR validator judges at the ENACTED major (12 on magic-164), not
      // at DEFAULT_PROTOCOL_MAJOR; an unreadable array reads as unknown (the validator's default).
      final java.util.function.LongSupplier major = enactedProtocolMajor();
      validator.setEnactedProtocolMajor(
          () -> {
            try {
              return Math.toIntExact(major.getAsLong());
            } catch (RuntimeException unreadable) {
              return null;
            }
          });
      // WB-11: the era floor for the era-indexed rules (upstream enforces those by era): on a
      // Conway-born chain at ledger major 8 the per-block ref-script cap still binds.
      int floor = birth.map(Era::protocolMajorLow).orElse(0);
      validator.setEraFloorMajor(floor);
    }
    if (validator != null && lastArray != null) {
      pushToValidator(lastArrayEpoch, lastArray, SnapshotLoader.protocolParamsFromArray(lastArray));
    }
  }

  private void pushToValidator(long epoch, byte[] array, ProtocolParams next) {
    if (blockValidator == null || next.equals(validatorParams)) {
      return;
    }
    Integer major = null;
    try {
      major = Math.toIntExact(Enact.protocolVersionOf(array).major());
    } catch (RuntimeException unreadable) {
      // records the parameters without a major; those epochs keep the validator's live major
    }
    blockValidator.refreshProtocolParams(epoch, next, major);
    validatorParams = next;
  }

  /**
   * C5-PP B1: the parameter array a block in {@code epoch} (ahead of the tip) is judged under: this
   * follower's network parameters with the {@code ParameterChange} updates {@code monitor} decided
   * for that boundary, and the protocol version it decided. Upstream ticks the ledger across the
   * boundary before the block, so the first block of an epoch is judged under what EPOCH installs
   * (cardano-ledger a8202cd7f3 Conway/Rules/Epoch.hs:327). The monitor's own decided array cannot
   * stand in: on a from-genesis boot its holder starts from the built-in mainnet Conway baseline
   * plus the conway-genesis keys (GovernanceBoot, ConwayGenesis.conwayPParams), not the network's.
   * Empty when the monitor has no decision for the boundary (no pulser, or a tally that throws),
   * which the validator treats as unknown parameters, never as the latest known ones.
   */
  Optional<byte[]> decidedArrayFor(long epoch, RatifyMonitor monitor) {
    Optional<LedgerStateTracker.BoundaryGovernance> decided =
        monitor.boundaryGovernanceForEpoch(epoch);
    if (decided.isEmpty() || decided.get() == LedgerStateTracker.BoundaryGovernance.NONE) {
      return Optional.empty(); // NONE: the boundary is skipped or its tally threw
    }
    try {
      Optional<byte[]> decidedArray = monitor.decidedPParamsForEpoch(epoch);
      Optional<Governance.ProtocolVersion> version = decidedArray.map(Enact::protocolVersionOf);
      byte[] array =
          state.previewEnactedArray(
              epoch,
              decided.get().parameterUpdates(),
              version.isPresent()
                  ? java.util.OptionalLong.of(version.get().major())
                  : java.util.OptionalLong.empty());
      if (version.isPresent()) {
        array = Enact.applyHardFork(array, version.get());
      }
      return Optional.of(array);
    } catch (RuntimeException unreadable) {
      return Optional.empty();
    }
  }

  /** The state this follower folds; the B1 shadow reads it. */
  GenesisParamState state() {
    return state;
  }

  /**
   * The RATIFY monitor's enacted updates for the ENTERING {@code epoch} (every boundary). A set
   * that does not decode is counted and logged at ERROR, the mempool keeps the previous set, and
   * the failure is rethrown so the monitor's own failure accounting sees it.
   */
  public synchronized void onEnacted(long epoch, List<byte[]> updates) {
    state.enact(epoch, updates);
    apply(epoch, "enacted");
  }

  /** The protocol version the monitor enacted, in force from {@code epoch}. */
  public synchronized void onVersion(long epoch, Governance.ProtocolVersion version) {
    // The mempool takes its major from its own sources (the enacted-major sink, the Dijkstra tip);
    // the version only keeps the folded array whole for the hash and the shadow. A version that
    // moves the Conway to Dijkstra translation changes the cost models in force from this epoch
    // (PlutusV4): the monitor reports it after the boundary's updates were applied, so hand the
    // mempool and the validator the translated parameters now rather than at the next boundary.
    if (state.enactVersion(epoch, version.major(), version.minor())) {
      apply(Math.max(epoch, currentEpoch), "dijkstra translation");
    }
  }

  /** A rollback to a point in {@code epoch}: boundaries after it are undone. */
  public synchronized void onRollback(long epoch) {
    state.discardAfter(epoch);
    if (blockValidator != null) {
      blockValidator.discardProtocolParamsAfter(epoch); // B5: boundaries after it are undone
      validatorParams = null;
    }
    apply(epoch, "rollback");
  }

  /**
   * ZD58: the ENACTED protocol major for the K-OBSOLETE envelope check on a snapshot-less boot,
   * where no served pparams exist. It reads the folded enacted array at the entering epoch the
   * follower is at, so an enacted hard-fork initiation shows here as the monitor enacts it. An
   * array that cannot be read throws; the header checks treat that as "unknown" and fail open.
   */
  java.util.function.LongSupplier enactedProtocolMajor() {
    return () ->
        com.zw3rk.bean.ledger.conway.Enact.protocolVersionOf(state.enactedArrayFor(currentEpoch()))
            .major();
  }

  /**
   * ZD58: the {@code maxBlockHeaderSize} in force, for the HDR27-1 envelope check on a
   * snapshot-less boot. 0 (the check's "unknown") before the follower has handed out parameters.
   */
  java.util.function.LongSupplier maxBlockHeaderSize() {
    return () -> {
      ProtocolParams params = current();
      return params == null ? 0L : params.maxBlockHeaderSize();
    };
  }

  /** The parameters the mempool was last handed. */
  public synchronized ProtocolParams current() {
    return current;
  }

  /** The entering epoch {@link #current} is for. */
  public synchronized long currentEpoch() {
    return currentEpoch;
  }

  /** How many times the mempool was handed new parameters (the boot counts as the first). */
  public synchronized long changes() {
    return changes;
  }

  /** Blake2b-256 of the enacted parameter array, hex; the boot and change lines print it. */
  public synchronized String currentHash() {
    return currentHash;
  }

  /** Boundaries whose parameter array did not decode. */
  public synchronized long decodeFailures() {
    return decodeFailures;
  }

  /** Changes the mempool could not take because it was not under full validation. */
  public synchronized long notApplied() {
    return notApplied;
  }

  private void apply(long epoch, String why) {
    byte[] array;
    ProtocolParams next;
    try {
      array = state.enactedArrayFor(epoch);
      next = SnapshotLoader.protocolParamsFromArray(array);
    } catch (RuntimeException e) {
      decodeFailures++;
      LOG.log(
          System.Logger.Level.ERROR,
          "❌ PPARAMS-SOURCE from-genesis mempool: the parameters in force from epoch "
              + epoch
              + " do not decode ("
              + why
              + "); the mempool KEEPS the epoch-"
              + currentEpoch
              + " set, which is now stale (decode failures so far: "
              + decodeFailures
              + "): "
              + e);
      throw e;
    }
    lastArray = array;
    lastArrayEpoch = epoch;
    pushToValidator(epoch, array, next);
    String hash = HEX.formatHex(Blake2b.hash256(array));
    if (next.equals(current)) {
      currentEpoch = epoch;
      currentHash = hash;
      return;
    }
    if (!mempool.isFullValidationEnabled()) {
      // setProtocolParams is a no-op outside full validation: nothing is recorded, the next
      // boundary (or rollback) tries again.
      notApplied++;
      LOG.log(
          System.Logger.Level.WARNING,
          "PPARAMS-SOURCE from-genesis mempool: epoch "
              + epoch
              + " parameters NOT applied: the mempool is not under full validation (not applied so"
              + " far: "
              + notApplied
              + ")");
      return;
    }
    int heldBefore = mempool.size();
    long t0 = System.nanoTime();
    mempool.setProtocolParams(next);
    long took = System.nanoTime() - t0;
    lastRebuildNanos = took;
    rebuildNanosTotal += took;
    ProtocolParams previous = current;
    long previousEpoch = currentEpoch;
    current = next;
    currentEpoch = epoch;
    currentHash = hash;
    changes++;
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            Locale.ROOT,
            "🌿 PPARAMS-SOURCE from-genesis mempool: source=%s (%s) epoch=%d hash=%s rebuild"
                + " held=%d->%d took=%.1f ms; minFee %d/%d,"
                + " maxTxSize %d, maxBlockBodySize %d, maxTxExUnits %d/%d, maxBlockExUnits %d/%d,"
                + " coinsPerUTxOByte %d, collateral %d%%/%d, ref-script caps %d/block %d/tx%s",
            NETWORK,
            previous == null
                ? "genesis files + enacted ParameterChange; replaces the shelley-genesis scalars"
                : why + " (was epoch " + previousEpoch + ")",
            epoch,
            hash,
            heldBefore,
            mempool.size(),
            took / 1e6,
            next.minFeeA(),
            next.minFeeB(),
            next.maxTxSize(),
            next.maxBlockBodySize(),
            next.maxTxExUnitsMem(),
            next.maxTxExUnitsSteps(),
            next.maxBlockExUnitsMem(),
            next.maxBlockExUnitsSteps(),
            next.coinsPerUtxoByte(),
            next.collateralPercentage(),
            next.maxCollateralInputs(),
            next.refScriptSizeCapPerBlock(),
            next.refScriptSizeCapPerTx(),
            state.changeEpochs().isEmpty() ? "" : "; change epochs " + state.changeEpochs()));
  }

  /**
   * The follower's section of {@code /metrics}. Not synchronized: the monitor is held through a
   * parameter change's rebuild (seconds at a full mempool), and a scrape must not wait for it. Each
   * value is a volatile read; the set may straddle one change.
   */
  String prometheus() {
    StringBuilder out = new StringBuilder();
    metric(
        out,
        "bean_fromgenesis_pparams_changes_total",
        "counter",
        "Parameter sets handed to the from-genesis mempool (the boot hand-over counts).",
        changes);
    metric(
        out,
        "bean_fromgenesis_pparams_epoch",
        "gauge",
        "The entering epoch the mempool's parameters are in force from.",
        currentEpoch);
    metric(
        out,
        "bean_fromgenesis_pparams_decode_failures_total",
        "counter",
        "Boundaries whose parameter array did not decode; the mempool kept a stale set.",
        decodeFailures);
    metric(
        out,
        "bean_fromgenesis_pparams_not_applied_total",
        "counter",
        "Changes the mempool could not take (not under full validation).",
        notApplied);
    metric(
        out,
        "bean_fromgenesis_pparams_last_rebuild_nanos",
        "gauge",
        "Time the last parameter change's mempool rebuild took (on the fold thread).",
        lastRebuildNanos);
    metric(
        out,
        "bean_fromgenesis_pparams_rebuild_nanos_total",
        "counter",
        "Time all parameter-change rebuilds took.",
        rebuildNanosTotal);
    return out.toString();
  }

  private static void metric(StringBuilder out, String name, String type, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    out.append(name).append(' ').append(v).append('\n');
  }
}
