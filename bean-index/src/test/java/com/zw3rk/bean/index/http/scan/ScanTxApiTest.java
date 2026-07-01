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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * ScanTxApi reshaper: cardanoscan tx JSON with UTxO-resolved inputs, redeemers, and the null stubs.
 */
final class ScanTxApiTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] baseAddress(int fill) {
    byte[] a = new byte[57];
    a[0] = 0x00; // base address, testnet
    Arrays.fill(a, 1, a.length, (byte) fill);
    return a;
  }

  private static byte[] rewardAccount(int fill) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // stake key reward address, testnet
    Arrays.fill(a, 1, a.length, (byte) fill);
    return a;
  }

  private final byte[] inA = filled(32, 0xA1);
  private final byte[] inB = filled(32, 0xB2);
  private final byte[] resolvedAddr = baseAddress(0x05);

  /** Resolve input A to a 7 ADA source UTxO; input B is unknown (not indexed). */
  private final Function<Transaction.Input, Optional<Match>> resolver =
      in ->
          Arrays.equals(in.txId(), inA)
              ? Optional.of(
                  Match.created(
                      new OutputRef(inA, 0),
                      0,
                      resolvedAddr,
                      7_000_000L,
                      MultiAsset.EMPTY,
                      Match.DatumRef.NONE,
                      null,
                      new IndexPoint(1, filled(32, 0x01))))
              : Optional.empty();

  private Transaction richTx() {
    MultiAsset mint =
        new MultiAsset(
            Map.of(new AssetId(filled(28, 0x0A), new byte[] {9, 9}), BigInteger.valueOf(3)));
    return new Transaction(
        filled(32, 0x10), // txId
        List.of(new Transaction.Input(inA, 0), new Transaction.Input(inB, 1)),
        List.of(new Transaction.Output(baseAddress(0x06), Transaction.Value.ada(6_000_000L))),
        180_000L, // fee
        1_000_000L, // withdrawals (sum)
        0L, // donation
        Certificates.NONE,
        new Transaction.Collateral(
            List.of(new Transaction.Input(filled(32, 0xC3), 2)), null, 2_000_000L),
        List.of(filled(28, 0x77)), // requiredSigners
        new Transaction.ValidityInterval(OptionalLong.of(50), OptionalLong.of(1000)),
        mint,
        List.of(), // referenceInputs
        0, // networkId
        -1L, // currentTreasuryValue absent → treasuryAmount null
        List.of(), // requiredKeyWitnesses
        List.of(new Transaction.Withdrawal(rewardAccount(0x09), 1_000_000L)));
  }

  private WitnessSet witsWithRedeemer() {
    WitnessSet.Redeemer r =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {1}, new byte[] {2}, 1000L, 500_000L);
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(r));
  }

  @Test
  void resolvesInputsAndRendersCardanoscanShape() {
    String json =
        ScanTxApi.transaction(
            richTx(),
            witsWithRedeemer(),
            true,
            "cc".repeat(32),
            10,
            500,
            2,
            OptionalLong.of(4),
            resolver);

    assertTrue(json.contains("\"hash\":\"" + "10".repeat(32) + "\""), json);
    assertTrue(json.contains("\"height\":10"), json);
    assertTrue(json.contains("\"slot\":500"), json);
    assertTrue(json.contains("\"index\":2"), json);
    assertTrue(json.contains("\"epoch\":4"), json);
    assertTrue(json.contains("\"status\":true"), json);
    assertTrue(json.contains("\"fees\":180000"), json);
    assertTrue(json.contains("\"ttl\":1000"), json);
    assertTrue(json.contains("\"invalidBefore\":50"), json);
    assertTrue(json.contains("\"totalCollateral\":2000000"), json);
    assertTrue(json.contains("\"donation\":0"), json);
    assertTrue(json.contains("\"networkId\":0"), json);

    // Input A is resolved from the UTxO index (address + value); input B is not indexed → null.
    assertTrue(json.contains(CardanoAddress.toBech32(resolvedAddr)), json);
    assertTrue(json.contains("\"coin\":7000000"), json);
    assertTrue(
        json.contains(
            "\"txId\":\"" + "b2".repeat(32) + "\",\"index\":1,\"address\":null,\"value\":null"),
        json);

    // Output, mint, withdrawal, redeemer, required signer.
    assertTrue(json.contains("\"coin\":6000000"), json);
    assertTrue(json.contains("\"quantity\":3"), json); // minted asset
    assertTrue(json.contains("\"amount\":1000000"), json); // withdrawal
    assertTrue(
        json.contains("\"purpose\":\"spend\",\"index\":0,\"mem\":1000,\"cpu\":500000"), json);
    assertTrue(json.contains("\"" + "77".repeat(28) + "\""), json); // required signer
    assertTrue(json.contains("\"certificates\":{\"count\":0"), json);
  }

  @Test
  void stubbedFieldsAreNull() {
    String json =
        ScanTxApi.transaction(
            richTx(), null, false, "cc".repeat(32), 10, 500, 0, OptionalLong.empty(), resolver);
    assertTrue(json.contains("\"status\":false"), json); // phase-2-invalid
    assertTrue(json.contains("\"scriptDataHash\":null"), json);
    assertTrue(json.contains("\"treasuryAmount\":null"), json); // currentTreasuryValue == -1
    assertTrue(json.contains("\"timestamp\":null"), json);
    assertTrue(json.contains("\"metadata\":null"), json);
    assertTrue(json.contains("\"epoch\":null"), json);
    assertTrue(json.contains("\"redeemers\":[]"), json); // null witness set → no redeemers
  }
}
