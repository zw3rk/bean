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

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * Praos nonce continuation — finish a frozen-candidate computation when the settled store has not
 * yet crossed the stability point (the η(302) insurance check, #198 class).
 *
 * <p>Seeds {@link PraosNonces} from a copied {@link PraosNonceCheckpoint} (the settled-fold state
 * at its tip point), then streams headers from a peer via ChainSync starting at that exact point,
 * folding each with the <b>production</b> transition ({@link PraosNonces#applyBlock} with the lab
 * nonce = the header's prev-hash, exactly as {@code PeerHeaderValidator.foldBlock}). Every header
 * must hash-chain onto the previous one, so the streamed suffix is pinned to the checkpoint's
 * chain — the peer is untrusted plumbing. Stops at the first header at or past the freeze slot
 * (whose application leaves the candidate untouched), then prints the frozen candidate and the
 * projected next-epoch nonce {@code candidate ⭒ lastEpochBlock}.
 *
 * <p>Usage: {@code gradle :node-app:etaContinue -PetaContinueArgs="--checkpoint <praos-nonce-copy>
 * --peer host:port:magic --first-slot-next-epoch 128822400 --stability-window 172800"}
 */
public final class EtaContinueMain {

  private EtaContinueMain() {}

  public static void main(String[] args) throws Exception {
    Path checkpointFile = null;
    String peer = null;
    long firstSlotNextEpoch = -1;
    long stabilityWindow = -1;
    for (int i = 0; i < args.length - 1; i++) {
      switch (args[i]) {
        case "--checkpoint" -> checkpointFile = Path.of(args[++i]);
        case "--peer" -> peer = args[++i];
        case "--first-slot-next-epoch" -> firstSlotNextEpoch = Long.parseLong(args[++i]);
        case "--stability-window" -> stabilityWindow = Long.parseLong(args[++i]);
        default -> {}
      }
    }
    if (checkpointFile == null || peer == null || firstSlotNextEpoch < 0 || stabilityWindow < 0) {
      System.err.println(
          "usage: EtaContinueMain --checkpoint <file> --peer host:port:magic"
              + " --first-slot-next-epoch <slot> --stability-window <slots>");
      System.exit(2);
    }
    long freezeSlot = firstSlotNextEpoch - stabilityWindow;

    final Path cpFile = checkpointFile;
    PraosNonceCheckpoint cp =
        PraosNonceCheckpoint.readFrom(cpFile)
            .orElseThrow(() -> new IllegalArgumentException("unreadable " + cpFile));
    PraosNonces nonces = cp.nonces();
    System.out.printf(
        "seed: slot=%d epoch=%d tip=%s%n  candidate=%s%n  lastEpochBlock=%s%n",
        cp.slot(),
        cp.epoch(),
        HexFormat.of().formatHex(cp.hash()),
        HexFormat.of().formatHex(nonces.candidate().value()),
        HexFormat.of().formatHex(nonces.lastEpochBlock().value()));
    if (cp.slot() >= freezeSlot) {
      System.out.println("checkpoint already past the freeze — candidate is final as-is");
    }

    String[] parts = peer.split(":");
    Point ourTip = Point.at(cp.slot(), cp.hash());
    byte[] lastHash = cp.hash();
    long lastSlot = cp.slot();
    long folded = 0;
    try (Mux mux = Mux.connectTcp(parts[0], Integer.parseInt(parts[1]), 10_000)) {
      HandshakeResult hs =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), Long.parseLong(parts[2]));
      if (!(hs instanceof HandshakeResult.Accepted)) {
        System.err.println("handshake refused: " + hs);
        System.exit(1);
      }
      com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient ka =
          new com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient(
              mux.channel(MiniProtocolId.KEEP_ALIVE));
      Thread.ofVirtual()
          .name("eta-continue-keepalive")
          .start(
              () ->
                  com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner.runPeriodic(
                      ka, 0xBEA7, 20_000, () -> true));
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage found = cs.findIntersect(List.of(ourTip));
      if (!(found instanceof ChainSyncMessage.IntersectFound f)
          || !Arrays.equals(f.point().hash(), ourTip.hash())) {
        System.err.println("intersect not found at the checkpoint point — peer lacks it: " + found);
        System.exit(1);
        return;
      }
      System.out.printf("intersect at checkpoint; peer tip slot %d%n", f.tip().point().slotNo());
      boolean positioned = false;
      while (true) {
        ChainSyncMessage msg = cs.requestNext();
        if (msg instanceof ChainSyncMessage.RollBackward rb) {
          if (!positioned && rb.point().slotNo() == ourTip.slotNo()) {
            positioned = true;
            continue;
          }
          System.err.println("unexpected mid-stream RollBackward to slot " + rb.point().slotNo());
          System.exit(1);
        }
        ChainSyncMessage.RollForward fwd = (ChainSyncMessage.RollForward) msg;
        BlockHeader h = BlockHeader.decode(fwd.header());
        if (!h.isParsed()) {
          System.err.println("unparsed era header mid-stream — aborting");
          System.exit(1);
        }
        // Hash-contiguity: pins the streamed suffix to the checkpoint's (settled, canonical) chain.
        if (!Arrays.equals(h.prevHash(), lastHash)) {
          System.err.printf(
              "contiguity BREAK at slot %d: prev=%s != last=%s%n",
              h.slot(),
              HexFormat.of().formatHex(h.prevHash()),
              HexFormat.of().formatHex(lastHash));
          System.exit(1);
        }
        // Production fold semantics (PeerHeaderValidator.foldBlock): lab = prev-hash as nonce.
        byte[] prev = h.prevHash();
        Nonce labNonce = (prev == null || prev.length == 0) ? Nonce.NEUTRAL : new Nonce(prev);
        nonces = nonces.applyBlock(h.vrfOutput(), labNonce, h.slot(), firstSlotNextEpoch, stabilityWindow);
        folded++;
        lastHash = h.headerHash();
        lastSlot = h.slot();
        if (h.slot() >= freezeSlot) {
          break; // this block leaves the candidate untouched — it is final now
        }
      }
    }
    System.out.printf(
        "folded %d header(s); last block slot=%d hash=%s (koios-checkable)%n",
        folded, lastSlot, HexFormat.of().formatHex(lastHash));
    System.out.printf(
        "frozen candidate = %s%n", HexFormat.of().formatHex(nonces.candidate().value()));
    System.out.printf(
        "lastEpochBlock   = %s%n", HexFormat.of().formatHex(nonces.lastEpochBlock().value()));
    System.out.printf(
        "η(next epoch)    = candidate ⭒ lastEpochBlock = %s%n",
        HexFormat.of().formatHex(nonces.nextEpochNonce().value()));
  }
}
