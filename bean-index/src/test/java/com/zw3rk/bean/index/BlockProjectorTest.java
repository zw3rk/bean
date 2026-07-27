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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** End-to-end mutation-parity tests over exact raw transaction components. */
final class BlockProjectorTest {

  private static final byte[] INPUT_A = filled(32, 0x11);
  private static final byte[] INPUT_B = filled(32, 0x22);
  private static final byte[] COLLATERAL = filled(32, 0x33);
  private static final byte[] ADDRESS = filled(29, 0x41);
  private static final byte[] COLLATERAL_ADDRESS = filled(29, 0x42);
  private static final byte[] STAKE_KEY = filled(28, 0x51);
  private static final byte[] POOL_ID = filled(28, 0x52);
  private static final byte[] POLICY = filled(28, 0x61);
  private static final byte[] ASSET_NAME = new byte[] {0x01, 0x02};
  private static final byte[] NATIVE_KEY = filled(28, 0x71);
  private static final byte[] NATIVE_SCRIPT =
      new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(NATIVE_KEY).toByteArray();
  private static final byte[] PLUTUS_V1 = new byte[] {0x01, 0x11};
  private static final byte[] PLUTUS_V2 = new byte[] {0x02, 0x22};
  private static final byte[] PLUTUS_V3 = new byte[] {0x03, 0x33};
  private static final byte[] INLINE_DATUM =
      new CborWriter().writeMapHeader(1).writeUInt(7).writeUInt(8).toByteArray();
  private static final byte[] DATUM_HASH = filled(32, 0x72);
  private static final byte[] WITNESS_DATUM =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(2).toByteArray();
  private static final byte[] SPEND_REDEEMER = new CborWriter().writeUInt(202).toByteArray();

  @Test
  void validTransactionPreservesMutationOrderingAndEveryProjectedEffect() {
    byte[] body = validBody();
    byte[] witnesses = richWitnesses();
    byte[] auxiliary =
        new CborWriter().writeMapHeader(1).writeUInt(7).writeText("exact").toByteArray();
    byte[] txId = Blake2b.hash256(body);
    IndexPoint point = point(100, 0xA1);

    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(point, 7, List.of(blockTransaction(body, witnesses, auxiliary, true))));

    assertEquals(17, mutations.size());
    IndexMutation.PutTx putTx = assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0));
    assertArrayEquals(txId, putTx.txId());
    IndexMutation.PutMetadata metadata =
        assertInstanceOf(IndexMutation.PutMetadata.class, mutations.get(1));
    assertEquals(HexFormat.of().formatHex(txId), metadata.entry().txId());
    assertArrayEquals(auxiliary, metadata.entry().bytes());

    assertDatum(mutations.get(2), WITNESS_DATUM);
    assertScript(mutations.get(3), ScriptEntry.PLUTUS_V1, PLUTUS_V1);
    assertScript(mutations.get(4), ScriptEntry.PLUTUS_V2, PLUTUS_V2);
    assertScript(mutations.get(5), ScriptEntry.PLUTUS_V3, PLUTUS_V3);
    assertScript(mutations.get(6), ScriptEntry.NATIVE, NATIVE_SCRIPT);

    IndexMutation.SpendOutput low =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(7));
    IndexMutation.SpendOutput high =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(8));
    assertEquals(new OutputRef(INPUT_A, 0), low.ref());
    assertEquals(0, low.inputIndex());
    assertNull(low.redeemer());
    assertEquals(new OutputRef(INPUT_B, 1), high.ref());
    assertEquals(1, high.inputIndex());
    assertArrayEquals(SPEND_REDEEMER, high.redeemer());

    assertDatum(mutations.get(9), INLINE_DATUM);
    assertScript(mutations.get(10), ScriptEntry.NATIVE, NATIVE_SCRIPT);
    IndexMutation.CreateOutput first =
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(11));
    assertEquals(new OutputRef(txId, 0), first.match().ref());
    assertEquals(Match.DatumRef.Kind.INLINE, first.match().datum().kind());
    assertArrayEquals(Blake2b.hash256(INLINE_DATUM), first.match().datum().hash());
    assertArrayEquals(scriptHash(0, NATIVE_SCRIPT), first.match().scriptHash());

    assertScript(mutations.get(12), ScriptEntry.PLUTUS_V3, PLUTUS_V3);
    IndexMutation.CreateOutput second =
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(13));
    assertEquals(new OutputRef(txId, 1), second.match().ref());
    assertEquals(Match.DatumRef.Kind.HASH, second.match().datum().kind());
    assertArrayEquals(DATUM_HASH, second.match().datum().hash());
    assertArrayEquals(scriptHash(3, PLUTUS_V3), second.match().scriptHash());

    IndexMutation.ApplyMint mint =
        assertInstanceOf(IndexMutation.ApplyMint.class, mutations.get(14));
    assertArrayEquals(POLICY, mint.asset().policyId());
    assertArrayEquals(ASSET_NAME, mint.asset().assetName());
    assertEquals(BigInteger.valueOf(5), mint.quantity());

    IndexMutation.PutAccountUpdate registration =
        assertInstanceOf(IndexMutation.PutAccountUpdate.class, mutations.get(15));
    IndexMutation.PutAccountUpdate delegation =
        assertInstanceOf(IndexMutation.PutAccountUpdate.class, mutations.get(16));
    assertEquals(0, registration.type());
    assertArrayEquals(STAKE_KEY, registration.stake().hash());
    assertEquals(2, delegation.type());
    assertArrayEquals(STAKE_KEY, delegation.stake().hash());
    assertArrayEquals(POOL_ID, delegation.target());
  }

  @Test
  void phaseTwoInvalidTransactionAppliesOnlyCollateralAndReturn() {
    byte[] body = invalidBody();
    byte[] txId = Blake2b.hash256(body);

    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(
                point(200, 0xB2), 2, List.of(blockTransaction(body, noWitnesses(), null, false))));

    assertEquals(3, mutations.size());
    assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0));
    IndexMutation.SpendOutput spend =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(1));
    assertEquals(new OutputRef(COLLATERAL, 3), spend.ref());
    assertNull(spend.redeemer(), "collateral spend has no redeemer");
    IndexMutation.CreateOutput create =
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(2));
    assertEquals(new OutputRef(txId, 1), create.match().ref());
    assertArrayEquals(COLLATERAL_ADDRESS, create.match().address());
  }

  @Test
  void decodedConwayRedeemerCborIsProjectedToSpends() {
    Properties properties = resourceProperties("/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
    ConwayTx.DecodedTransaction decoded =
        ConwayTx.decodeTransaction(HexFormat.of().parseHex(required(properties, "tx_cbor")));
    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(
                point(Long.parseLong(required(properties, "slot")), 0xC3),
                Long.parseLong(required(properties, "block_no")),
                List.of(
                    new BlockTransaction(
                        decoded.body(),
                        decoded.rawBody(),
                        decoded.witnessSet(),
                        decoded.rawWitnessSet(),
                        decoded.rawAuxiliaryData(),
                        decoded.valid()))));

    List<IndexMutation.SpendOutput> spends =
        mutations.stream()
            .filter(IndexMutation.SpendOutput.class::isInstance)
            .map(IndexMutation.SpendOutput.class::cast)
            .toList();

    assertEquals(Integer.parseInt(required(properties, "expected_input_count")), spends.size());
    IndexMutation.SpendOutput oldPoolSpend =
        spendByRef(spends, required(properties, "old_pool_ref"));
    assertNotNull(oldPoolSpend.redeemer(), "old pool spend carries redeemer plutus data");
    assertTrue(oldPoolSpend.redeemer().length > 0, "old pool redeemer is not empty");
    assertEquals(2, spends.stream().filter(spend -> spend.redeemer() != null).count());
  }

  @Test
  void byronProductionShapeUsesDecodedTransactionWhenRawBodyIsUnavailable() {
    byte[] txId = filled(32, 0x81);
    Transaction transaction =
        new Transaction(
            txId,
            List.of(),
            List.of(new Transaction.Output(ADDRESS, Transaction.Value.ada(1_500_000))),
            0);
    BlockTransaction byron =
        new BlockTransaction(
            transaction, new byte[0], new WitnessSet(List.of()), noWitnesses(), null, true);

    List<IndexMutation> mutations =
        BlockProjector.project(new IngestBlock(point(300, 0xC3), 3, List.of(byron)));

    assertEquals(2, mutations.size());
    assertArrayEquals(txId, assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0)).txId());
    IndexMutation.CreateOutput create =
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(1));
    assertEquals(new OutputRef(txId, 0), create.match().ref());
    assertArrayEquals(ADDRESS, create.match().address());
  }

  @Test
  void preConwayDecodedTransactionIsNotRedecodedUnderConwayRules() {
    byte[] body = preConwayBody();
    Transaction transaction = ConwayTx.decodeBody(body, true);
    BlockTransaction preConway =
        new BlockTransaction(
            transaction, body, new WitnessSet(List.of()), noWitnesses(), null, true);

    List<IndexMutation> mutations =
        BlockProjector.project(new IngestBlock(point(400, 0xD4), 4, List.of(preConway)));

    assertEquals(1, mutations.size());
    assertArrayEquals(
        transaction.txId(), assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0)).txId());
  }

  @Test
  void repositorySyntheticBlockTransactionPreservesSuppliedIdentityAndEffects() {
    byte[] address = Fixtures.baseAddress(0x01, 0x02);
    Transaction transaction =
        Fixtures.tx(
            0x91, List.of(Fixtures.input(0x92, 3)), List.of(Fixtures.adaOut(address, 2_000_000)));

    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(point(500, 0xE5), 5, List.of(Fixtures.btx(transaction))));

    assertEquals(3, mutations.size());
    assertArrayEquals(
        transaction.txId(), assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0)).txId());
    assertEquals(
        new OutputRef(Fixtures.txId(0x92), 3),
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(1)).ref());
    assertEquals(
        new OutputRef(transaction.txId(), 0),
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(2)).match().ref());
  }

  private static byte[] validBody() {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(INPUT_B)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_A)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(output(ADDRESS, 4_000_000, INLINE_DATUM, null, 0, NATIVE_SCRIPT))
        .writeEncoded(output(ADDRESS, 3_000_000, null, DATUM_HASH, 3, PLUTUS_V3))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeEncoded(credential(false, STAKE_KEY))
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeEncoded(credential(false, STAKE_KEY))
        .writeBytes(POOL_ID)
        .writeUInt(9)
        .writeMapHeader(1)
        .writeBytes(POLICY)
        .writeMapHeader(1)
        .writeBytes(ASSET_NAME)
        .writeInteger(BigInteger.valueOf(5))
        .toByteArray();
  }

  private static byte[] invalidBody() {
    return new CborWriter()
        .writeMapHeader(6)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_A)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output(ADDRESS, 4_000_000, null, null, -1, null))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL)
        .writeUInt(3)
        .writeUInt(16)
        .writeEncoded(output(COLLATERAL_ADDRESS, 2_000_000, null, null, -1, null))
        .writeUInt(17)
        .writeUInt(2_000_000)
        .toByteArray();
  }

  private static byte[] preConwayBody() {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(5)
        .writeBytes(filled(28, 0x31))
        .writeBytes(filled(28, 0x32))
        .writeBytes(filled(32, 0x33))
        .toByteArray();
  }

  private static byte[] richWitnesses() {
    return new CborWriter()
        .writeMapHeader(6)
        .writeUInt(1)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(NATIVE_SCRIPT)
        .writeUInt(3)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(PLUTUS_V1)
        .writeUInt(4)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(WITNESS_DATUM)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(SPEND_REDEEMER)
        .writeArrayHeader(2)
        .writeUInt(21)
        .writeUInt(22)
        .writeUInt(6)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(PLUTUS_V2)
        .writeUInt(7)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(PLUTUS_V3)
        .toByteArray();
  }

  private static byte[] output(
      byte[] address,
      long lovelace,
      byte[] inlineDatum,
      byte[] datumHash,
      int scriptType,
      byte[] script) {
    int entries = 2 + (inlineDatum == null && datumHash == null ? 0 : 1) + (scriptType < 0 ? 0 : 1);
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(entries)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(lovelace);
    if (inlineDatum != null) {
      writer.writeUInt(2).writeArrayHeader(2).writeUInt(1).writeTag(24).writeBytes(inlineDatum);
    } else if (datumHash != null) {
      writer.writeUInt(2).writeArrayHeader(2).writeUInt(0).writeBytes(datumHash);
    }
    if (scriptType >= 0) {
      CborWriter encoded = new CborWriter().writeArrayHeader(2).writeUInt(scriptType);
      if (scriptType == 0) {
        encoded.writeEncoded(script);
      } else {
        encoded.writeBytes(script);
      }
      writer.writeUInt(3).writeTag(24).writeBytes(encoded.toByteArray());
    }
    return writer.toByteArray();
  }

  private static byte[] credential(boolean script, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(script ? 1 : 0)
        .writeBytes(hash)
        .toByteArray();
  }

  private static byte[] noWitnesses() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static BlockTransaction blockTransaction(
      byte[] body, byte[] witnesses, byte[] auxiliary, boolean valid) {
    ConwayTx.DecodedTransaction decoded =
        ConwayTx.decodeTransaction(standalone(body, witnesses, valid, auxiliary));
    return new BlockTransaction(
        decoded.body(),
        decoded.rawBody(),
        decoded.witnessSet(),
        decoded.rawWitnessSet(),
        decoded.rawAuxiliaryData(),
        decoded.valid());
  }

  private static byte[] standalone(byte[] body, byte[] witnesses, boolean valid, byte[] auxiliary) {
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(valid);
    if (auxiliary == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliary);
    }
    return writer.toByteArray();
  }

  private static void assertDatum(IndexMutation mutation, byte[] cbor) {
    IndexMutation.PutDatum datum = assertInstanceOf(IndexMutation.PutDatum.class, mutation);
    assertArrayEquals(Blake2b.hash256(cbor), datum.hash());
    assertArrayEquals(cbor, datum.datum());
  }

  private static void assertScript(IndexMutation mutation, String language, byte[] cbor) {
    IndexMutation.PutScript script = assertInstanceOf(IndexMutation.PutScript.class, mutation);
    assertEquals(language, script.entry().language());
    assertArrayEquals(cbor, script.entry().bytes());
  }

  private static byte[] scriptHash(int tag, byte[] cbor) {
    byte[] tagged = new byte[cbor.length + 1];
    tagged[0] = (byte) tag;
    System.arraycopy(cbor, 0, tagged, 1, cbor.length);
    return Blake2b.hash224(tagged);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static IndexPoint point(long slot, int hashMarker) {
    return new IndexPoint(slot, filled(32, hashMarker));
  }

  private static IndexMutation.SpendOutput spendByRef(
      List<IndexMutation.SpendOutput> spends, String ref) {
    OutputRef expected = outputRef(ref);
    return spends.stream()
        .filter(spend -> spend.ref().equals(expected))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing spend " + ref));
  }

  private static OutputRef outputRef(String ref) {
    String[] parts = ref.split("#", -1);
    if (parts.length != 2) {
      throw new IllegalArgumentException("bad ref " + ref);
    }
    return new OutputRef(HexFormat.of().parseHex(parts[0]), Long.parseLong(parts[1]));
  }

  private static Properties resourceProperties(String resource) {
    Properties properties = new Properties();
    try (InputStream input = BlockProjectorTest.class.getResourceAsStream(resource)) {
      if (input == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      properties.load(input);
    } catch (IOException failure) {
      throw new IllegalStateException("failed to read " + resource, failure);
    }
    return properties;
  }

  private static String required(Properties properties, String key) {
    String value = properties.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }
}
