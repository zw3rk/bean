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

import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Offline epoch-nonce (η) refold — the RCA harness for the leios epoch-17 η divergence (#198,
 * 0/212 adopted since the 16→17 boundary).
 *
 * <p>Phase 1 folds a <b>copy</b> of the node's from-genesis chain store through the production
 * η engine ({@link GenesisVrfReplay#advanceTrustedPraos} off the same lenient {@link BlockView}
 * decode {@code FromGenesisEpochNonce.applyBlock} uses), printing η at every epoch transition —
 * validated against the live node's own logged η values (η₁₄/η₁₅/η₁₆ byte-exact).
 *
 * <p>Phase 2 (optional, {@code --peer host:port:magic}): the on-disk store only reaches the
 * <em>settled</em> tip (the volatile ~k-block window lives in memory), so to cross a boundary the
 * refold continues over <b>headers streamed from an operator-trusted peer</b> via ChainSync
 * (headers carry everything the fold needs: era arm, slot, prev-hash, VRF output), asserting hash
 * contiguity from the store tip onward, until {@code --stop-slot}. The resulting per-epoch η values
 * are the canonical chain's — compare with the η the running node logged.
 *
 * <p>Usage: {@code gradle :node-app:etaRefold -PetaRefoldArgs="--immutable <dirCopy>
 * --shelley-genesis <file> [--peer host:port:magic --stop-slot N]"} — the immutable dir must be a
 * COPY, never the live node's db.
 */
public final class EtaRefoldMain {

  private EtaRefoldMain() {}

  public static void main(String[] args) throws Exception {
    Path immutableDir = null;
    Path genesisFile = null;
    String peer = null;
    long stopSlot = Long.MAX_VALUE;
    for (int i = 0; i < args.length - 1; i++) {
      switch (args[i]) {
        case "--immutable" -> immutableDir = Path.of(args[++i]);
        case "--shelley-genesis" -> genesisFile = Path.of(args[++i]);
        case "--peer" -> peer = args[++i];
        case "--stop-slot" -> stopSlot = Long.parseLong(args[++i]);
        default -> {}
      }
    }
    if (immutableDir == null || genesisFile == null) {
      System.err.println(
          "usage: EtaRefoldMain --immutable <dir> --shelley-genesis <file>"
              + " [--peer host:port:magic --stop-slot N]");
      System.exit(2);
    }

    byte[] genesisBytes = Files.readAllBytes(genesisFile);
    ShelleyGenesis sg =
        ShelleyGenesis.parse(new String(genesisBytes, java.nio.charset.StandardCharsets.UTF_8));
    byte[] eta0 = TPraosVrf.initialNonce(genesisBytes);
    System.out.printf(
        "η-refold: η₀=%s epochLength=%d k=%d f=%s%n",
        HexFormat.of().formatHex(eta0), sg.epochLength(), sg.securityParam(), sg.activeSlotsCoeff());

    // Open the chain copy (the ImmutableDb open only reads/scans existing segments).
    ChainDb chainDb = new ChainDb(new ImmutableDb(immutableDir), 2160);
    Optional<StoredBlock> tip = chainDb.tip();
    System.out.printf(
        "chain copy: %d block(s), tip %s%n",
        chainDb.size(),
        tip.map(t -> "slot " + t.slotNo() + " block " + t.blockNo() + " hash "
                + HexFormat.of().formatHex(t.hash()))
            .orElse("(empty)"));

    // The production fold engine, seeded exactly like FullNodeMain #119.
    EpochSchedule epochs = EpochSchedule.fromGenesis(sg.epochLength());
    GenesisVrfReplay replay =
        new GenesisVrfReplay(eta0, epochs, sg.securityParam(), sg.activeSlotsCoeff());

    // ---- Phase 1: fold the settled store (the FromGenesisEpochNonce.applyBlock decode path). ----
    long epoch = replay.currentEpoch();
    long folded = 0;
    byte[] lastHash = null;
    Optional<StoredBlock> cursor = chainDb.next(null);
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      BlockView block = BlockView.decode(b.body());
      if (block.isParsed()) {
        BlockHeader h = block.header();
        replay.advanceTrustedPraos(block.eraIndex(), h.slot(), h.prevHash(), h.vrfOutput());
        folded++;
        epoch = reportEpochTransitions(replay, epoch, h.slot(), b.blockNo(), "store");
      }
      lastHash = b.hash();
      cursor = chainDb.atNumber(b.blockNo() + 1);
    }
    System.out.printf(
        "store fold: %d block(s); epoch %d η=%s%n",
        folded, replay.currentEpoch(), HexFormat.of().formatHex(replay.epochNonce().value()));

    // ---- Phase 2: continue over trusted-peer headers to cross the boundary (optional). ---------
    if (peer != null && tip.isPresent()) {
      String[] parts = peer.split(":");
      String host = parts[0];
      int port = Integer.parseInt(parts[1]);
      long magic = Long.parseLong(parts[2]);
      Point ourTip = Point.at(tip.get().slotNo(), tip.get().hash());
      System.out.printf(
          "peer continuation: %s:%d magic=%d from slot %d to stop-slot %d%n",
          host, port, magic, ourTip.slotNo(), stopSlot);
      try (Mux mux = Mux.connectTcp(host, port, 10_000)) {
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          System.err.println("handshake refused: " + hs);
          System.exit(1);
        }
        // Keepalive prober (mux 8): the peer drops an idle-keepalive client mid-catch-up, so probe
        // every 20 s for the life of the stream (the node's own follow does the same).
        com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient ka =
            new com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient(
                mux.channel(MiniProtocolId.KEEP_ALIVE));
        Thread.ofVirtual()
            .name("eta-refold-keepalive")
            .start(
                () ->
                    com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner.runPeriodic(
                        ka, 0xBEA7, 20_000, () -> true));
        ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        ChainSyncMessage found = cs.findIntersect(List.of(ourTip));
        if (!(found instanceof ChainSyncMessage.IntersectFound f)) {
          System.err.println(
              "intersect NOT found at the store tip — the peer does not carry this chain: "
                  + found);
          System.exit(1);
          return;
        }
        if (!Arrays.equals(f.point().hash(), ourTip.hash())) {
          System.err.println("intersect found at a DIFFERENT point than the store tip — aborting");
          System.exit(1);
        }
        System.out.printf(
            "intersect found at store tip; peer tip slot %d%n", f.tip().point().slotNo());
        boolean positioned = false; // the first reply is a RollBackward to the intersect
        long streamed = 0;
        while (true) {
          ChainSyncMessage msg = cs.requestNext();
          if (msg instanceof ChainSyncMessage.RollBackward rb) {
            if (!positioned && rb.point().slotNo() == ourTip.slotNo()) {
              positioned = true; // cursor placed at the intersect — expected once
              continue;
            }
            System.err.println(
                "unexpected mid-stream RollBackward to slot "
                    + rb.point().slotNo()
                    + " — a live reorg reached the streamed range; re-run");
            System.exit(1);
          }
          ChainSyncMessage.RollForward fwd = (ChainSyncMessage.RollForward) msg;
          BlockHeader h = BlockHeader.decode(fwd.header());
          if (!h.isParsed()) {
            System.err.println("unparsed era header mid-stream — aborting");
            System.exit(1);
          }
          // Hash-contiguity: each header must chain onto the last folded block. This pins the
          // streamed headers to the SAME chain the store holds (no gap, no fork, no reordering).
          if (lastHash != null && !Arrays.equals(h.prevHash(), lastHash)) {
            System.err.printf(
                "contiguity BREAK at slot %d: prev=%s… != last=%s… — aborting%n",
                h.slot(),
                HexFormat.of().formatHex(h.prevHash()).substring(0, 16),
                HexFormat.of().formatHex(lastHash).substring(0, 16));
            System.exit(1);
          }
          if (h.slot() > stopSlot) {
            break;
          }
          replay.advanceTrustedPraos(
              h.era().orElseThrow().blockArm(), h.slot(), h.prevHash(), h.vrfOutput());
          streamed++;
          lastHash = h.headerHash();
          epoch = reportEpochTransitions(replay, epoch, h.slot(), -1, "peer");
        }
        System.out.printf("peer continuation: folded %d streamed header(s)%n", streamed);
      }
    }

    System.out.printf(
        "final: epoch %d η=%s; next-epoch η frozen=%s (candidate=%s)%n",
        replay.currentEpoch(),
        HexFormat.of().formatHex(replay.epochNonce().value()),
        replay.nextEpochNonceFrozen() ? "yes" : "no",
        HexFormat.of().formatHex(replay.nextEpochNonce().value()));
  }

  /** Print η whenever the fold crossed one or more epoch boundaries applying this block. */
  private static long reportEpochTransitions(
      GenesisVrfReplay replay, long lastEpoch, long slot, long blockNo, String phase) {
    long nowEpoch = replay.currentEpoch();
    if (nowEpoch != lastEpoch) {
      System.out.printf(
          "epoch %d → η=%s (first block: slot %d%s, %s)%n",
          nowEpoch,
          HexFormat.of().formatHex(replay.epochNonce().value()),
          slot,
          blockNo >= 0 ? ", block " + blockNo : "",
          phase);
    }
    return nowEpoch;
  }
}
