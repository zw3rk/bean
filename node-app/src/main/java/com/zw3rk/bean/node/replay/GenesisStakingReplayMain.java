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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;

/**
 * The from-genesis recurring-RATIFY certification driver — the turnkey tool behind {@code make
 * genesis-ratify} (lode/plan/staking-ledger-from-genesis.md #47). It seeds the genesis money pots +
 * reward params (shelley-genesis), the initial committee (conway-genesis), then replays a local
 * ImmutableDb in chain order through {@link GenesisStakingReplay} — folding the multi-era staking +
 * governance state and, at every Conway epoch boundary, <b>applying the recurring enactment</b> (the
 * flip's behavior) and printing the served pparams + enacted action ids. An operator diffs that
 * per-epoch candidate against a stock {@code cardano-node} oracle on the same db to certify the flip.
 *
 * <pre>
 *   --immutable &lt;dir&gt;          the ImmutableDb chunk directory (…/db/immutable)
 *   --shelley-genesis &lt;file&gt;   shelley-genesis.json (maxSupply, epoch length, reward params)
 *   --byron-genesis &lt;file&gt;     byron-genesis.json (the genesis-funded ADA → initial reserves)
 *   --conway-genesis &lt;file&gt;    conway-genesis.json (the initial constitutional committee)
 *   --network &lt;name&gt;           preview | preprod | mainnet (the epoch schedule)
 *   --pparams &lt;hex&gt;            served Conway pparams to SEED the recurring enactment (e.g. a node's
 *                              `query protocol-parameters` at --ratify-from); omit to replay state
 *                              only (no RATIFY candidate)
 *   --ratify-from &lt;epoch&gt;      enable the recurring enactment from this epoch (default: never)
 *   --chunks &lt;N&gt;               stop after chunk N-1 (default: all)
 * </pre>
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by its own {@code main()} only. Its output is
 * a replay report — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class GenesisStakingReplayMain {

  private static final System.Logger LOG =
      System.getLogger(GenesisStakingReplayMain.class.getName());

  private static final HexFormat HEX = HexFormat.of();

  private GenesisStakingReplayMain() {}

  public static void main(String[] args) throws Exception {
    Path immutable = null;
    Path shelleyGenesisFile = null;
    Path byronGenesisFile = null;
    Path conwayGenesisFile = null;
    Path alonzoGenesisFile = null;
    String network = "preview";
    byte[] seedPParams = null;
    long ratifyFromEpoch = Long.MAX_VALUE;
    long conwayProtocolMajor = 10; // deployed-Conway PV at the seed epoch (override per network/epoch)
    int maxChunks = Integer.MAX_VALUE;
    for (int i = 0; i < args.length; i++) {
      if (args[i].isEmpty()) {
        continue; // tolerate empty tokens from the Makefile's optional flag segments
      }
      switch (args[i]) {
        case "--immutable" -> immutable = Path.of(args[++i]);
        case "--shelley-genesis" -> shelleyGenesisFile = Path.of(args[++i]);
        case "--byron-genesis" -> byronGenesisFile = Path.of(args[++i]);
        case "--conway-genesis" -> conwayGenesisFile = Path.of(args[++i]);
        case "--alonzo-genesis" -> alonzoGenesisFile = Path.of(args[++i]);
        case "--network" -> network = args[++i];
        case "--pparams" -> seedPParams = HEX.parseHex(args[++i]);
        case "--ratify-from" -> ratifyFromEpoch = Long.parseLong(args[++i]);
        case "--conway-pv" -> conwayProtocolMajor = Long.parseLong(args[++i]);
        case "--chunks" -> maxChunks = Integer.parseInt(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (immutable == null || shelleyGenesisFile == null || byronGenesisFile == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: GenesisStakingReplayMain --immutable <dir> --shelley-genesis <file>"
              + " --byron-genesis <file> [--conway-genesis <file>] [--network <name>]"
              + " [--pparams <hex> --ratify-from <epoch>] [--chunks N]");
      System.exit(2);
      return;
    }

    NativeCrypto.installLibsodiumBlake2b(); // byte-identical, faster per-block header hashing

    ShelleyGenesis shelley = ShelleyGenesis.parse(Files.readString(shelleyGenesisFile));
    ByronGenesis byron = ByronGenesis.parse(Files.readString(byronGenesisFile));
    // Reserves at the Byron→Shelley boundary = max supply less the ADA funded at genesis (the Byron
    // total is conserved across the boundary). Treasury + fees start at zero.
    long reserves = shelley.maxLovelaceSupply() - byron.totalGenesisLovelace();
    Pots genesisPots = new Pots(0L, reserves, 0L);

    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    LedgerState ledger = new LedgerState();
    // Monotonic replay (never rolls back) → minimal checkpoint history, so the tracker does not
    // retain ~k copies of the staker→DRep delegation state (several GB at Preprod scale → OOM).
    GovernanceTracker governance = GovernanceTracker.forMonotonicReplay();
    GenesisStakingReplay replay = new GenesisStakingReplay(ledger, governance, epochs);
    replay.seedGenesis();
    // With the genesis itself, so the reward parameters follow the chain's pre-Conway updates in
    // every mode of this driver, the reward-only and the external-seed one included (N28).
    replay.enableRewards(shelley, genesisPots);
    // P37: the replay's coin map starts from the genesis outputs, as the import fold does, and
    // folds the Byron blocks below, so it holds the whole UTxO and prices every forfeited
    // collateral (the fees pot the reward update reads).
    replay.seedGenesisUtxo(
        GenesisFoldSeed.of(
            byron, ShelleyGenesisInjection.parse(Files.readString(shelleyGenesisFile))));

    if (conwayGenesisFile != null && ratifyFromEpoch != Long.MAX_VALUE) {
      ConwayGenesisCommittee committee =
          ConwayGenesisCommittee.parse(Files.readString(conwayGenesisFile));
      if (seedPParams != null) {
        // External seed: the served pparams supplied as --pparams (e.g. a node query at the epoch).
        long govActionLifetime = govActionLifetimeOf(seedPParams);
        replay.enableRatify(
            seedPParams,
            committee.members(),
            committee.threshold(),
            govActionLifetime,
            ratifyFromEpoch - 1);
        System.out.printf(
            "[genesis-ratify] recurring enactment armed from epoch %d (external --pparams seed,"
                + " committee %d, lifetime %d)%n",
            ratifyFromEpoch, committee.members().size(), govActionLifetime);
      } else if (alonzoGenesisFile != null) {
        // Self-contained: derive the served pparams from the genesis files (no external seed). The
        // committee membership + quorum come from conway-genesis; its hot keys are folded from the
        // replayed blocks (cert tags 14/15) so the committee can vote.
        replay.enableSelfContainedRatify(
            shelley,
            Files.readString(alonzoGenesisFile),
            Files.readString(conwayGenesisFile),
            ratifyFromEpoch - 1,
            conwayProtocolMajor);
        System.out.printf(
            "[genesis-ratify] recurring enactment armed from epoch %d (SELF-CONTAINED pparams from"
                + " genesis, committee %d, conway-pv %d)%n",
            ratifyFromEpoch, committee.members().size(), conwayProtocolMajor);
      }
    }

    System.out.printf(
        "[genesis-ratify] seeded: reserves=%d maxSupply=%d epochLength=%d 1/f=%d; replaying %s%n",
        reserves,
        shelley.maxLovelaceSupply(),
        shelley.epochLength(),
        shelley.slotCoeffInverse(),
        maxChunks == Integer.MAX_VALUE ? "all chunks" : maxChunks + " chunks");

    long lastReportedEpoch = -1;
    for (int chunk = 0; chunk < maxChunks; chunk++) {
      Path p = immutable.resolve(String.format("%05d.chunk", chunk));
      if (!Files.isRegularFile(p)) {
        break; // end of the ImmutableDb
      }
      MemorySegment seg = MemorySegment.ofArray(Files.readAllBytes(p));
      for (ImmutableChunk.BlockSlice slice : ImmutableChunk.blockSlices(seg)) {
        byte[] raw = slice.raw().toArray(ValueLayout.JAVA_BYTE);
        if (slice.eraTag() < 2) {
          // Byron (arm 0/1): no stake/gov — the staking ledger starts at Shelley. Only its UTxO
          // moves, into the coin map that prices a later collateral (P37).
          replay.applyByronBlock(raw);
          continue;
        }
        LedgerPoint point = pointOf(slice.eraTag(), raw);
        replay.applyBlock(point, raw);
        long epoch = epochs.epochOf(point.slot());
        if (epoch != lastReportedEpoch) {
          lastReportedEpoch = epoch;
          report(epoch, ledger, governance, replay);
        }
      }
    }
    LOG.log(System.Logger.Level.INFO, "[genesis-ratify] done");
  }

  /** The block's {@link LedgerPoint}: slot from the era's header decode, hash = Blake2b-256(header). */
  private static LedgerPoint pointOf(int eraTag, byte[] raw) {
    byte[] header = SegwitBlock.decode(raw).header();
    long slot =
        eraTag >= 6 // Babbage(6)/Conway(7): Praos header; Shelley(2)–Alonzo(5): TPraos header
            ? BlockHeader.decodeConway(header).slot()
            : TPraosHeader.decode(header).slot();
    return new LedgerPoint(slot, Blake2b.hash256(header));
  }

  /** govActionLifetime is positional index 26 of the Conway pparams array (a default if absent). */
  private static long govActionLifetimeOf(byte[] pparams) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparams));
    if (r.readArrayHeader() <= 26) {
      return 30L; // not the full Conway array (e.g. a minimal test pparams): conservative default
    }
    for (int i = 0; i < 26; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  private static void report(
      long epoch, LedgerState ledger, GovernanceTracker governance, GenesisStakingReplay replay) {
    RatifyLoop.Outcome c = replay.lastCandidate();
    String ratify =
        c == null
            ? ""
            : String.format(
                " | RATIFY enacted=%d pparams=%s", c.enactedIds().size(), HEX.formatHex(c.pparams()));
    System.out.printf(
        "[genesis-ratify] epoch %d: stakeCreds=%d pools=%d tabledProposals=%d utxo=%d"
            + " (%d bytes off-heap) unpricedCollateral=%d%s%n",
        epoch,
        ledger.stakeCredentialCount(),
        ledger.registeredPoolCount(),
        governance.govState().tabledCount(),
        replay.utxoSize(),
        replay.utxoOffHeapBytes(),
        replay.unpricedCollateral(),
        ratify);
  }
}
