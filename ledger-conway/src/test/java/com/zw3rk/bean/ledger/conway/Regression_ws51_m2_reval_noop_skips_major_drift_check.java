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

import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.input;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.scriptLocked;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.v3;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS51 M2: {@link Mempool#majorDriftedSinceLastJudged()} is consulted only inside {@link
 * Mempool#revalidate()}. {@link Mempool#pruneConfirmed(java.util.Collection, java.util.Collection,
 * long)} returns without ever calling {@code revalidate()} when the R1 no-op fast path (armed by
 * {@code -Dcardano.bean.mempool.reval.noop}) finds nothing held touched by the adopted block — so a
 * major that drifted with NO setter call (a {@code setDijkstraTip} supplier tracking the followed
 * chain tip, exactly as WS43 covers for {@link Mempool#revalidate()} itself) is never caught: the
 * held set keeps a stale major's verdict, open for the forge, across an arbitrary run of foreign
 * blocks.
 */
final class Regression_ws51_m2_reval_noop_skips_major_drift_check {

  @Test
  @DisplayName("(-) a foreign block's R1 no-op path must still catch a drifted major")
  void r1NoOpFastPathMustStillCatchAMajorDrift() {
    WitnessSet.PlutusScript pass = v3(Phase2AdmitFixture.PASS);
    Transaction.Input spend = input(0x61, 0);
    Transaction.Input collateral = input(0xD6, 1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spend, scriptLocked(pass, 3_000_000L));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);
    mempool.setProtocolMajor(11); // Conway: the legacy list form is still legal

    // Installed once, exactly as the node wires it: a supplier tracking the followed chain tip's
    // era (see MempoolProtocolMajorRebuildTest's WS43 test for the same pattern against
    // revalidate() directly).
    AtomicBoolean tipIsDijkstra = new AtomicBoolean(false);
    mempool.setDijkstraTip(tipIsDijkstra::get);

    byte[] tx = listRedeemerPlutusTx(spend, collateral, 3_000_000L, pass, 1_000_000L, 1_000_000L);
    Mempool.Result admitted = mempool.admit(tx);
    assertInstanceOf(Mempool.Accepted.class, admitted, describe(admitted));
    byte[] id = Phase2AdmitFixture.txId(tx);
    assertTrue(mempool.hasTx(id), "precondition: the list-redeemer tx is held under PV 11");

    mempool.setRevalNoopDetector(true); // -Dcardano.bean.mempool.reval.noop
    tipIsDijkstra.set(true); // the followed chain tip crosses into Dijkstra — no setter call

    // A wholly foreign block: confirms nothing held and spends no input a held tx reads. Every
    // condition the R1 no-op fast path checks — other than the major drift — holds, so it would
    // otherwise short-circuit the whole reconciliation with no rebuild at all.
    byte[] foreignId = filled(32, 0x77);
    Transaction.Input foreignSpent = input(0x88, 0);
    mempool.pruneConfirmed(List.of(foreignId), List.of(foreignSpent), 1_000L);

    assertFalse(
        mempool.hasTx(id),
        "the R1 no-op fast path must still notice a drifted major and force the full rebuild that"
            + " re-decodes (and refuses) the held list-form-redeemer tx at PV 12 — a no-op verdict"
            + " must never certify a held set judged under a stale major");
  }

  private static String describe(Mempool.Result result) {
    return result instanceof Mempool.Rejected r ? r.reason() : result.toString();
  }

  /** As {@link Phase2AdmitFixture#plutusTx}, but the redeemers use the LEGACY LIST container. */
  private static byte[] listRedeemerPlutusTx(
      Transaction.Input in,
      Transaction.Input collateral,
      long coin,
      WitnessSet.PlutusScript script,
      long mem,
      long steps) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeEncoded(inputsCbor(in))
            .writeUInt(1)
            .writeEncoded(outputsCbor(coin))
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(13)
            .writeEncoded(inputsCbor(collateral))
            .toByteArray();
    byte[] redeemers =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] inputsCbor(Transaction.Input... inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] outputsCbor(long coin) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) 0x11);
    address[0] = (byte) 0x60;
    return new CborWriter()
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
