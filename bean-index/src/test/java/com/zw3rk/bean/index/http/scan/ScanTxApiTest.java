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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.TxMetadataProjection;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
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
                      com.zw3rk.bean.kalxas.model.MultiAsset.EMPTY,
                      Match.DatumRef.NONE,
                      null,
                      new IndexPoint(1, filled(32, 0x01))))
              : Optional.empty();

  private static String transaction(
      Transaction tx,
      WitnessSet witnesses,
      boolean valid,
      String blockHashHex,
      long blockHeight,
      long slot,
      int index,
      OptionalLong epoch,
      byte[] scriptDataHash,
      String metadataJson,
      Function<Transaction.Input, Optional<Match>> resolveInput) {
    return ScanTxApi.transaction(
        ScanTestProjection.of(tx, valid, witnesses, scriptDataHash),
        blockHashHex,
        blockHeight,
        slot,
        index,
        epoch,
        metadataJson,
        input -> resolveInput.apply(new Transaction.Input(input.txId(), input.index())));
  }

  private static String transaction(
      Transaction tx,
      WitnessSet witnesses,
      boolean valid,
      String blockHashHex,
      long blockHeight,
      long slot,
      int index,
      OptionalLong epoch,
      byte[] scriptDataHash,
      String metadataJson,
      Function<Transaction.Input, Optional<Match>> resolveInput,
      SlotClock slotClock) {
    return ScanTxApi.transaction(
        ScanTestProjection.of(tx, valid, witnesses, scriptDataHash),
        blockHashHex,
        blockHeight,
        slot,
        index,
        epoch,
        metadataJson,
        input -> resolveInput.apply(new Transaction.Input(input.txId(), input.index())),
        slotClock);
  }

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
        transaction(
            richTx(),
            witsWithRedeemer(),
            true,
            "cc".repeat(32),
            10,
            500,
            2,
            OptionalLong.of(4),
            null,
            null,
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
  void timestampFromUniformGenesisClock() {
    // The tx's block slot is 500 on a uniform-slot network (Preview: 1s slots from
    // 2022-10-25T00:00:00Z) ⇒ timestamp = systemStart + 500·1s = 2022-10-25T00:08:20Z.
    SlotClock uniform = new SlotClock(1_666_656_000_000L, 0L, 1_000L, 1_000L);
    String json =
        transaction(
            richTx(),
            witsWithRedeemer(),
            true,
            "cc".repeat(32),
            10,
            500,
            2,
            OptionalLong.of(4),
            null,
            null,
            resolver,
            uniform);
    assertTrue(json.contains("\"timestamp\":\"2022-10-25T00:08:20Z\""), json);
  }

  @Test
  void absentAndStubbedFieldsAreNull() {
    // A tx that declares no script-data hash and carries no metadata → both null (the "without"
    // case for task #65), plus the still-stubbed timestamp and the absent treasury/epoch.
    String json =
        transaction(
            richTx(),
            null,
            false,
            "cc".repeat(32),
            10,
            500,
            0,
            OptionalLong.empty(),
            null,
            null,
            resolver);
    assertTrue(json.contains("\"status\":false"), json); // phase-2-invalid
    assertTrue(json.contains("\"scriptDataHash\":null"), json);
    assertTrue(json.contains("\"treasuryAmount\":null"), json); // currentTreasuryValue == -1
    assertTrue(json.contains("\"timestamp\":null"), json);
    assertTrue(json.contains("\"metadata\":null"), json);
    assertTrue(json.contains("\"epoch\":null"), json);
    assertTrue(json.contains("\"redeemers\":[]"), json); // null witness set → no redeemers
    assertTrue(json.contains("\"coin\":6000000"), json);
    assertTrue(
        json.contains("\"quantity\":3"),
        "declared outputs and mint remain visible for an invalid transaction: " + json);
  }

  /**
   * scriptDataHash (task #65): re-parsed from the tx body CBOR (tx_body key 11) by {@link
   * ConwayTx#scriptDataHash}, then served as hex; a body without key 11 → null.
   */
  @Test
  void servesScriptDataHashReparsedFromBody() {
    byte[] hash = filled(32, 0x5D); // the script-integrity hash bytes
    byte[] bodyWithHash =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs (a set/list, contents irrelevant to the key-11 scan)
            .writeArrayHeader(0)
            .writeUInt(11) // script_data_hash
            .writeBytes(hash)
            .toByteArray();
    byte[] extracted = ConwayTx.scriptDataHash(bodyWithHash);

    String json =
        transaction(
            richTx(),
            null,
            true,
            "cc".repeat(32),
            10,
            500,
            0,
            OptionalLong.of(4),
            extracted,
            null,
            resolver);
    assertTrue(json.contains("\"scriptDataHash\":\"" + "5d".repeat(32) + "\""), json);

    // A body with no key 11 → ConwayTx.scriptDataHash returns null → served null.
    byte[] bodyNoHash =
        new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
    assertNull(ConwayTx.scriptDataHash(bodyNoHash));
    String jsonNone =
        transaction(
            richTx(),
            null,
            true,
            "cc".repeat(32),
            10,
            500,
            0,
            OptionalLong.of(4),
            ConwayTx.scriptDataHash(bodyNoHash),
            null,
            resolver);
    assertTrue(jsonNone.contains("\"scriptDataHash\":null"), jsonNone);
  }

  /**
   * metadata (task #65): a tx's auxiliary data folded into the {@link TxMetadataProjection} is
   * served per-tx as the cardanoscan no-schema JSON; a tx without aux data → null.
   */
  @Test
  void servesPerTxMetadataFromProjection() {
    Transaction tx = richTx();
    byte[] aux = auxData674("gm bean");
    TxMetadataProjection meta = new TxMetadataProjection();
    meta.apply(
        new IngestBlock(
            new IndexPoint(500, filled(32, 0x01)),
            10,
            List.of(blockTx(tx, aux), blockTx(txWithId(filled(32, 0x20)), null))));

    String metadataJson = meta.metadataJson(tx.txId()).orElse(null);
    assertNotNull(metadataJson, "the tx with aux data should be indexed");
    String json =
        transaction(
            tx,
            null,
            true,
            "cc".repeat(32),
            10,
            500,
            0,
            OptionalLong.of(4),
            null,
            metadataJson,
            resolver);
    assertTrue(json.contains("\"metadata\":{\"674\":{\"msg\":\"gm bean\"}}"), json);

    // The second tx carried no aux data → not indexed → served null.
    String noMeta = meta.metadataJson(filled(32, 0x20)).orElse(null);
    assertNull(noMeta);
    String jsonNone =
        transaction(
            txWithId(filled(32, 0x20)),
            null,
            true,
            "cc".repeat(32),
            10,
            500,
            1,
            OptionalLong.of(4),
            null,
            noMeta,
            resolver);
    assertTrue(jsonNone.contains("\"metadata\":null"), jsonNone);
  }

  // ---- synthetic-block helpers -----------------------------------------------------------------

  /**
   * A minimal Conway aux-data (Alonzo+ #6.259 envelope) carrying label 674 = {@code {msg: <s>}}.
   */
  private static byte[] auxData674(String msg) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0) // 0 => metadata map
        .writeMapHeader(1)
        .writeUInt(674) // the CIP-20 message label
        .writeMapHeader(1)
        .writeText("msg")
        .writeText(msg)
        .toByteArray();
  }

  private static WitnessSet emptyWits() {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  /** A synthetic in-block transaction with the given (possibly null) auxiliary data. */
  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, byte[] aux) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[] {(byte) 0xA0}, emptyWits(), new byte[] {(byte) 0xA0}, aux, true);
  }

  private Transaction txWithId(byte[] txId) {
    return new Transaction(
        txId,
        List.of(new Transaction.Input(inA, 0)),
        List.of(new Transaction.Output(baseAddress(0x06), Transaction.Value.ada(6_000_000L))),
        180_000L);
  }
}
