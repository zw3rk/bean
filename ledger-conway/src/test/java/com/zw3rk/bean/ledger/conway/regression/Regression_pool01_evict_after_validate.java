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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * POOL-01 (finding A2, 2026-07-15 review): {@code Mempool.admit} used to evict the oldest held
 * transactions <em>before</em> validating the candidate, and never repaired the working overlay
 * after an eviction. Two hazards followed:
 *
 * <ol>
 *   <li><b>Unauthenticated eviction primitive</b> — an invalid-but-well-formed transaction could
 *       evict up to {@code MAX_EVICTIONS} <em>valid</em> held transactions and then be rejected, so
 *       a rejection was <em>not</em> state-preserving.
 *   <li><b>Stale overlay after eviction</b> — evicting an accepted parent did not remove its
 *       produced outputs from the working overlay, so a later child could be admitted spending an
 *       evicted parent's output.
 * </ol>
 *
 * <p>The fix makes admission a pure decision over a snapshot: the candidate is validated against a
 * survivor overlay <em>before</em> any eviction is committed (a rejection is bit-for-bit
 * state-preserving), and an acceptance under capacity pressure rebuilds the overlay from the
 * surviving set plus the candidate — so an evicted transaction's outputs cannot linger. The #135
 * anti-wedge intent is preserved: a genuinely full mempool can still make room for a <em>valid</em>
 * transaction, but only after the candidate passes.
 *
 * <p>These are the black-box regression cases (public API only); the pure reference-model
 * equivalence + overlay-invariant acceptance test lives in {@code MempoolPool01ModelTest} (which
 * needs the package-private working-overlay seam). Tx universe: single-input / single-output,
 * ada-only, exact value conservation (fee 0), spending a no-credential (Byron/bootstrap header
 * {@code 0x80}) output so a child chains onto a parent's output with no witness. Every such
 * standalone tx has the same byte length, so a byte budget is an integer multiple of it.
 */
final class Regression_pool01_evict_after_validate {

  private static final long COIN = 1_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A standalone Conway tx spending {@code input} into one no-credential output, fee 0. */
  private static byte[] stx(Transaction.Input input) {
    return stxWithWits(input, NO_WITS);
  }

  private static byte[] stxWithWits(Transaction.Input input, byte[] rawWits) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential()) // Byron/bootstrap header ⇒ null credential, no witness
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2) // fee
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  // ---- (i) an invalid admission evicts NOTHING (the eviction-before-validate hazard)
  // -------------

  @Test
  void invalidAdmissionEvictsNothingFromAFullMempool() {
    Transaction.Input b0 = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] valid = stx(b0);
    // Budget holds exactly one tx: after the first admit the mempool is byte-full.
    Mempool mempool = new Mempool(baseWith(b0), null, -1, valid.length + Mempool.PER_TX_OVERHEAD);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(valid));
    byte[] validId = txidOf(valid);
    assertEquals(1, mempool.size());
    assertEquals(valid.length + Mempool.PER_TX_OVERHEAD, mempool.byteSize());

    // An invalid-but-well-formed submission: decodes fine, but spends an input absent from the base
    // (BadInputsUTxO). Pre-fix, admit() evicted the held valid tx "to make room" and then rejected.
    Transaction.Input absent = new Transaction.Input(filled(32, 0xFF), 0);
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(stx(absent)));

    assertEquals(1, mempool.size(), "an invalid admission must not evict a held valid transaction");
    assertTrue(mempool.hasTx(validId), "the pre-existing valid tx is still held after the reject");
    assertEquals(valid.length + Mempool.PER_TX_OVERHEAD, mempool.byteSize(), "byte accounting is unchanged by a reject");
  }

  @Test
  void relaxedInvalidAdmissionEvictsNothingFromAFullMempool() {
    Transaction.Input b0 = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] valid = stx(b0);
    Mempool mempool = Mempool.witnessesValid(valid.length + Mempool.PER_TX_OVERHEAD); // holds exactly one tx, witness-only
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(valid));
    byte[] validId = txidOf(valid);

    // A decodable tx with an invalid witness (a signature over the wrong message).
    byte[] secret = filled(32, 0x42);
    byte[] vkey = Ed25519.derivePublicKey(secret);
    byte[] wrongSig = Ed25519.sign(secret, Blake2b.hash256(new byte[] {9}));
    byte[] badWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(wrongSig)
            .toByteArray();
    byte[] invalid = stxWithWits(new Transaction.Input(filled(32, 0xCC), 0), badWits);
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(invalid));

    assertEquals(1, mempool.size(), "a relaxed invalid admission must not evict the held valid tx");
    assertTrue(mempool.hasTx(validId));
    assertEquals(valid.length + Mempool.PER_TX_OVERHEAD, mempool.byteSize());
  }

  // ---- (ii) an evicted parent's output cannot be spent by a later child
  // --------------------------

  @Test
  void evictedParentOutputIsNotSpendableByALaterChild() {
    Transaction.Input b0 = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] parent = stx(b0);
    byte[] parentId = txidOf(parent);
    // One-tx budget: admitting the child forces eviction of the (oldest) parent to make room.
    Mempool mempool = new Mempool(baseWith(b0), null, -1, parent.length + Mempool.PER_TX_OVERHEAD);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent));

    byte[] child = stx(new Transaction.Input(parentId, 0)); // spends the parent's output
    byte[] childId = txidOf(child);
    // Making room can only be done by evicting the parent, on which the child depends — so the
    // child
    // must be hard-rejected, never displaced-then-admitted against a stale overlay. Pre-fix,
    // admit()
    // evicted the parent, left its output in the overlay, and admitted the child spending it.
    assertInstanceOf(
        Mempool.Rejected.class,
        mempool.admit(child),
        "a child that can only fit by evicting its own parent must be hard-rejected");
    assertTrue(mempool.hasTx(parentId), "hard-reject leaves the parent held (nothing evicted)");
    assertFalse(mempool.hasTx(childId), "the child was not admitted against a stale overlay");
    assertEquals(1, mempool.size());
    assertEquals(parent.length + Mempool.PER_TX_OVERHEAD, mempool.byteSize());
  }
}
