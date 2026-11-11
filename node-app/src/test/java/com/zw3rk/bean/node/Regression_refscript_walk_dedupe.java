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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (perf) — the RB and EB reference-script walks resolve each input once. The returned
 * lists equal what the former sizeOf-then-add walks returned, with and without the shared
 * parent-only memo, and the UTxO lookups drop: the RB walk looks each distinct input up once
 * instead of twice, and the EB walk reuses the RB walk's sizes for every parent-only transaction.
 */
final class Regression_refscript_walk_dedupe {

  private static final long SLOT = 1_000L;
  private static final int MAJOR = 12;
  private static final int BASE_SCRIPT = 100_000;
  private static final int N = 12;

  /** PlutusV1 reference script, 17 inner bytes. */
  private static final String SCRIPT_REF = "d8185811" + "82014e" + "4d01000033222220051200120011";

  /** A base map that counts {@code get}s, the seam {@code ForgePhaseTimers} wraps. */
  private static final class CountingMap extends HashMap<Transaction.Input, UtxoEntry> {
    long gets;

    @Override
    public UtxoEntry get(Object key) {
      gets++;
      return super.get(key);
    }
  }

  @Test
  void walksReturnTheSameListsAndResolveEachInputOnce() {
    CountingMap base = new CountingMap();
    for (int i = 0; i < N; i++) {
      base.put(
          new Transaction.Input(id(i), 0),
          new UtxoEntry(5_000L, null, MultiAsset.EMPTY, BASE_SCRIPT));
    }
    // t_i spends base_i and references base_{i+3} (2 distinct inputs, 200 000 bytes); every
    // third is followed by c_i spending t_i's scripted output (resolvable only inside the block).
    List<Mempool.Tx> candidates = new ArrayList<>();
    int chained = 0;
    for (int i = 0; i < N; i++) {
      Mempool.Tx t = Mempool.Tx.decode(tx(id(i), id((i + 3) % N), true));
      candidates.add(t);
      if (i % 3 != 2) {
        candidates.add(Mempool.Tx.decode(tx(t.transaction().txId(), null, true)));
        chained++;
      }
    }
    Mempool.ForgeValidationState state =
        new Mempool.ForgeValidationState(
            base, new ProtocolParams(0, 0), null, false, null, false, -1);

    // ── reference: the former walks, sizeOf then add, no memo ──
    base.gets = 0;
    int rbCut = referenceRbCut(candidates, base, LedgerValidator.MAX_REF_SCRIPT_SIZE_PER_BLOCK);
    long rbBefore = base.gets;
    assertTrue(rbCut > 2 && rbCut < candidates.size(), "fixture: the 1 MiB cap cuts mid-list");
    List<Mempool.Tx> rbExpected = candidates.subList(0, rbCut);

    int bodyN = 4;
    List<Mempool.Tx> bodySelected = rbExpected.subList(0, bodyN);
    List<Mempool.Tx> overflow = rbExpected.subList(bodyN, rbExpected.size());
    long ebCap = 450_000;
    base.gets = 0;
    int ebCut = referenceEbCut(overflow, bodySelected, base, ebCap);
    long ebBefore = base.gets;
    assertTrue(ebCut > 0 && ebCut < overflow.size(), "fixture: the EB cap cuts mid-list");
    List<Mempool.Tx> ebExpected =
        ProducerWiring.withholdDescendantsOfWithheld(
            overflow, overflow.subList(0, ebCut), SLOT, null);

    // ── without the shared memo (each public walk makes its own) ──
    assertEquals(
        rbExpected,
        ProducerWiring.retainWithinRefScriptBudget(candidates, MAJOR, state, SLOT, null));
    assertEquals(
        ebExpected,
        ProducerWiring.retainWithinEbRefScriptBudget(
            overflow, bodySelected, MAJOR, state, ebCap, SLOT, null));

    // ── with the shared memo: same lists, fewer lookups ──
    Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> memo = new HashMap<>();
    base.gets = 0;
    List<Mempool.Tx> rb =
        ProducerWiring.retainWithinRefScriptBudget(candidates, MAJOR, state, SLOT, null, memo);
    long rbAfter = base.gets;
    assertEquals(rbExpected, rb);
    base.gets = 0;
    List<Mempool.Tx> eb =
        ProducerWiring.retainWithinEbRefScriptBudget(
            overflow, bodySelected, MAJOR, state, ebCap, SLOT, null, memo);
    long ebAfter = base.gets;
    assertEquals(ebExpected, eb);

    // RB: every walked tx (kept + the one that hits the cap) has 2 distinct inputs, or 1 if it is
    // a chained tx; each is now resolved once through the parent, not twice.
    long distinctRb = distinctInputs(candidates.subList(0, Math.min(candidates.size(), rbCut + 1)));
    assertEquals(distinctRb, rbAfter, "one parent lookup per distinct input");
    assertTrue(rbAfter < rbBefore, "before=" + rbBefore + " after=" + rbAfter);
    // EB: parent-only txs hit the memo; only the chained txs (one parent miss each) look anything
    // up.
    long chainedWalked = 0;
    List<Mempool.Tx> walked = new ArrayList<>(bodySelected);
    walked.addAll(overflow.subList(0, Math.min(overflow.size(), ebCut + 1)));
    for (Mempool.Tx t : walked) {
      if (t.transaction().inputs().size() == 1 && t.transaction().referenceInputs().isEmpty()) {
        chainedWalked++;
      }
    }
    assertEquals(chainedWalked, ebAfter, "the EB walk reuses the RB walk's parent-only sizes");
    assertTrue(ebAfter < ebBefore, "before=" + ebBefore + " after=" + ebAfter);
    System.out.printf(
        "refscript-walk lookups: RB before=%d after=%d (%d txs walked, %d chained); EB before=%d"
            + " after=%d%n",
        rbBefore, rbAfter, rbCut + 1, chained, ebBefore, ebAfter);
  }

  /** The former RB walk: sizeOf, test the cap, add (which sizes again). Returns the kept count. */
  private static int referenceRbCut(
      List<Mempool.Tx> candidates, Map<Transaction.Input, UtxoEntry> base, long cap) {
    LedgerValidator.BlockRefScriptTally tally =
        new LedgerValidator.BlockRefScriptTally(MAJOR, base::get);
    for (int i = 0; i < candidates.size(); i++) {
      Mempool.Tx tx = candidates.get(i);
      if (tally.total() + tally.sizeOf(tx.transaction()) > cap) {
        return i;
      }
      tally.add(tx.transaction(), tx.valid());
    }
    return candidates.size();
  }

  /** The former EB walk (before descendant withholding). Returns the kept prefix length. */
  private static int referenceEbCut(
      List<Mempool.Tx> overflow,
      List<Mempool.Tx> body,
      Map<Transaction.Input, UtxoEntry> base,
      long cap) {
    LedgerValidator.BlockRefScriptTally tally =
        new LedgerValidator.BlockRefScriptTally(MAJOR, base::get);
    for (Mempool.Tx tx : body) {
      tally.add(tx.transaction(), tx.valid());
    }
    long used = 0;
    for (int i = 0; i < overflow.size(); i++) {
      Mempool.Tx tx = overflow.get(i);
      long size = tally.sizeOf(tx.transaction());
      if (used + size > cap) {
        return i;
      }
      used += size;
      tally.add(tx.transaction(), tx.valid());
    }
    return overflow.size();
  }

  private static long distinctInputs(List<Mempool.Tx> txs) {
    long n = 0;
    for (Mempool.Tx t : txs) {
      n += t.transaction().inputs().size() + t.transaction().referenceInputs().size();
    }
    return n;
  }

  private static byte[] id(int i) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) (0x40 + i));
    return a;
  }

  /** Spends {@code in}#0, optionally references {@code refIn}#0; one scripted output #0. */
  private static byte[] tx(byte[] in, byte[] refIn, boolean scripted) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    CborWriter w =
        new CborWriter()
            .writeMapHeader(refIn == null ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(scripted ? 3 : 2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(5_000);
    if (scripted) {
      w.writeUInt(3).writeEncoded(HexFormat.of().parseHex(SCRIPT_REF));
    }
    w.writeUInt(2).writeUInt(0);
    if (refIn != null) {
      w.writeUInt(18).writeArrayHeader(1).writeArrayHeader(2).writeBytes(refIn).writeUInt(0);
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(w.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
