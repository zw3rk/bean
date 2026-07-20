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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.MultiPeerFollower;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

/**
 * One-shot fixture-capture harness (fix/dijkstra-bodyhash-nonsegregated): pipelined-ChainSync from
 * origin to a target slot on a live magic-164 (Musashi) peer, capturing the block at that slot via
 * BlockFetch and dumping its raw bytes + body-hash diagnostics. Used to grab the real bytes of the
 * canonical Dijkstra block bean's body-hash rule rejects, so a regression test can assert the fixed
 * rule reproduces the declared header body hash from the genuine wire bytes.
 *
 * <p>Diagnostic-only: no chain state, no validation, no adoption.
 *
 * <pre>
 *   gradle :node-app:blockCapture -PcaptureArgs=\
 *     "--peer 52.58.138.208:3001 --magic 164 --slot 1657673 --out node-app/.../rb-67555.cbor"
 * </pre>
 */
public final class BlockCaptureMain {

  private BlockCaptureMain() {}

  public static void main(String[] args) throws Exception {
    String peer = "52.58.138.208:3001";
    long magic = 164;
    long targetSlot = 1657673;
    Path out = Path.of("captured-block.cbor");
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--peer" -> peer = args[++i];
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--slot" -> targetSlot = Long.parseLong(args[++i]);
        case "--out" -> out = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown arg " + args[i]);
      }
    }

    // Pipeline depth: keep this many ChainSync requests in flight so header catch-up is
    // bandwidth-bound (≈ WINDOW headers per RTT), not RTT-bound (one header per RTT would take
    // hours
    // to reach a ~67k-block slot).
    final int window = 300;
    final HexFormat hex = HexFormat.of();

    System.out.println(
        "connecting to " + peer + " (magic " + magic + "), streaming to slot " + targetSlot);
    MultiPeerFollower.PeerSessionFactory factory = MultiPeerFollower.tcpFactory(magic);
    try (MultiPeerFollower.PeerSession session = factory.connect(peer)) {
      ChainSyncMessage intersect = session.findIntersect(List.of(Point.ORIGIN));
      System.out.println("findIntersect(origin) -> " + intersect.getClass().getSimpleName());

      // Prime the pipeline.
      for (int i = 0; i < window; i++) {
        session.sendRequestNext();
      }
      int inFlight = window;

      Point targetPoint = null;
      long seen = 0;
      long lastReport = System.currentTimeMillis();
      stream:
      while (inFlight > 0) {
        ChainSyncMessage msg = session.receiveNext();
        inFlight--;
        switch (msg) {
          case ChainSyncMessage.RollBackward rb -> {
            // The first reply after findIntersect: cursor positioned at origin. Refill and
            // continue.
            session.sendRequestNext();
            inFlight++;
          }
          case ChainSyncMessage.RollForward rf -> {
            BlockHeader header = BlockHeader.decode(rf.header());
            seen++;
            if (header.slot() == targetSlot) {
              targetPoint = Point.at(header.slot(), header.headerHash());
              System.out.println(
                  "reached target: slot="
                      + header.slot()
                      + " blockNo="
                      + header.blockNo()
                      + " hash="
                      + hex.formatHex(header.headerHash())
                      + " era="
                      + header.era().map(Object::toString).orElse("?")
                      + " bodySize="
                      + header.bodySize()
                      + " bodyHash="
                      + hex.formatHex(header.bodyHash()));
              break stream;
            }
            if (header.slot() > targetSlot) {
              throw new IllegalStateException(
                  "passed target slot "
                      + targetSlot
                      + " without hitting it (slot "
                      + header.slot()
                      + ") — no block at that exact slot on this peer's chain");
            }
            // Refill to keep the window full.
            session.sendRequestNext();
            inFlight++;
            long now = System.currentTimeMillis();
            if (now - lastReport > 3000) {
              lastReport = now;
              System.out.println("  ... at slot " + header.slot() + " (" + seen + " headers)");
            }
          }
          case ChainSyncMessage.AwaitReply ignored ->
              throw new IllegalStateException(
                  "hit tip (AwaitReply) before reaching slot " + targetSlot);
          default -> throw new IllegalStateException("unexpected chain-sync reply " + msg);
        }
      }
      if (targetPoint == null) {
        throw new IllegalStateException("did not find a header at slot " + targetSlot);
      }

      System.out.println("BlockFetch " + targetPoint);
      List<byte[]> blocks = session.fetchRange(targetPoint, targetPoint);
      if (blocks.size() != 1) {
        throw new IllegalStateException("expected exactly 1 block, got " + blocks.size());
      }
      byte[] raw = blocks.get(0);
      Files.write(out, raw);
      System.out.println("wrote " + raw.length + " bytes to " + out.toAbsolutePath());

      // Full structural diagnostics from the production decode path.
      BlockView view = BlockView.decode(raw);
      System.out.println(
          "BlockView arm=" + view.eraIndex() + " segments=" + view.bodySegments().size());
      System.out.println(view.bodyHashDiagnostics());
      System.out.println(
          "computedBodyHash="
              + hex.formatHex(view.computedBodyHash())
              + "  declaredBodyHash="
              + hex.formatHex(view.header().bodyHash()));

      // The raw block_body element bean extracts, and a hex dump of its head+tail so the +1-byte
      // preimage discrepancy is directly inspectable.
      byte[] body = view.bodySegments().get(0);
      System.out.println("block_body element length = " + body.length);
      System.out.println(
          "block_body head[0..32] = "
              + hex.formatHex(java.util.Arrays.copyOfRange(body, 0, Math.min(32, body.length))));
      System.out.println(
          "block_body tail[-16..] = "
              + hex.formatHex(
                  java.util.Arrays.copyOfRange(body, Math.max(0, body.length - 16), body.length)));
      System.out.println("Blake2b256(body) = " + hex.formatHex(Blake2b.hash256(body)));
    }
  }
}
