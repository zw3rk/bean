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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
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
 * Plan item 3: {@link ForgeLoop#appendPrepared} is the authoritative path with a prepared body
 * swapped in for ONE parent, and the I2 latch keeps it to one block per (pool, slot).
 */
final class ForgeLoopAppendPreparedTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final Ratio ONE = Ratio.of(1, 1);
  private static final byte[] NONCE = bytes(4, 32);
  private static final long LED_SLOT = 111;

  private static final class Reservations {
    final AtomicInteger made = new AtomicInteger();
    final AtomicInteger committed = new AtomicInteger();
    final AtomicInteger aborted = new AtomicInteger();

    ForgeLoop.LeiosAnnounceSource source() {
      return ForgeLoop.LeiosAnnounceSource.transactional(
          slot -> {
            made.incrementAndGet();
            return Optional.of(
                new ForgeLoop.LeiosAnnouncement(
                    bytes(7, 40), committed::incrementAndGet, aborted::incrementAndGet));
          });
    }
  }

  @Test
  void aPreparedBodyIsUsedOnlyWhenTheParentMatches(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ForgeLoop.Forged parent = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    AtomicInteger prepared = new AtomicInteger();
    AtomicInteger fresh = new AtomicInteger();

    ForgeLoop.Forged f =
        loop.appendPrepared(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                new ForgeLoop.PreparedBody(
                    parent.hash(),
                    () -> {
                      prepared.incrementAndGet();
                      return List.of(tx(), tx());
                    }),
                () -> {
                  fresh.incrementAndGet();
                  return List.of(tx());
                })
            .orElseThrow();

    assertEquals(2, f.txCount(), "the prepared body rides");
    assertEquals(1, prepared.get());
    assertEquals(0, fresh.get(), "no fresh build when the prepared parent is the tip");
    assertArrayEquals(parent.hash(), f.prevHash());
  }

  @Test
  void aBodyPreparedOnAnotherParentIsNeverUsed(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    AtomicInteger prepared = new AtomicInteger();

    ForgeLoop.Forged f =
        loop.appendPrepared(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                new ForgeLoop.PreparedBody(
                    bytes(99, 32),
                    () -> {
                      prepared.incrementAndGet();
                      return List.of(tx(), tx());
                    }),
                () -> List.of(tx()))
            .orElseThrow();

    assertEquals(1, f.txCount(), "the fresh body rides");
    assertEquals(0, prepared.get());
  }

  @Test
  void appendPreparedDeclinesWhenCertifyAtTheSlotDisagrees(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ForgeLoop.Forged parent = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    Reservations res = new Reservations();
    loop.setLeiosAnnounceSource(res.source());
    List<byte[]> pushed = new ArrayList<>();
    loop.setBlockPushSink((h, b) -> pushed.add(h));
    loop.setLeiosCertifySource(
        new ForgeLoop.LeiosCertifySource() {
          @Override
          public Optional<byte[]> certFor(long slot, byte[] parentHash, long parentSlot) {
            return Optional.empty();
          }

          @Override
          public boolean declinePlainRb(long slot, byte[] parentHash, long parentSlot) {
            return true; // the opt-in decline: a plain RB would end the open EB
          }
        });
    AtomicInteger prepared = new AtomicInteger();

    assertTrue(
        loop.appendPrepared(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                new ForgeLoop.PreparedBody(
                    parent.hash(),
                    () -> {
                      prepared.incrementAndGet();
                      return List.of(tx());
                    }),
                () -> List.of(tx()))
            .isEmpty());

    assertEquals(ForgeLoop.OutcomeReason.FORGE_VETO, loop.lastDecision().reason());
    assertEquals(0, prepared.get(), "the candidate is discarded, never consulted");
    // I1: nothing was reserved, committed or pushed.
    assertEquals(0, res.made.get());
    assertEquals(0, res.committed.get());
    assertEquals(0, pushed.size());
  }

  @Test
  void anAbortedPreparedAttemptReleasesItsReservationAndPublishesNothing(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = loop(dir);
    ForgeLoop.Forged parent = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    Reservations res = new Reservations();
    loop.setLeiosAnnounceSource(res.source());
    List<byte[]> pushed = new ArrayList<>();
    loop.setBlockPushSink((h, b) -> pushed.add(h));
    loop.setMaxBlockBodySizeSupplier(
        () -> 1); // the size check refuses after the reservation was made

    assertTrue(
        loop.appendPrepared(
                LED_SLOT,
                NONCE,
                ONE,
                ONE,
                new ForgeLoop.PreparedBody(parent.hash(), () -> List.of(tx())),
                () -> List.of(tx()))
            .isEmpty());

    assertEquals(ForgeLoop.OutcomeReason.BLOCK_TOO_LARGE, loop.lastDecision().reason());
    assertEquals(1, res.made.get());
    assertEquals(1, res.aborted.get(), "the reservation is released");
    assertEquals(0, res.committed.get());
    assertEquals(0, pushed.size(), "an aborted candidate reaches no sink");
    assertArrayEquals(parent.hash(), loop.chainDb().tip().orElseThrow().hash());
  }

  @Test
  void theLatchAllowsExactlyOneAppendPerSlot(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ForgeLoop.Forged parent = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    List<byte[]> pushed = new ArrayList<>();
    loop.setBlockPushSink((h, b) -> pushed.add(h));
    ForgeLoop.PreparedBody body = new ForgeLoop.PreparedBody(parent.hash(), () -> List.of(tx()));

    ForgeLoop.Forged first =
        loop.appendPrepared(LED_SLOT, NONCE, ONE, ONE, body, () -> List.of(tx())).orElseThrow();
    // A second candidate for the same slot: the tip is now our own block, so a fresh body would
    // chain on it. The latch refuses regardless of the parent.
    assertTrue(loop.appendPrepared(LED_SLOT, NONCE, ONE, ONE, body, () -> List.of(tx())).isEmpty());
    assertTrue(loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE, () -> List.of(tx())).isEmpty());

    assertEquals(1, pushed.size(), "exactly one block published for the slot");
    assertArrayEquals(first.hash(), loop.chainDb().tip().orElseThrow().hash());
    assertEquals(first.blockNo(), loop.chainDb().tip().orElseThrow().blockNo());
  }

  @Test
  void theLatchSurvivesARollbackOfOurOwnBlockWithinTheSlot(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ForgeLoop.Forged parent = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgeLoop.PreparedBody body = new ForgeLoop.PreparedBody(parent.hash(), () -> List.of(tx()));
    loop.appendPrepared(LED_SLOT, NONCE, ONE, ONE, body, () -> List.of(tx())).orElseThrow();

    assertTrue(loop.chainDb().rollbackTo(parent.hash()), "our own block is rolled back");

    assertTrue(
        loop.appendPrepared(LED_SLOT, NONCE, ONE, ONE, body, () -> List.of(tx())).isEmpty(),
        "no second block for the same (pool, slot)");
    assertEquals(ForgeLoop.OutcomeReason.ALREADY_APPENDED, loop.lastDecision().reason());
    assertArrayEquals(parent.hash(), loop.chainDb().tip().orElseThrow().hash());
    // The next slot is not latched.
    assertTrue(loop.forgeSlot(LED_SLOT + 1, NONCE, ONE, ONE, () -> List.of(tx())).isPresent());
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 12, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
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
