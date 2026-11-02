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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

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
   */
  record Built(GenesisParamState state, String why) {
    static Built notBuilt(String why) {
      return new Built(null, why);
    }
  }

  /**
   * Build B1's state from the genesis files beside {@code shelleyGenesisFile}. The era path is an
   * assumption bean cannot check (it reads no {@code Test*HardForkAtEpoch}): a shelley genesis that
   * states protocol major 12 and a dijkstra genesis with the rc-2026w41 keys mean a chain born in
   * the Dijkstra era, every earlier era crossed at slot 0. Never throws.
   */
  static Built build(Path shelleyGenesisFile, ShelleyGenesis shelley) {
    if (shelleyGenesisFile == null || shelley == null) {
      return Built.notBuilt("no shelley genesis file");
    }
    try {
      if (shelley.protocolMajor() != ASSUMED_MAJOR) {
        return Built.notBuilt(
            "shelley-genesis protocol major " + shelley.protocolMajor() + " is not 12");
      }
      return new Built(
          new GenesisParamState(
              com.zw3rk.bean.ledger.conway.GenesisPParams.build(
                  GenesisParamInputs.readSiblings(shelleyGenesisFile, shelley))),
          null);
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

  private long currentEpoch;
  private String currentHash;
  private long changes;

  private FromGenesisParamFollower(GenesisParamState state, Mempool mempool) {
    this.state = state;
    this.mempool = mempool;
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
    f.apply(0, "boot");
    return f;
  }

  /** As {@link #arm} for a test: a state built elsewhere, no override read. */
  static FromGenesisParamFollower armForTesting(GenesisParamState state, Mempool mempool) {
    FromGenesisParamFollower f = new FromGenesisParamFollower(state, mempool);
    f.apply(0, "boot");
    return f;
  }

  /** The state this follower folds; the B1 shadow reads it. */
  GenesisParamState state() {
    return state;
  }

  /** The RATIFY monitor's enacted updates for the ENTERING {@code epoch} (every boundary). */
  public synchronized void onEnacted(long epoch, List<byte[]> updates) {
    state.enact(epoch, updates);
    apply(epoch, "enacted");
  }

  /** The protocol version the monitor enacted, in force from {@code epoch}. */
  public synchronized void onVersion(long epoch, Governance.ProtocolVersion version) {
    // The mempool takes its major from its own sources (the enacted-major sink, the Dijkstra tip);
    // the version only keeps the folded array whole for the hash and the shadow.
    state.enactVersion(epoch, version.major(), version.minor());
  }

  /** A rollback to a point in {@code epoch}: boundaries after it are undone. */
  public synchronized void onRollback(long epoch) {
    state.discardAfter(epoch);
    apply(epoch, "rollback");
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

  private void apply(long epoch, String why) {
    byte[] array = state.enactedArrayFor(epoch);
    ProtocolParams next = SnapshotLoader.protocolParamsFromArray(array);
    String hash = HEX.formatHex(Blake2b.hash256(array));
    boolean changed = !next.equals(current);
    long previousEpoch = currentEpoch;
    currentEpoch = epoch;
    currentHash = hash;
    if (!changed) {
      return;
    }
    ProtocolParams previous = current;
    current = next;
    changes++;
    mempool.setProtocolParams(next);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            Locale.ROOT,
            "🌿 PPARAMS-SOURCE from-genesis mempool: source=%s (%s) epoch=%d hash=%s minFee %d/%d,"
                + " maxTxSize %d, maxBlockBodySize %d, maxTxExUnits %d/%d, maxBlockExUnits %d/%d,"
                + " coinsPerUTxOByte %d, collateral %d%%/%d, ref-script caps %d/block %d/tx%s",
            NETWORK,
            previous == null
                ? "genesis files + enacted ParameterChange; replaces the shelley-genesis scalars"
                : why + " (was epoch " + previousEpoch + ")",
            epoch,
            hash,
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
}
