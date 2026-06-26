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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

final class BlockProjectorTest {

  @Test
  void emitsOrderedMutationsForValidTransaction() {
    byte[] addr = Fixtures.baseAddress(0x01, 0x02);
    byte[] inline = {(byte) 0xd8, 0x79, (byte) 0x80};
    var asset = Fixtures.asset(0xAA, "TOK");
    Transaction tx =
        Fixtures.txMint(
            0x10,
            List.of(Fixtures.input(0x01, 0)),
            List.of(
                Fixtures.datumOut(
                    addr, 1_000_000L, new Transaction.Output.OutputDatum(null, inline))),
            Fixtures.oneAsset(asset, 5));
    IngestBlock block =
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            7,
            List.of(Fixtures.btx(tx, Fixtures.emptyWits(), new byte[] {0x01}, true)));

    List<IndexMutation> mutations = BlockProjector.project(block);

    assertEquals(6, mutations.size());
    assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0));
    assertInstanceOf(IndexMutation.PutMetadata.class, mutations.get(1));
    IndexMutation.SpendOutput spend =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(2));
    assertEquals(new OutputRef(Fixtures.txId(0x01), 0), spend.ref());
    IndexMutation.PutDatum datum =
        assertInstanceOf(IndexMutation.PutDatum.class, mutations.get(3));
    assertArrayEquals(Blake2b.hash256(inline), datum.hash());
    assertArrayEquals(inline, datum.datum());
    IndexMutation.CreateOutput create =
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(4));
    assertEquals(new OutputRef(Fixtures.txId(0x10), 0), create.match().ref());
    assertEquals(Match.DatumRef.Kind.INLINE, create.match().datum().kind());
    IndexMutation.ApplyMint mint =
        assertInstanceOf(IndexMutation.ApplyMint.class, mutations.get(5));
    assertEquals(asset, mint.asset());
    assertEquals(5, mint.quantity().longValueExact());
  }

  @Test
  void phase2FailedTransactionOnlySpendsCollateralAndCreatesCollateralReturn() {
    byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
    byte[] addrC = Fixtures.baseAddress(0x05, 0x06);
    Transaction.Collateral collateral =
        new Transaction.Collateral(
            List.of(Fixtures.input(0x10, 1)), Fixtures.adaOut(addrC, 3_000_000L), 2_000_000L);
    Transaction failed =
        Fixtures.txWithCollateral(0x20, List.of(Fixtures.adaOut(addrB, 9_000_000L)), collateral);

    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(
                Fixtures.point(200, 0xB2),
                2,
                List.of(Fixtures.btx(failed, Fixtures.emptyWits(), null, false))));

    assertEquals(3, mutations.size());
    assertInstanceOf(IndexMutation.PutTx.class, mutations.get(0));
    IndexMutation.SpendOutput spend =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(1));
    assertEquals(new OutputRef(Fixtures.txId(0x10), 1), spend.ref());
    assertNull(spend.redeemer(), "collateral spend has no redeemer");
    IndexMutation.CreateOutput create =
        assertInstanceOf(IndexMutation.CreateOutput.class, mutations.get(2));
    assertEquals(new OutputRef(Fixtures.txId(0x20), 1), create.match().ref());
    assertArrayEquals(addrC, create.match().address());
  }

  @Test
  void redeemerAttributionFollowsSortedInputOrder() {
    byte[] datum = {0x01};
    byte[] redeemer = {0x02};
    WitnessSet wits =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new Redeemer(Redeemer.Tag.SPEND, 1, datum, redeemer, 0L, 0L)));
    Transaction spend =
        Fixtures.tx(
            0x20,
            List.of(Fixtures.input(0x02, 0), Fixtures.input(0x01, 0)),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x01, 0x02), 1_900_000L)));

    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(
                Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btx(spend, wits, null, true))));

    IndexMutation.SpendOutput low =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(1));
    IndexMutation.SpendOutput high =
        assertInstanceOf(IndexMutation.SpendOutput.class, mutations.get(2));
    assertEquals(new OutputRef(Fixtures.txId(0x01), 0), low.ref());
    assertEquals(0, low.inputIndex());
    assertNull(low.redeemer(), "no redeemer at sorted index 0");
    assertEquals(new OutputRef(Fixtures.txId(0x02), 0), high.ref());
    assertEquals(1, high.inputIndex());
    assertArrayEquals(redeemer, high.redeemer());
  }

  @Test
  void decodedConwayRedeemerCborIsProjectedToSpends() {
    Properties p = resourceProperties("/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
    ConwayTx.DecodedTransaction decoded =
        ConwayTx.decodeTransaction(HexFormat.of().parseHex(required(p, "tx_cbor")));
    List<IndexMutation> mutations =
        BlockProjector.project(
            new IngestBlock(
                Fixtures.point(Long.parseLong(required(p, "slot")), 0xC3),
                Long.parseLong(required(p, "block_no")),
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

    assertEquals(Integer.parseInt(required(p, "expected_input_count")), spends.size());
    IndexMutation.SpendOutput oldPoolSpend = spendByRef(spends, required(p, "old_pool_ref"));
    assertNotNull(oldPoolSpend.redeemer(), "old pool spend carries redeemer plutus data");
    assertTrue(oldPoolSpend.redeemer().length > 0, "old pool redeemer is not an empty datum");
    long spendsWithRedeemers = spends.stream().filter(s -> s.redeemer() != null).count();
    assertEquals(2, spendsWithRedeemers);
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
    Properties p = new Properties();
    try (InputStream in = BlockProjectorTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }
}
