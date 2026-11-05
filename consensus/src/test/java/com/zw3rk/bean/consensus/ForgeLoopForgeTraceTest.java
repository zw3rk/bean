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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.chainsync.BlockSizeEstimate;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Forge-clock order inside {@link ForgeLoop#forgeSlot}. A leader slot is check, leader, forged,
 * adopted, and the forged line is before announce publish. A refused append is forged then
 * didnt-adopt, with nothing published. A {@code TIP_MOVED} retry does not start a second check.
 */
final class ForgeLoopForgeTraceTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final byte[] NONCE = bytes(4, 32);
  private static final Ratio ONE = Ratio.of(1, 1);
  private static final long LED = 111;

  @Test
  void leaderSlotOrderIsCheckLeaderForgedAdoptedBeforeAnnounce(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = freshLoop(dir);
    Rec rec = armed(loop);
    ForgeLoop.Forged forged = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

    assertEquals(
        List.of(
            "StartLeadershipCheck",
            "NodeIsLeader",
            "ForgedBlock",
            "AdoptedBlock",
            "push"),
        rec.events);
    assertNull(rec.prev, "a genesis child passes a null previous hash");
    assertArrayEquals(forged.hash(), rec.adopted.get(0));
    long estimate = BlockSizeEstimate.conwayOrDijkstra(forged.header().length, forged.bodySize());
    assertEquals(estimate, rec.adoptedSize.get(0));
    assertEquals(forged.header().length + forged.bodySize() + 10L, estimate);
    assertArrayEquals(forged.hash(), rec.buffer.pendingPoint().orElseThrow().hash());
    assertEquals(1, rec.pushes.get());
  }

  @Test
  void cacheHitLeaderTakesTheSameCallbacks(@TempDir Path dir) throws IOException {
    ForgeLoop live = freshLoop(dir.resolve("live"));
    List<String> liveEvents = leaderEvents(live);

    ForgeLoop hit = freshLoop(dir.resolve("hit"));
    byte[] secret = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE)).secretKey();
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(100, NONCE, secret);
    hit.setLeaderVrfCache((slot, nonce, key) -> Optional.of(cert));
    assertEquals(liveEvents, leaderEvents(hit), "a cache hit records NodeIsLeader without isLeader");
    assertEquals(ForgeLoop.VrfCacheStatus.HIT, hit.lastVrfCacheStatus());
  }

  @Test
  void nonLeaderIsCheckAndNotLeaderOnly(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    Rec rec = armed(loop);
    assertFalse(loop.forgeSlot(100, NONCE, Ratio.ZERO, Ratio.of(1, 2)).isPresent());
    assertEquals(List.of("StartLeadershipCheck", "NodeNotLeader"), rec.events);
    assertTrue(rec.buffer.pendingPoint().isEmpty());
    assertEquals(0, rec.pushes.get());
    assertEquals(ForgeLoop.OutcomeReason.NOT_LED, loop.lastDecision().reason());
  }

  @Test
  void kesEraGateAndOversizeEmitCannotForgeAndDoNotAdopt(@TempDir Path dir) throws IOException {
    ForgeLoop kes = freshLoop(dir.resolve("kes"));
    Rec kesRec = armed(kes);
    assertFalse(kes.forgeSlot(64 * SLOTS_PER_KES_PERIOD, NONCE, ONE, ONE).isPresent());
    assertEquals(
        List.of("StartLeadershipCheck", "NodeIsLeader", "NodeCannotForge"), kesRec.events);
    assertTrue(kesRec.reasons.get(0).contains("KES keyPeriod"));
    assertEquals(ForgeLoop.OutcomeReason.KES_EXPIRED, kes.lastDecision().reason());

    ForgeLoop gate = freshLoop(dir.resolve("gate"));
    gate.setForgeableGate((slot, tip) -> ForgeLoop.Verdict.skip());
    Rec gateRec = armed(gate);
    assertFalse(gate.forgeSlot(100, NONCE, ONE, ONE).isPresent());
    assertEquals(
        List.of("StartLeadershipCheck", "NodeIsLeader", "NodeCannotForge"), gateRec.events);
    assertTrue(gateRec.reasons.get(0).contains("forgeable gate"));
    assertTrue(gate.chainDb().tip().isEmpty());

    ForgeLoop era = freshLoop(dir.resolve("era"));
    era.setProtocolMajorSupplier(() -> 13);
    Rec eraRec = armed(era);
    assertFalse(era.forgeSlot(100, NONCE, ONE, ONE).isPresent());
    assertEquals(
        List.of("StartLeadershipCheck", "NodeIsLeader", "NodeCannotForge"), eraRec.events);
    assertTrue(eraRec.reasons.get(0).contains("not a forgeable"));
    assertEquals(ForgeLoop.OutcomeReason.ERA_NOT_FORGEABLE, era.lastDecision().reason());

    ForgeLoop huge = freshLoop(dir.resolve("huge"));
    huge.setMaxBlockBodySizeSupplier(() -> 1L);
    Rec hugeRec = armed(huge);
    RawTx tx = new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
    assertFalse(huge.forgeSlot(100, NONCE, ONE, ONE, List.of(tx)).isPresent());
    assertEquals(
        List.of("StartLeadershipCheck", "NodeIsLeader", "NodeCannotForge"), hugeRec.events);
    assertTrue(hugeRec.reasons.get(0).contains("maxBlockBodySize"));
    assertEquals(ForgeLoop.OutcomeReason.BLOCK_TOO_LARGE, huge.lastDecision().reason());
    assertTrue(huge.chainDb().tip().isEmpty());
  }

  @Test
  void plainRbDeclineDoesNotEmitCannotForgeOrDidntAdopt(@TempDir Path dir) throws IOException {
    Era.enableDijkstra(true);
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    AtomicInteger declines = new AtomicInteger();
    loop.setLeiosCertifySource(
        new ForgeLoop.LeiosCertifySource() {
          @Override
          public Optional<byte[]> certFor(long slot, byte[] parentHash, long parentSlot) {
            return Optional.empty();
          }

          @Override
          public boolean declinePlainRb(long slot, byte[] parentHash, long parentSlot) {
            declines.incrementAndGet();
            return true;
          }
        });
    Rec rec = armed(loop);
    assertFalse(loop.forgeSlot(LED, NONCE, ONE, ONE, List.of(tx())).isPresent());
    assertEquals(1, declines.get());
    assertEquals(List.of("StartLeadershipCheck", "NodeIsLeader"), rec.events);
    assertEquals(ForgeLoop.OutcomeReason.FORGE_VETO, loop.lastDecision().reason());
    assertEquals(100L, loop.chainDb().tip().orElseThrow().slotNo());
  }

  @Test
  void tipMovedAfterABuiltBlockDoesNotPublish(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    Rec rec = armed(loop);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    assertFalse(loop.forgeSlot(LED, NONCE, ONE, ONE, mover::get).isPresent());

    assertEquals(
        List.of("StartLeadershipCheck", "NodeIsLeader", "ForgedBlock", "DidntAdoptBlock"),
        rec.events);
    assertTrue(rec.adopted.isEmpty());
    assertTrue(rec.buffer.pendingPoint().isEmpty());
    assertEquals(0, rec.pushes.get());
    assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
  }

  @Test
  void tipMovedRetryDoesNotRepeatLeadershipAndAdoptsTheNewHash(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = freshLoop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    Rec rec = armed(loop);
    MovingTip mover = new MovingTip(loop.chainDb(), 1);

    ForgeLoop.Forged forged = loop.forgeSlot(LED, NONCE, ONE, ONE, mover::get).orElseThrow();

    assertEquals(
        List.of(
            "StartLeadershipCheck",
            "NodeIsLeader",
            "ForgedBlock",
            "DidntAdoptBlock",
            "ForgedBlock",
            "AdoptedBlock",
            "push"),
        rec.events);
    assertEquals(1, count(rec.events, "StartLeadershipCheck"));
    assertEquals(1, count(rec.events, "NodeIsLeader"));
    assertFalse(java.util.Arrays.equals(rec.forged.get(0), rec.forged.get(1)));
    assertArrayEquals(rec.forged.get(0), rec.refused.get(0));
    assertArrayEquals(forged.hash(), rec.adopted.get(0));
    assertEquals(
        BlockSizeEstimate.conwayOrDijkstra(forged.header().length, forged.bodySize()),
        rec.adoptedSize.get(0));
    assertArrayEquals(forged.hash(), rec.buffer.pendingPoint().orElseThrow().hash());
    assertEquals(1, rec.pushes.get());
  }

  @Test
  void alreadyAppendedEmitsDidntAdoptAndDoesNotPublishAgain(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    Rec rec = armed(loop);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    rec.reset();

    assertFalse(loop.forgeSlot(100, NONCE, ONE, ONE).isPresent());

    assertEquals(
        List.of("StartLeadershipCheck", "NodeIsLeader", "ForgedBlock", "DidntAdoptBlock"),
        rec.events);
    assertEquals(ForgeLoop.OutcomeReason.ALREADY_APPENDED, loop.lastDecision().reason());
    assertEquals(1, rec.pushes.get(), "the refused second block is not pushed");
    assertEquals(100L, rec.buffer.pendingPoint().orElseThrow().slotNo());
  }

  private static List<String> leaderEvents(ForgeLoop loop) {
    Rec rec = armed(loop);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    return List.copyOf(rec.events);
  }

  private static int count(List<String> events, String name) {
    int n = 0;
    for (String event : events) {
      if (event.equals(name)) {
        n++;
      }
    }
    return n;
  }

  private static Rec armed(ForgeLoop loop) {
    Rec rec = new Rec();
    loop.setForgeTrace(rec);
    loop.setAnnounceBuffer(rec.buffer);
    loop.setBlockPushSink(
        (header, block) -> {
          rec.events.add("push");
          rec.pushes.incrementAndGet();
        });
    return rec;
  }

  /** Records callbacks. On a fresh buffer, forged and adopted run before publish. */
  private static final class Rec implements ForgeTrace {
    final List<String> events = new ArrayList<>();
    final List<byte[]> forged = new ArrayList<>();
    final List<byte[]> adopted = new ArrayList<>();
    final List<Long> adoptedSize = new ArrayList<>();
    final List<byte[]> refused = new ArrayList<>();
    final List<String> reasons = new ArrayList<>();
    final PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    final AtomicInteger pushes = new AtomicInteger();
    byte[] prev;
    boolean checkUnpublished = true;

    void reset() {
      events.clear();
      forged.clear();
      adopted.clear();
      adoptedSize.clear();
      refused.clear();
      reasons.clear();
      prev = null;
      checkUnpublished = false;
    }

    @Override
    public void leadershipCheckStarted(long slot) {
      events.add("StartLeadershipCheck");
    }

    @Override
    public void leadershipDecided(long slot, boolean led) {
      events.add(led ? "NodeIsLeader" : "NodeNotLeader");
    }

    @Override
    public void cannotForge(long slot, String reason) {
      events.add("NodeCannotForge");
      reasons.add(reason);
    }

    @Override
    public void blockForged(long slot, byte[] hash, long blockNo, byte[] prevHashOrNull) {
      if (checkUnpublished) {
        assertTrue(buffer.pendingPoint().isEmpty(), "ForgedBlock is before announce publish");
      }
      events.add("ForgedBlock");
      forged.add(hash.clone());
      prev = prevHashOrNull;
    }

    @Override
    public void blockAdopted(long slot, byte[] hash, long blockSize) {
      if (checkUnpublished) {
        assertTrue(buffer.pendingPoint().isEmpty(), "AdoptedBlock is before announce publish");
      }
      events.add("AdoptedBlock");
      adopted.add(hash.clone());
      adoptedSize.add(blockSize);
    }

    @Override
    public void didntAdopt(long slot, byte[] hash) {
      events.add("DidntAdoptBlock");
      refused.add(hash.clone());
    }
  }

  /** Lets one foreign block land on the tip the first time the body is drawn. */
  private static final class MovingTip {
    final ChainDb db;
    final int moves;
    final AtomicInteger calls = new AtomicInteger();

    MovingTip(ChainDb db, int moves) {
      this.db = db;
      this.moves = moves;
    }

    List<RawTx> get() {
      int n = calls.incrementAndGet();
      if (n <= moves) {
        var tip = db.tip().orElseThrow();
        assertTrue(
            db.addBlock(
                new ChainDb.Block(
                    tip.blockNo() + 1,
                    100 + n,
                    bytes(100 + n, 32),
                    tip.hash(),
                    new byte[] {1},
                    new byte[] {2})));
      }
      return List.of(tx());
    }
  }

  private static ForgeLoop freshLoop(Path dir) throws IOException {
    return freshLoop(dir, 10);
  }

  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  private static RawTx tx() {
    return new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] cborBytes(int b, int n) {
    return new com.zw3rk.bean.cbor.CborWriter().writeBytes(bytes(b, n)).toByteArray();
  }
}
