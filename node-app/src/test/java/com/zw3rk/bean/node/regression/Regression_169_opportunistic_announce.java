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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for task #169 / Lat-1 — <b>opportunistic announce</b>: the instant a forged block is
 * confirmed on-chain, its header + block bytes are published to a lock-free {@link
 * PendingHeaderBuffer} the ChainSync responders consult FIRST, so a peer parked on {@code
 * MsgAwaitReply} is rolled the header forward at forge-time — without waiting for the ChainDB
 * append's {@code notifyAll} → serving-thread wakeup to queue behind the settler/backpressure herd
 * on the ChainDB monitor. Cuts the local forge→announce latency toward zero.
 *
 * <p>Design: variant (a) — the forge publishes AFTER the append succeeds, so the block is confirmed
 * canonical before any opportunistic serve is possible; nothing is ever announced for a block bean
 * abandoned, so there is no header to retract. The one reorg edge — bean's own forged block later
 * orphaned by a competing fork — is handled by {@link ChainDbChainReader#rollbackPoint} retracting
 * the stale buffer entry, so it is never re-served (no diffusion livelock).
 *
 * <p>Pins:
 *
 * <ol>
 *   <li><b>Served at forge-time, no thread hop</b> — the buffer is populated synchronously by
 *       {@code forgeSlot}, and a reader consults it FIRST: a reader over an <em>empty</em> ChainDB
 *       that shares the buffer still serves the forged header immediately (so it was the fast path,
 *       not the ChainDB, that served it), and {@code awaitNextHeader} returns it with a zero
 *       timeout (no wakeup wait).
 *   <li><b>Byte-identical</b> — the fast-path header is byte-for-byte the header the ChainDB serve
 *       path produces.
 *   <li><b>BlockFetch answerable</b> — the subsequent {@code block(point)} returns the forged body,
 *       byte-identical to the ChainDB body.
 *   <li><b>Reorg-safe</b> — after a competing fork orphans the forged block, the reader retracts
 *       the buffer so the abandoned header is not re-served; the canonical competitor is served
 *       instead.
 * </ol>
 */
final class Regression_169_opportunistic_announce {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  private static ForgeLoop loopOver(ChainDb chainDb) {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  /** (1) The forged header is servable at forge-time via the fast path, not after a thread hop. */
  @Test
  void servedAtForgeTimeViaTheFastPathWithNoThreadHop(@TempDir Path dir) throws IOException {
    ChainDb chainDb = open(dir.resolve("chain"));
    PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    ForgeLoop loop = loopOver(chainDb);
    loop.setAnnounceBuffer(buffer);
    Ratio one = Ratio.of(1, 1);

    ForgeLoop.Forged forged = loop.forgeSlot(100, bytes(4, 32), one, one).orElseThrow();

    // A reader over an EMPTY, unrelated ChainDB that shares the SAME buffer still serves the forged
    // header — proving it is the fast path (the buffer), never a ChainDB read, that served it.
    try (ChainDb empty = open(dir.resolve("empty"))) {
      ChainDbChainReader fastOnly = new ChainDbChainReader(empty, false, buffer);
      ServedHeader viaBuffer = fastOnly.nextHeader(Point.ORIGIN).orElseThrow();
      assertArrayEquals(
          forged.hash(), viaBuffer.point().hash(), "the buffer (not the empty ChainDB) served it");

      // ...and awaitNextHeader returns it with a ZERO timeout: no tip-change wakeup is waited on.
      ServedHeader awaited = fastOnly.awaitNextHeader(Point.ORIGIN, Duration.ZERO).orElseThrow();
      assertArrayEquals(
          forged.hash(), awaited.point().hash(), "awaitNextHeader serves the forge without a wait");
    }
    chainDb.close();
  }

  /** (2)+(3) The fast-path header AND block are byte-identical to the ChainDB serve. */
  @Test
  void fastPathHeaderAndBlockAreByteIdenticalToTheChainDbServe(@TempDir Path dir)
      throws IOException {
    ChainDb chainDb = open(dir.resolve("chain"));
    PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    ForgeLoop loop = loopOver(chainDb);
    loop.setAnnounceBuffer(buffer);
    Ratio one = Ratio.of(1, 1);

    ForgeLoop.Forged forged = loop.forgeSlot(100, bytes(4, 32), one, one).orElseThrow();
    Point forgedPoint = Point.at(forged.slot(), forged.hash());

    ChainDbChainReader fast = new ChainDbChainReader(chainDb, false, buffer);
    ChainDbChainReader plain =
        new ChainDbChainReader(chainDb); // no buffer ⇒ the ChainDB serve path

    assertArrayEquals(
        plain.nextHeader(Point.ORIGIN).orElseThrow().header(),
        fast.nextHeader(Point.ORIGIN).orElseThrow().header(),
        "the fast-path header equals the ChainDB-served header byte-for-byte");

    byte[] plainBody = plain.block(forgedPoint).orElseThrow();
    byte[] fastBody = fast.block(forgedPoint).orElseThrow();
    assertArrayEquals(
        plainBody, fastBody, "the fast-path block equals the ChainDB body byte-for-byte");
    assertTrue(fastBody.length > 0, "the BlockFetch body is non-empty");
    chainDb.close();
  }

  /**
   * (4) Reorg-safe: after a competing fork orphans the forged block, the reader retracts the buffer
   * so the abandoned header is not re-served; the canonical competitor is served instead. Uses a
   * seeded chain + a manual publish (exactly what the forge does) so the reorg is deterministic.
   */
  @Test
  void reorgRetractsTheBufferSoTheOrphanIsNotReserved(@TempDir Path dir) {
    try (ChainDb chainDb = open(dir.resolve("chain"))) {
      // Seed 0,1; then "forge" block 2 on tip 1 and publish it to the buffer (as forgeSlot does).
      chainDb.addBlock(
          new ChainDb.Block(0, 0, hash(0), new byte[0], new byte[] {100}, new byte[] {0}));
      chainDb.addBlock(
          new ChainDb.Block(1, 100, hash(1), hash(0), new byte[] {101}, new byte[] {1}));
      ChainDb.Block ours =
          new ChainDb.Block(2, 200, hash(2), hash(1), new byte[] {102}, new byte[] {2});
      assertTrue(chainDb.addBlock(ours), "our block extends the tip");
      PendingHeaderBuffer buffer = new PendingHeaderBuffer();
      buffer.publish(hash(1), 200, hash(2), new byte[] {102}, new byte[] {2});

      ChainDbChainReader reader = new ChainDbChainReader(chainDb, false, buffer);
      Point atParent = Point.at(100, hash(1));
      assertArrayEquals(
          hash(2),
          reader.nextHeader(atParent).orElseThrow().point().hash(),
          "pre-reorg: the buffer serves our forged block after its parent");

      // A competing fork on the same parent (block 1) orphans our block 2.
      ChainDb.Block competitor =
          new ChainDb.Block(2, 201, hash(22), hash(1), new byte[] {122}, new byte[] {22});
      assertTrue(
          chainDb.switchToFork(hash(1), List.of(competitor)), "the competitor fork is adopted");

      // The responder detects our old tip (block 2) is off-chain and rolls a peer back — which
      // retracts the stale buffer entry.
      Optional<Point> rollback = reader.rollbackPoint(Point.at(200, hash(2)));
      assertTrue(rollback.isPresent(), "a peer on the orphaned block must be rolled back");

      // Post-retract: the orphan is NOT re-served; the canonical competitor is served instead.
      assertTrue(buffer.pendingPoint().isEmpty(), "the reorged-away entry was retracted");
      assertArrayEquals(
          hash(22),
          reader.nextHeader(atParent).orElseThrow().point().hash(),
          "post-reorg: the canonical competitor is served, never the orphan (no re-serve"
              + " livelock)");
    }
  }

  /**
   * A slot that did not forge (non-leader) publishes nothing, so the reader serves the tip only.
   */
  @Test
  void nonLeaderForgePublishesNothing(@TempDir Path dir) throws IOException {
    ChainDb chainDb = open(dir.resolve("chain"));
    PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    ForgeLoop loop = loopOver(chainDb);
    loop.setAnnounceBuffer(buffer);
    assertFalse(
        loop.forgeSlot(100, bytes(4, 32), Ratio.ZERO, Ratio.of(1, 1)).isPresent(),
        "a zero-stake pool does not forge");
    assertTrue(buffer.pendingPoint().isEmpty(), "nothing forged ⇒ nothing published");
    assertTrue(
        new ChainDbChainReader(chainDb, false, buffer).nextHeader(Point.ORIGIN).isEmpty(),
        "an empty chain with an empty buffer serves no header");
    chainDb.close();
  }
}
