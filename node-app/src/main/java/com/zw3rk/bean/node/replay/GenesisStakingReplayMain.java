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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.GovernanceTracker;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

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
 */
public final class GenesisStakingReplayMain {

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
      System.err.println(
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
    GovernanceTracker governance = new GovernanceTracker();
    GenesisStakingReplay replay = new GenesisStakingReplay(ledger, governance, epochs);
    replay.seedGenesis();
    replay.enableRewards(
        shelley.slotCoeffInverse(),
        shelley.epochLength(),
        shelley.maxLovelaceSupply(),
        shelley.rewardParams(),
        genesisPots);

    if (conwayGenesisFile != null && ratifyFromEpoch != Long.MAX_VALUE) {
      CommitteeState committee =
          committeeState(ConwayGenesisCommittee.parse(Files.readString(conwayGenesisFile)));
      if (seedPParams != null) {
        // External seed: the served pparams supplied as --pparams (e.g. a node query at the epoch).
        long govActionLifetime = govActionLifetimeOf(seedPParams);
        replay.enableRatify(seedPParams, committee, govActionLifetime, ratifyFromEpoch - 1);
        System.out.printf(
            "[genesis-ratify] recurring enactment armed from epoch %d (external --pparams seed,"
                + " committee %d, lifetime %d)%n",
            ratifyFromEpoch, committee.members().size(), govActionLifetime);
      } else if (alonzoGenesisFile != null) {
        // Self-contained: derive the served pparams from the genesis files (no external seed).
        replay.enableSelfContainedRatify(
            shelley,
            Files.readString(alonzoGenesisFile),
            Files.readString(conwayGenesisFile),
            committee,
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
        if (slice.eraTag() < 2) {
          continue; // Byron (arm 0/1): no stake/gov — the staking ledger starts at Shelley
        }
        byte[] raw = slice.raw().toArray(ValueLayout.JAVA_BYTE);
        LedgerPoint point = pointOf(slice.eraTag(), raw);
        replay.applyBlock(point, raw);
        long epoch = epochs.epochOf(point.slot());
        if (epoch != lastReportedEpoch) {
          lastReportedEpoch = epoch;
          report(epoch, ledger, governance, replay);
        }
      }
    }
    System.out.println("[genesis-ratify] done");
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

  /** The genesis committee → a {@link CommitteeState}: cold members (no hot key yet), threshold quorum. */
  private static CommitteeState committeeState(ConwayGenesisCommittee committee) {
    List<CommitteeMember> members = new ArrayList<>();
    for (int i = 0; i < committee.members().size(); i++) {
      members.add(new CommitteeMember(Optional.empty(), true)); // cold member, active, not yet hot-authorized
    }
    return new CommitteeState(members, committee.threshold(), !members.isEmpty(), true);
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
        "[genesis-ratify] epoch %d: stakeCreds=%d pools=%d tabledProposals=%d%s%n",
        epoch,
        ledger.stakeCredentialCount(),
        ledger.registeredPoolCount(),
        governance.govState().tabledCount(),
        ratify);
  }
}
