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
import com.zw3rk.bean.crypto.Blake2b;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * I8 regression — the at-cap shed under a <b>woven</b> pool (the 2026-08-29 magic-164 flood
 * shape): every held transaction chains off one ancient ancestor, so the oldest root's dependent
 * closure spans (here: is) the whole pool and exceeds {@code MAX_EVICTIONS}. The armed I6 shed
 * ({@link Mempool#setAtCapShedOldest}) then finds no victim within its bounds and every at-cap
 * admission is rejected — measured live as 262,144+ refusals ("no victim is sheddable within its
 * bounds") while the generator offered ~560 tx/s, which severed the generator's tx chains and
 * wedged the whole stress run.
 *
 * <p>Cases, in one pool build (a 4,098-tx chain at a 4,098 cap — one past {@code MAX_EVICTIONS =
 * 4096}):
 *
 * <ul>
 *   <li><b>(−) default</b>: the fallback disarmed — the at-cap admit still rejects with the I6
 *       bounded-reject reason, byte-for-byte today's behaviour.
 *   <li><b>(+) armed, invalid candidate</b>: a candidate spending an absent input is rejected and
 *       the pool — including the leaf the fallback provisionally journaled out — is restored
 *       bit-for-bit (decide-then-commit, POOL-01).
 *   <li><b>(+) armed, valid candidate</b>: admitted by evicting the newest shed-eligible LEAF (the
 *       chain tip — no held transaction reads its outputs), closure of exactly one: the tip's
 *       spent parent-output is visible again, the tip's own output is gone, the candidate's output
 *       resolves, and the pool stays at the cap.
 * </ul>
 */
final class Regression_at_cap_shed_woven_closure_leaf_fallback {

  private static final long COIN = 1_000L;

  /** One past the I6 closure bound ({@code Mempool.MAX_EVICTIONS} = 4096). */
  private static final int CAP = 4_098;


  @Test
  void wovenClosureAtCap_leafFallbackShedsTheTip_andDefaultStaysRejecting() {
    Transaction.Input baseA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input baseB = new Transaction.Input(filled(32, 0x0B), 0);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(baseA, UtxoEntry.ofCoin(COIN));
    base.put(baseB, UtxoEntry.ofCoin(COIN));

    Mempool mempool = new Mempool(base, null, -1, 1 << 26);
    mempool.setMaxTxCount(CAP);
    mempool.setAtCapShedOldest(true);
    // Owner Decision 5B arms the I8 leaf fallback by default; the bounded-reject branch below
    // pins the I6-without-I8 posture, so disarm it explicitly (re-armed later in this test).
    mempool.setAtCapShedLeafFallback(false);

    // One chain of CAP transactions off baseA: the oldest root's dependent closure is the whole
    // pool (CAP > MAX_EVICTIONS), the exact woven shape the live flood produced.
    Transaction.Input in = baseA;
    byte[] tipTxid = null;
    byte[] tipParentTxid = null;
    for (int i = 0; i < CAP; i++) {
      byte[] cbor = stx(in);
      byte[] txid = txidOf(cbor);
      assertInstanceOf(
          Mempool.Accepted.class, mempool.admit(cbor, false), "chain build admit #" + i);
      tipParentTxid = in.txId();
      tipTxid = txid;
      in = new Transaction.Input(txid, 0);
    }
    assertEquals(CAP, mempool.size(), "pool at the cap after the chain build");

    // (−) Default (fallback disarmed): at the cap the oldest root's closure exceeds the bound, so
    // the armed shed finds no victim and the admission is rejected — today's behaviour.
    byte[] candidate = stx(baseB);
    Mempool.Result rejected = mempool.admit(candidate, false);
    Mempool.Rejected reject = assertInstanceOf(Mempool.Rejected.class, rejected);
    assertTrue(
        reject.reason().contains("no victim is sheddable within its bounds"),
        "the I6 bounded-reject reason, got: " + reject.reason());
    assertEquals(CAP, mempool.size(), "a rejected admission changes nothing");
    assertTrue(mempool.hasTx(tipTxid), "the chain tip is still held");

    // Arm the I8 leaf fallback.
    mempool.setAtCapShedLeafFallback(true);

    // (+) A candidate that fails validation must restore the pool bit-for-bit — the provisionally
    // journaled-out leaf included (decide-then-commit).
    byte[] absent = Blake2b.hash256("absent-input".getBytes(StandardCharsets.UTF_8));
    Mempool.Result invalid = mempool.admit(stx(new Transaction.Input(absent, 0)), false);
    assertInstanceOf(Mempool.Rejected.class, invalid, "absent-input candidate is rejected");
    assertEquals(CAP, mempool.size(), "a rejected fallback admission changes nothing");
    assertTrue(mempool.hasTx(tipTxid), "the leaf survives a rejected candidate");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(tipTxid, 0)),
        "the leaf's output is still visible after the restore");

    // (+) A valid candidate is admitted by evicting the newest shed-eligible leaf: the chain tip.
    Mempool.Result accepted = mempool.admit(candidate, false);
    assertInstanceOf(
        Mempool.Accepted.class,
        accepted,
        "with the leaf fallback armed the woven pool admits at the cap");
    byte[] candidateTxid = txidOf(candidate);
    assertEquals(CAP, mempool.size(), "one leaf out, one candidate in — still at the cap");
    assertFalse(mempool.hasTx(tipTxid), "the chain tip (the only leaf) was the victim");
    assertTrue(mempool.hasTx(tipParentTxid), "the tip's parent survives — closure of exactly one");
    assertTrue(mempool.hasTx(candidateTxid), "the candidate is held");
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(tipTxid, 0)),
        "the evicted leaf's output is gone from the working overlay");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(tipParentTxid, 0)),
        "the parent-output the leaf spent is visible again");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(candidateTxid, 0)),
        "the candidate's output resolves");
    assertFalse(mempool.resolvesInWorking(baseB), "the candidate spent its base input");
  }

  // ---- tx universe helpers (mirrors MempoolAtCapShedOldestModelTest) ---------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] stx(Transaction.Input input) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(MempoolTxs.spenderWitnessSet(body))
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }
}
