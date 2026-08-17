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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Linear Leios D2 task ({@code lode/plan/multi-fork-leios-handoff.md}): the dual ledger state
 * for {@code S = LedgerHandle} backed by a {@link MultiForkUtxo}. {@link LeiosDualLedgerState}
 * resolves the base handle the next Ranking Block extends and forks it (O(1) copy-on-write) into a
 * fresh speculative line — a CertRB extends the certified EB's handle; a plain TxRB extends the
 * predecessor RB's handle (CIP-0164 §9). These tests mirror the abstract-{@code S} §9 selection in
 * {@code LeiosEbApplicatorTest} so the binding keeps the exact same semantics, plus the {@link
 * MultiForkUtxo} fork-independence guarantee:
 *
 * <ul>
 *   <li>(+) a CertRB's base = the certified EB's handle (forked from it);
 *   <li>(+) a TxRB's base = the predecessor RB's handle (forked from it);
 *   <li>(+) the two forks are independent — applying to one does not affect the other (CoW);
 *   <li>(-) a CertRB referencing an unknown/missing EB errors (§9).
 * </ul>
 */
final class LeiosDualLedgerStateTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] t = new byte[32];
    t[0] = (byte) n;
    t[1] = (byte) (n >>> 8);
    return t;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)};
  }

  private static byte[] ebHash(int n) {
    byte[] h = new byte[32];
    h[0] = (byte) 0xEB;
    h[1] = (byte) n;
    return h;
  }

  private static UtxoKey key(int id, int ix) {
    return new UtxoKey(txId(id), ix);
  }

  /** A settled store holding {@code (1,0)->100} and {@code (2,0)->200}, flushed into a run. */
  private static LsmUtxoStore settledWith12(Path dir) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(txId(1), 0, val(100), 5);
    s.put(txId(2), 0, val(200), 5);
    s.flush(5);
    return s;
  }

  // ---- (+) a CertRB's base = the certified EB's handle (forked from it) ------

  @Test
  void certRbBaseIsForkedFromTheCertifiedEbHandle(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-predecessor");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      // The predecessor RB's line carries (3,0); the certified EB's line carries a DIFFERENT key
      // (4,0) so we can tell which parent the CertRB actually forked from.
      forks.apply("rb-predecessor", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      Object ebFork = dual.registerEb(ebHash(1), "rb-predecessor");
      forks.apply(ebFork, Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);

      // A CertRB certifying EB#1 must extend the certified EB's handle, not the predecessor's.
      LeiosRbFields certRb = LeiosRbFields.announcing(ebHash(1), 42, true);
      Object childFork = dual.baseFork(certRb, "rb-predecessor", "rb-child");
      LedgerHandle base = forks.handle(childFork);

      assertEquals(LeiosEbApplicator.RbKind.CERT_RB, LeiosEbApplicator.RbKind.of(certRb));
      // The certified EB's create (4,0) is visible — it forked from the EB handle ...
      assertArrayEquals(val(400), base.get(txId(4), 0).orElseThrow(), "certified EB's output");
      // ... and so is the prefix the EB inherited (3,0 from the predecessor before the EB forked).
      assertArrayEquals(val(300), base.get(txId(3), 0).orElseThrow(), "EB's inherited prefix");
      assertNotEquals("rb-predecessor", childFork, "the CertRB gets its own fork id");
    }
  }

  // ---- (+) a TxRB's base = the predecessor RB's handle (forked from it) ------

  @Test
  void txRbBaseIsForkedFromThePredecessorHandle(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-predecessor");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      // The predecessor RB's line carries (3,0); an EB line (which a TxRB must NOT use) carries
      // (4,0).
      forks.apply("rb-predecessor", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      Object ebFork = dual.registerEb(ebHash(1), "rb-predecessor");
      forks.apply(ebFork, Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);

      // A plain TxRB (certified_eb bit clear) must extend the PREDECESSOR's handle.
      LeiosRbFields txRb = LeiosRbFields.none();
      Object childFork = dual.baseFork(txRb, "rb-predecessor", "rb-child");
      LedgerHandle base = forks.handle(childFork);

      assertEquals(LeiosEbApplicator.RbKind.TX_RB, LeiosEbApplicator.RbKind.of(txRb));
      assertArrayEquals(val(300), base.get(txId(3), 0).orElseThrow(), "predecessor's output");
      // The EB's create is NOT visible — a TxRB does not extend any EB.
      assertTrue(base.get(txId(4), 0).isEmpty(), "TxRB must not see the EB's output");
      assertNotEquals("rb-predecessor", childFork, "the TxRB gets its own fork id");
    }
  }

  // ---- (+) the two forks are independent — applying to one does not affect the other (CoW) ----

  @Test
  void theTwoForksAreIndependentCopyOnWrite(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-predecessor");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      forks.apply("rb-predecessor", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      Object ebFork = dual.registerEb(ebHash(1), "rb-predecessor");
      forks.apply(ebFork, Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);

      // Two speculative RB lines off the SAME predecessor/EB substrate: a CertRB and a TxRB.
      Object certChild =
          dual.baseFork(LeiosRbFields.announcing(ebHash(1), 42, true), "rb-predecessor", "cert");
      Object txChild = dual.baseFork(LeiosRbFields.none(), "rb-predecessor", "txrb");

      // Diverge each fork with its OWN create. CoW: this must not leak into the other.
      forks.apply(certChild, Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12);
      forks.apply(txChild, Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 12);

      LedgerHandle cert = forks.handle(certChild);
      LedgerHandle tx = forks.handle(txChild);

      // The CertRB fork sees its own (5,0) + the certified EB's (4,0); the TxRB sees neither.
      assertArrayEquals(val(500), cert.get(txId(5), 0).orElseThrow(), "cert fork's own create");
      assertArrayEquals(val(400), cert.get(txId(4), 0).orElseThrow(), "cert fork sees the EB");
      assertTrue(cert.get(txId(6), 0).isEmpty(), "TxRB's create did NOT leak into the cert fork");

      // The TxRB fork sees its own (6,0) + the predecessor's (3,0); not the EB's, not the cert
      // fork's.
      assertArrayEquals(val(600), tx.get(txId(6), 0).orElseThrow(), "tx fork's own create");
      assertArrayEquals(val(300), tx.get(txId(3), 0).orElseThrow(), "tx fork sees the predecessor");
      assertTrue(tx.get(txId(4), 0).isEmpty(), "the EB's create did NOT leak into the tx fork");
      assertTrue(
          tx.get(txId(5), 0).isEmpty(), "the cert fork's create did NOT leak into the tx fork");

      // The shared parents (predecessor + EB) are themselves untouched by either child (immutable).
      assertTrue(forks.handle("rb-predecessor").get(txId(5), 0).isEmpty(), "predecessor untouched");
      assertTrue(forks.handle(ebFork).get(txId(5), 0).isEmpty(), "EB handle untouched");
    }
  }

  // ---- (-) a CertRB referencing an unknown/missing EB errors (§9) -------------

  @Test
  void certRbReferencingAnUnknownEbErrors(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-predecessor");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      // EB#2 was never registered (its fork does not exist) -> §9 error.
      LeiosRbFields certUnknown = LeiosRbFields.announcing(ebHash(2), 7, true);
      assertThrows(
          IllegalStateException.class,
          () -> dual.baseFork(certUnknown, "rb-predecessor", "rb-child"));
    }
  }

  // ---- A-MED-25b: certify() must deregister the losers it prunes ---------------

  /**
   * A-MED-25b. {@link LeiosDualLedgerState#certify} prunes the EB forks a certification abandons; it
   * must also drop them from the resolution index. Leaving them made {@link
   * LeiosDualLedgerState#hasEb} <b>lie</b>: the documented pre-CertRB ordering check passed for an
   * EB whose fork was already gone, and {@link
   * com.zw3rk.bean.storage.MultiForkUtxo#fork} then died with a misleading {@code unknown
   * parent fork} {@link IllegalArgumentException} instead of the §9 diagnosis.
   */
  @Test
  void certifyDeregistersThePrunedLosersSoHasEbDoesNotLie(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      Object winnerFork = dual.registerEb(ebHash(1), "rb");
      Object loserFork = dual.registerEb(ebHash(2), "rb");
      assertTrue(dual.hasEb(ebHash(1)));
      assertTrue(dual.hasEb(ebHash(2)));

      dual.certify(ebHash(1)); // adopts EB#1's line and prunes EB#2's

      // (+) the certified EB stays resolvable — a later CertRB extends its handle (CIP-0164 §9).
      assertTrue(dual.hasEb(ebHash(1)), "the certified EB stays resolvable");
      Object child = dual.baseFork(LeiosRbFields.announcing(ebHash(1), 42, true), "rb", "rb-child");
      assertEquals("rb-child", child, "the CertRB got its own fork");
      assertSame(
          forks.handle(winnerFork),
          forks.handle(child),
          "forked (CoW) off the certified EB's handle");

      // (-) the pruned loser must NOT be advertised as resolvable ...
      assertTrue(forks.handle(loserFork) == null, "the loser's fork was pruned");
      assertFalse(dual.hasEb(ebHash(2)), "hasEb must not advertise a pruned fork");
      // ... and a CertRB naming it fails with the §9 diagnosis, not `unknown parent fork`.
      LeiosRbFields staleCert = LeiosRbFields.announcing(ebHash(2), 43, true);
      IllegalStateException e =
          assertThrows(
              IllegalStateException.class, () -> dual.baseFork(staleCert, "rb", "rb-child-2"));
      assertTrue(
          e.getMessage().contains("has not been applied"),
          "the §9 error, not a misleading fork-registry failure: " + e.getMessage());
    }
  }

  /**
   * A-MED-25b (leak). Every EB ever registered used to stay in the resolution index for the process
   * lifetime of an always-on Leios node. Drive many certification rounds and assert the index stays
   * bounded while the newest certified EB is always still resolvable.
   */
  @Test
  void theEbResolutionIndexStaysBoundedAcrossManyCertifications(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-0");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      int rounds = 300;
      int ebsPerRound = 3;
      Object rb = "rb-0";
      int maxIndex = 0;
      for (int r = 0; r < rounds; r++) {
        for (int e = 0; e < ebsPerRound; e++) {
          dual.registerEb(ebHash(r * 10 + e), rb);
        }
        Object winner = dual.certify(ebHash(r * 10)); // EB 0 of the round wins
        if (!rb.equals(winner)) {
          forks.prune(rb); // the superseded predecessor line (as the follow loop does)
        }
        rb = winner;
        maxIndex = Math.max(maxIndex, dual.resolvableEbCount());
        assertTrue(dual.hasEb(ebHash(r * 10)), "the round's certified EB is resolvable");
        assertFalse(dual.hasEb(ebHash(r * 10 + 1)), "the round's losers are deregistered");
      }
      assertEquals(0, dual.inFlightCount(), "nothing left in flight");
      assertTrue(
          maxIndex <= 32 + ebsPerRound,
          "the EB resolution index must stay bounded, not grow with total EBs: " + maxIndex);
      assertTrue(
          dual.resolvableEbCount() < rounds,
          "900 EBs streamed, index holds " + dual.resolvableEbCount());
    }
  }

  @Test
  void certRbWithoutAnAnnouncedEbHashErrors(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-predecessor");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      // certified_eb bit set but no announced_eb hash to identify which EB -> a malformed CertRB.
      LeiosRbFields certNoHash = new LeiosRbFields(java.util.Optional.empty(), 0, true);
      assertEquals(LeiosEbApplicator.RbKind.CERT_RB, LeiosEbApplicator.RbKind.of(certNoHash));
      assertThrows(
          IllegalStateException.class,
          () -> dual.baseFork(certNoHash, "rb-predecessor", "rb-child"));
    }
  }
}
