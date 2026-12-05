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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>I1 — the total shed order: an all-local pool at the cap must have a victim.</b> ({@code
 * lode/plan/mempool-flood-ingest-and-diffusion.md} §3 I1.)
 *
 * <p>{@link Regression_all_local_pool_at_cap_wedges_without_an_age_backstop} pins the wedge: the
 * "never shed local" rule, absolute, refuses EVERYTHING once the pool is all-local at the cap —
 * measured live at 181,330 rejects / 0 accepts, the node off the network. The TTL is a backstop
 * (the node still wedges for the whole TTL window); this is the fix. The binary rule becomes a
 * strict priority order over victims, oldest-first within each tier:
 *
 * <ol>
 *   <li>non-local (relayed) transactions — unchanged today;
 *   <li>local transactions already diffused to at least one peer ({@link Mempool#markDiffused});
 *   <li>local transactions beyond a bounded local reserve;
 *   <li>within the reserve a local tx is truly unsheddable — the candidate is rejected as today.
 * </ol>
 *
 * <p>Gated behind {@code -Dcardano.bean.mempool.localShedReserve} / {@link
 * Mempool#setLocalShedReserve} — absent/0 (the default) keeps today's behaviour byte-for-byte.
 * Above the reserve the wedge is impossible by construction.
 */
final class Regression_all_local_pool_at_cap_sheds_beyond_a_local_reserve {

  // ---- default OFF: byte-identical to today ----------------------------------------------------

  @Test
  @DisplayName("(-) default off: the all-local wedge is byte-identical to today")
  void defaultOffKeepsTheWedgeByteIdentical() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Owner Decision 5B arms the bounded I6+I8 shed by default; this legacy pin needs the
    // pre-5B posture (both disarmed).
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(2);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), true));

    Mempool.Result relayed = mempool.admit(standaloneTx(input(2)), false);
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, relayed);
    assertEquals(
        "mempool tx-count budget exceeded (2); no non-local transaction available to shed",
        rejected.reason(),
        "without the flag the reject reason is the exact legacy string");
    assertEquals(2, mempool.size(), "nothing was shed");
  }

  // ---- the fix: an all-local pool beyond the reserve sheds its own oldest ----------------------

  @Test
  @DisplayName("(+) an all-local pool at the cap sheds its oldest beyond the reserve and accepts")
  void theTotalShedOrderUnwedgesAnAllLocalPool() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Pre-5B tier order (I1); the default I6 shed is tier-blind. See above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(8);
    mempool.setLocalShedReserve(4);
    for (int i = 0; i < 8; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i)), true));
    }
    assertEquals(8, mempool.size(), "all-local at the cap");

    // RELAYED traffic — what the wedge took off the network — is admitted again: the oldest local
    // beyond the reserve is the victim.
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTx(input(100)), false),
        "a relayed tx must find a victim in an all-local pool beyond the reserve");
    assertEquals(8, mempool.size(), "the cap still bounds the pool");
    assertFalse(mempool.hasTx(txidOf(standaloneTx(input(0)))), "the OLDEST local was shed");
    for (int i = 1; i < 8; i++) {
      assertTrue(mempool.hasTx(txidOf(standaloneTx(input(i)))), "younger locals survive: " + i);
    }
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(100)))));

    // And the flood's own next local submission also finds a victim — churn, not a wedge. The
    // relayed tx just admitted is now the only non-local, so tier 1 takes it first; once the pool
    // is all-local again, the NEXT local admission sheds the oldest local beyond the reserve.
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(101)), true));
    assertEquals(8, mempool.size());
    assertFalse(
        mempool.hasTx(txidOf(standaloneTx(input(100)))), "tier 1: the relayed tx goes first");
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(102)), true));
    assertFalse(mempool.hasTx(txidOf(standaloneTx(input(1)))), "then the oldest local");
    assertEquals(8, mempool.size());
  }

  @Test
  @DisplayName("(+) tier 1: relayed victims shed first even when locals are older")
  void nonLocalVictimsShedFirstEvenWhenLocalsAreOlder() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Pre-5B tier order (I1); the default I6 shed is tier-blind. See above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(3);
    mempool.setLocalShedReserve(1);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), true)); // local
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), false)); // rly
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(2)), true)); // local

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(3)), false));
    assertEquals(3, mempool.size());
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(0)))), "the OLDER local is NOT the victim");
    assertFalse(mempool.hasTx(txidOf(standaloneTx(input(1)))), "the relayed tx is tier 1");
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(2)))));
  }

  @Test
  @DisplayName("(+) tier 2: an already-diffused local sheds before an older undiffused one")
  void diffusedLocalsShedBeforeUndiffusedOnes() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Pre-5B tier order (I1); the default I6 shed is tier-blind. See above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(3);
    mempool.setLocalShedReserve(1);
    byte[] txA = standaloneTx(input(0));
    byte[] txB = standaloneTx(input(1));
    byte[] txC = standaloneTx(input(2));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txC, true));
    // The provider served B to at least one peer — the network can re-request it from there.
    mempool.markDiffused(txidOf(txB));

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(3)), false));
    assertEquals(3, mempool.size());
    assertTrue(mempool.hasTx(txidOf(txA)), "the older UNDIFFUSED local is kept");
    assertFalse(mempool.hasTx(txidOf(txB)), "the diffused local is the preferred victim");
    assertTrue(mempool.hasTx(txidOf(txC)));
  }

  @Test
  @DisplayName("(+) the reserve is a floor: at or below it locals are unsheddable, diffused or not")
  void theReserveIsAFloorNeverBreached() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxTxCount(2);
    mempool.setLocalShedReserve(2);
    byte[] txA = standaloneTx(input(0));
    byte[] txB = standaloneTx(input(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB, true));
    mempool.markDiffused(txidOf(txA)); // even a DIFFUSED local inside the reserve is protected
    mempool.markDiffused(txidOf(txB));

    Mempool.Result result = mempool.admit(standaloneTx(input(2)), false);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, result, "within the reserve: reject, as today");
    assertTrue(
        rejected.reason().contains("tx-count budget exceeded"),
        "still a capacity rejection: " + rejected.reason());
    assertEquals(2, mempool.size(), "nothing was evicted");
    assertTrue(mempool.hasTx(txidOf(txA)));
    assertTrue(mempool.hasTx(txidOf(txB)));
  }

  // ---- full-validation mode (the live producer's posture) ---------------------------------------

  @Test
  @DisplayName("(+) full validation: an all-local pool sheds beyond the reserve via the scratch path")
  void fullValidationShedsAnAllLocalPoolBeyondTheReserve() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 8; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(2_000_000));
    }
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(3);
    mempool.setLocalShedReserve(1);
    byte[] tx0 = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx0, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(2)), true));
    assertEquals(3, mempool.size(), "all-local at the cap");

    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTx(input(3)), false),
        "full validation sheds the oldest beyond-reserve local through admitWithEviction");
    assertEquals(3, mempool.size());
    assertFalse(mempool.hasTx(txidOf(tx0)), "the oldest local was shed");
    // POOL-01 (ii): the shed local's delta must not linger in the working overlay.
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(txidOf(tx0), 0)),
        "the shed local's produced output does not linger");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(input(0), 0)),
        "the shed local's spent base input is live again");
  }

  @Test
  @DisplayName("(+) full validation: shedding a local parent cascade-drops its held child")
  void fullValidationLocalShedCascadesOntoDependents() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 8; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(2_000_000));
    }
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(3);
    mempool.setLocalShedReserve(1);
    byte[] parent = standaloneTx(input(0));
    byte[] parentId = txidOf(parent);
    byte[] child = standaloneTx(parentId); // spends (parent, 0)
    byte[] sibling = standaloneTx(input(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(child, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(sibling, true));
    assertEquals(3, mempool.size());

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(2)), false));
    assertFalse(mempool.hasTx(parentId), "the oldest local (parent) was shed");
    assertFalse(mempool.hasTx(txidOf(child)), "the child is cascade-dropped with its parent");
    assertTrue(mempool.hasTx(txidOf(sibling)), "the unrelated local survives");
    assertTrue(mempool.size() <= 3, "the cascade only shrinks further");
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(parentId, 0)),
        "the shed parent's output does not linger in the overlay");
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return id;
  }

  /** A standalone Conway tx spending (inputId, 0) into a no-credential output, no witness needed. */
  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = MempoolTxs.spenderWitnessSet(body);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
