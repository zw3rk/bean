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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-RDMNEG}: {@code ConwayTx} decodes a redeemer's {@code Word32} index
 * into a signed {@code int}, so wire indices in {@code [2^31, 2^32 - 1]} are negative as signed
 * {@code int} ({@code 0x8000_0000 == Integer.MIN_VALUE}, {@code 0xFFFF_FFFF == -1}).
 *
 * <ol>
 *   <li>{@link ScriptContextBuilder} must sort redeemers by unsigned {@code Word32} index ({@link
 *       Integer#compareUnsigned}) so index {@code 0} precedes {@code 0x8000_0000} and {@code
 *       0xFFFF_FFFF}, and format unsigned indices via {@link Integer#toUnsignedLong}.
 *   <li>{@link V4TxInfoBuilder.Redeemer#of(WitnessSet.Redeemer)} must convert {@code
 *       redeemer.index()} via {@link Integer#toUnsignedLong} and {@link
 *       V4TxInfoBuilder.Pointer#compareTo} must compare indices unsigned so {@code 0} precedes
 *       {@code 2^31} and {@code 2^32 - 1}.
 * </ol>
 */
final class Regression_z_rdmneg_unsigned_redeemer_index {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void scriptContextBuilderOrdersUnsignedWord32RedeemerIndexAfterZero() {
    Transaction.Input in = new Transaction.Input(filled(32, 0xAA), 0);
    // Certificate 0 is a Conway-only RegDRep cert, which fails V2 translation with
    // CERTIFICATE_NOT_SUPPORTED.
    Cert conwayOnlyCert = new Cert.RegDRep(Credential.scriptHash(filled(28, 0x11)), 500);
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            List.of(in),
            List.of(new Transaction.Output(outAddr, Transaction.Value.ada(500))),
            100,
            0,
            0,
            new Certificates(0, 0, false, 0, 0, List.of(conwayOnlyCert)),
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY);
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(in, new UtxoEntry(1_000, Credential.scriptHash(filled(28, 0x22)), MultiAsset.EMPTY));

    WitnessSet.Redeemer spend0 =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1000, 1000);
    // Cert redeemer at 0x8000_0000 (2^31, Integer.MIN_VALUE) and Cert redeemer at 0.
    // Under unsigned Word32 ordering, (CERT, 0) MUST sort before (CERT, 2^31), so translating
    // txInfoRedeemers in V2 must hit (CERT, 0) -> CERTIFICATE_NOT_SUPPORTED first, NOT
    // (CERT, 2^31) -> REDEEMER_POINTER_POINTS_TO_NOTHING.
    WitnessSet.Redeemer certHigh =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.CERT,
            Integer.MIN_VALUE,
            new byte[0],
            new byte[] {0x00},
            1000,
            1000);
    WitnessSet.Redeemer certZero =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.CERT, 0, new byte[0], new byte[] {0x00}, 1000, 1000);

    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(spend0, certHigh, certZero));

    List<WitnessSet.Redeemer> sorted = ScriptContextBuilder.sortedRedeemers(ws);
    assertEquals(
        List.of(0L, 0L, 0x8000_0000L),
        sorted.stream().map(r -> Integer.toUnsignedLong(r.index())).toList(),
        "sortedRedeemers must order (SPEND, 0), (CERT, 0), (CERT, 0x8000_0000)");

    ScriptContextBuilder.ContextError err =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () ->
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V2, spend0, tx, ws, utxo, null, 10));
    assertEquals(
        ScriptContextBuilder.ContextError.Reason.CERTIFICATE_NOT_SUPPORTED,
        err.reason(),
        "(CERT, 0) must sort before (CERT, 0x8000_0000) in unsigned Word32 RdmrPtr order, got: "
            + err.getMessage());

    // Also verify guardingInLegacyContext formats unsigned Word32 index (0xFFFF_FFFF -> 4294967295)
    WitnessSet.Redeemer guardMax =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.GUARD, -1, new byte[0], new byte[] {0x00}, 1000, 1000);
    WitnessSet wsGuard =
        new WitnessSet(
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(guardMax));
    ScriptContextBuilder.ContextError guardErr =
        assertThrows(
            ScriptContextBuilder.ContextError.class,
            () ->
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V3, guardMax, tx, wsGuard, utxo, null, 10));
    assertTrue(
        guardErr.getMessage().contains("4294967295"),
        "guarding redeemer index 0xFFFF_FFFF must format as unsigned 4294967295, got: "
            + guardErr.getMessage());
  }

  @Test
  void v4TxInfoBuilderConvertsAndOrdersUnsignedWord32RedeemerIndex() {
    WitnessSet.Redeemer wireMinNeg =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND,
            Integer.MIN_VALUE, // 0x8000_0000 = 2147483648
            new byte[0],
            new byte[] {0x01},
            1000,
            1000);
    WitnessSet.Redeemer wireMaxWord32 =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND,
            -1, // 0xFFFF_FFFF = 4294967295
            new byte[0],
            new byte[] {0x02},
            1000,
            1000);
    WitnessSet.Redeemer wireZero =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1000, 1000);

    V4TxInfoBuilder.Redeemer rMinNeg = V4TxInfoBuilder.Redeemer.of(wireMinNeg);
    V4TxInfoBuilder.Redeemer rMax = V4TxInfoBuilder.Redeemer.of(wireMaxWord32);
    V4TxInfoBuilder.Redeemer rZero = V4TxInfoBuilder.Redeemer.of(wireZero);

    assertEquals(
        0x8000_0000L,
        rMinNeg.pointer().index(),
        "Redeemer.of must widen 0x8000_0000 via Integer.toUnsignedLong");
    assertEquals(
        0xFFFF_FFFFL,
        rMax.pointer().index(),
        "Redeemer.of must widen 0xFFFF_FFFF via Integer.toUnsignedLong");

    List<V4TxInfoBuilder.Redeemer> list = new ArrayList<>(List.of(rMax, rMinNeg, rZero));
    list.sort(Comparator.comparing(V4TxInfoBuilder.Redeemer::pointer));
    assertEquals(
        List.of(0L, 0x8000_0000L, 0xFFFF_FFFFL),
        list.stream().map(r -> r.pointer().index()).toList(),
        "Pointer.compareTo must order 0 < 0x8000_0000 < 0xFFFF_FFFF");
  }
}
