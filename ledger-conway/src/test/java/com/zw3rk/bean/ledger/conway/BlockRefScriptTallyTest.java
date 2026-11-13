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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link LedgerValidator.BlockRefScriptTally}: the pre-computed-size {@code add} and the
 * parent-only size memo are exact refinements of {@code sizeOf} then {@code add}.
 */
final class BlockRefScriptTallyTest {

  /** PlutusV1 reference script, 17 inner bytes (see StrictRefScriptCheckTest). */
  private static final String SCRIPT_REF = "d8185811" + "82014e" + "4d01000033222220051200120011";

  private static final int N = 4;

  private final Map<Transaction.Input, UtxoEntry> base = new HashMap<>();

  /** Spends base_i#0 and references base_{i+1}#0; its output #0 carries a reference script. */
  private Transaction baseTx(int i) {
    return decode(tx(id(i), 0, id((i + 1) % N), 0, true));
  }

  /** Spends the script-carrying output #0 of {@code parent}, which exists only inside the block. */
  private Transaction chained(Transaction parent) {
    return decode(tx(parent.txId(), 0, null, 0, true));
  }

  private void seedBase() {
    for (int i = 0; i < N; i++) {
      base.put(
          new Transaction.Input(id(i), 0),
          new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 100 * (i + 1)));
    }
  }

  private List<Transaction> sequence() {
    List<Transaction> seq = new ArrayList<>();
    Transaction t0 = baseTx(0);
    Transaction t1 = baseTx(1);
    Transaction c0 = chained(t0);
    seq.add(t0);
    seq.add(t1);
    seq.add(c0);
    seq.add(baseTx(2));
    seq.add(chained(t1));
    seq.add(chained(c0));
    return seq;
  }

  @Test
  void precomputedSizeAddMatchesAddAtProtocol10And12() {
    seedBase();
    for (int major : new int[] {10, 12}) {
      LedgerValidator.BlockRefScriptTally plain =
          new LedgerValidator.BlockRefScriptTally(major, base::get);
      LedgerValidator.BlockRefScriptTally fast =
          new LedgerValidator.BlockRefScriptTally(major, base::get);
      for (Transaction t : sequence()) {
        assertEquals(plain.sizeOf(t), fast.sizeOf(t), "sizes agree, protocol " + major);
        assertEquals(plain.add(t, true), fast.add(t, true, fast.sizeOf(t)), "protocol " + major);
      }
      assertEquals(plain.total(), fast.total());
      assertTrue(plain.total() > 0, "fixture: the sequence carries reference scripts");
    }
    // The chain matters at 12 and not at 10.
    LedgerValidator.BlockRefScriptTally t10 =
        new LedgerValidator.BlockRefScriptTally(10, base::get);
    LedgerValidator.BlockRefScriptTally t12 =
        new LedgerValidator.BlockRefScriptTally(12, base::get);
    for (Transaction t : sequence()) {
      t10.add(t, true);
      t12.add(t, true);
    }
    assertTrue(t12.total() > t10.total(), "a chained spend resolves its parent's script from 11");
  }

  @Test
  void memoReturnsTheFreshSizeAndRecordsOnlyParentOnlyTransactions() {
    seedBase();
    Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> memo = new HashMap<>();
    LedgerValidator.BlockRefScriptTally tally =
        new LedgerValidator.BlockRefScriptTally(12, base::get);
    Transaction t0 = baseTx(0);

    assertEquals(tally.sizeOf(t0), tally.sizeOf(t0, memo));
    assertEquals(
        1, memo.size(), "a transaction whose inputs all resolve in the parent is memoised");
    assertEquals(tally.sizeOf(t0), tally.sizeOf(t0, memo), "the hit equals the fresh size");
    tally.add(t0, true, tally.sizeOf(t0, memo));

    Transaction c0 = chained(t0);
    long fresh = tally.sizeOf(c0);
    assertTrue(fresh > 0, "fixture: the chained input carries a script");
    assertEquals(fresh, tally.sizeOf(c0, memo));
    assertFalse(
        memo.containsKey(new LedgerValidator.BlockRefScriptTally.TxIdKey(c0.txId())),
        "an input resolved from the in-block map is not parent-only");

    Transaction missing = decode(tx(filled(0x77), 0, null, 0, false));
    assertEquals(0, tally.sizeOf(missing, memo));
    assertFalse(
        memo.containsKey(new LedgerValidator.BlockRefScriptTally.TxIdKey(missing.txId())),
        "an unresolved input is not memoised");
    assertEquals(1, memo.size());

    // Protocol 10 has no in-block resolution: the chained spend resolves nowhere, not memoised.
    LedgerValidator.BlockRefScriptTally t10 =
        new LedgerValidator.BlockRefScriptTally(10, base::get);
    Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> memo10 = new HashMap<>();
    t10.add(t0, true);
    assertEquals(0, t10.sizeOf(c0, memo10));
    assertTrue(memo10.isEmpty());
  }

  @Test
  void aParentOnlySizeIsTheSameInAnyTallyState() {
    seedBase();
    Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> memo = new HashMap<>();
    Transaction t2 = baseTx(2);
    LedgerValidator.BlockRefScriptTally fresh =
        new LedgerValidator.BlockRefScriptTally(12, base::get);
    long memoised = fresh.sizeOf(t2, memo);
    assertTrue(memoised > 0);

    LedgerValidator.BlockRefScriptTally later =
        new LedgerValidator.BlockRefScriptTally(12, base::get);
    Transaction t0 = baseTx(0);
    later.add(t0, true);
    later.add(chained(t0), true);
    assertEquals(memoised, later.sizeOf(t2), "tally state does not change a parent-only size");
    assertEquals(memoised, later.sizeOf(t2, memo));
  }

  /**
   * The tally keeps only reference-script sizes for in-block outputs. Its total must equal an
   * oracle that builds a whole {@link UtxoEntry} per produced output with {@link
   * LedgerValidator#entryOf} (the earlier overlay), at pv<=10 and pv>=11, with sizes from the base
   * (100..400 and the script's 17), an unscripted output, a spent-in-overlay input, a missing input
   * and an invalid transaction.
   */
  @Test
  void overlaySizesMatchAnEntryOfOracle() {
    seedBase();
    Transaction t0 = baseTx(0);
    Transaction t1 = baseTx(1);
    Transaction c0 = chained(t0);
    Transaction plain = decode(tx(id(3), 0, null, 0, false));
    Transaction fromUnscripted = chained(plain);
    Transaction missing = decode(tx(filled(0x77), 0, filled(0x78), 0, true));
    Transaction invalid = decode(tx(id(2), 0, id(3), 0, true));
    List<Transaction> seq =
        List.of(t0, t1, c0, plain, fromUnscripted, missing, chained(c0), invalid, chained(missing));
    for (int major : new int[] {10, 11, 12}) {
      LedgerValidator.BlockRefScriptTally tally =
          new LedgerValidator.BlockRefScriptTally(major, base::get);
      Map<Transaction.Input, UtxoEntry> overlay = new HashMap<>();
      long expected = 0;
      for (int k = 0; k < seq.size(); k++) {
        Transaction t = seq.get(k);
        boolean valid = t != invalid;
        long size = 0;
        java.util.Set<Transaction.Input> counted = new java.util.HashSet<>();
        for (List<Transaction.Input> group : List.of(t.inputs(), t.referenceInputs())) {
          for (Transaction.Input in : group) {
            if (counted.add(in)) {
              UtxoEntry e = base.get(in);
              if (e == null && major > 10) {
                e = overlay.get(in);
              }
              size += e == null ? 0 : e.refScriptSize();
            }
          }
        }
        assertEquals(size, tally.sizeOf(t), "size of tx " + k + " at protocol " + major);
        expected += size;
        assertEquals(
            expected, tally.add(t, valid), "running total after tx " + k + ", pv " + major);
        if (valid) {
          for (int i = 0; i < t.outputs().size(); i++) {
            overlay.putIfAbsent(
                new Transaction.Input(t.txId(), i), LedgerValidator.entryOf(t.outputs().get(i)));
          }
        }
      }
      assertTrue(expected > 0, "fixture: the sequence carries reference scripts");
    }
  }

  // ── fixture ─────────────────────────────────────────────────────────────────────────────────

  private static Transaction decode(byte[] raw) {
    return Mempool.Tx.decode(raw).transaction();
  }

  private static byte[] id(int i) {
    return filled(0x10 + i);
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Spends {@code in}#{@code ix}, optionally references one input; one output, maybe scripted. */
  private static byte[] tx(byte[] in, long ix, byte[] refIn, long refIx, boolean scripted) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    CborWriter w =
        new CborWriter()
            .writeMapHeader(refIn == null ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in)
            .writeUInt(ix)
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
      w.writeUInt(18).writeArrayHeader(1).writeArrayHeader(2).writeBytes(refIn).writeUInt(refIx);
    }
    byte[] body = w.toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
