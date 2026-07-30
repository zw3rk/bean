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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Full-output provider UTxO seed tests with synthetic, hand-computable state. */
final class IncrementalStakeRebuildTest {

  private record Synthetic(InMemoryIndex index, IndexPoint tip, byte[] enterprise) {}

  @Test
  void streamsEveryUnspentOutputIncludingEnterpriseAddressesAndAssets() {
    Synthetic synthetic = syntheticIndex();
    List<LedgerAccountingProvider.UtxoSeed> seeds =
        IncrementalStakeRebuild.withUtxoSeeds(
            synthetic.index(), synthetic.tip(), values -> copy(values));

    assertEquals(3, seeds.size(), "one spent output is filtered, all three live outputs remain");
    assertTrue(
        seeds.stream()
            .anyMatch(seed -> Arrays.equals(synthetic.enterprise(), seed.output().address())),
        "enterprise outputs have no stake credential but are still part of the provider UTxO");

    LedgerAccountingProvider.UtxoSeed rich =
        seeds.stream()
            .filter(seed -> seed.output().value().assets().size() == 2)
            .findFirst()
            .orElseThrow();
    assertEquals(300L, rich.output().value().lovelace());
    assertArrayEquals(Fixtures.hash28(0x10), rich.output().value().assets().get(0).policyId());
    assertArrayEquals(Fixtures.hash28(0x20), rich.output().value().assets().get(1).policyId());
    assertEquals(BigInteger.valueOf(7), rich.output().value().assets().get(0).quantity());
    assertEquals(BigInteger.valueOf(9), rich.output().value().assets().get(1).quantity());
  }

  @Test
  void orderingIsDeterministicByAddressThenOutputRefAndAssetId() {
    Synthetic synthetic = syntheticIndex();
    List<LedgerAccountingProvider.UtxoSeed> first =
        IncrementalStakeRebuild.withUtxoSeeds(
            synthetic.index(), synthetic.tip(), IncrementalStakeRebuildTest::copy);
    List<LedgerAccountingProvider.UtxoSeed> second =
        IncrementalStakeRebuild.withUtxoSeeds(
            synthetic.index(), synthetic.tip(), IncrementalStakeRebuildTest::copy);

    assertEquals(
        first.stream().map(IncrementalStakeRebuildTest::signature).toList(),
        second.stream().map(IncrementalStakeRebuildTest::signature).toList());
    for (int index = 1; index < first.size(); index++) {
      LedgerAccountingProvider.UtxoSeed previous = first.get(index - 1);
      LedgerAccountingProvider.UtxoSeed current = first.get(index);
      int addressOrder =
          Arrays.compareUnsigned(previous.output().address(), current.output().address());
      if (addressOrder == 0) {
        int transactionOrder =
            Arrays.compareUnsigned(
                previous.input().transactionId(), current.input().transactionId());
        assertTrue(
            transactionOrder < 0
                || (transactionOrder == 0 && previous.input().index() < current.input().index()));
      } else {
        assertTrue(addressOrder < 0);
      }
    }
  }

  @Test
  void exactTipIsCheckedAndTheLazyIterableCannotEscapeTheReadScope() {
    Synthetic synthetic = syntheticIndex();
    assertThrows(
        IllegalStateException.class,
        () ->
            IncrementalStakeRebuild.withUtxoSeeds(
                synthetic.index(), Fixtures.point(99, 0x99), IncrementalStakeRebuildTest::copy));

    AtomicReference<Iterable<LedgerAccountingProvider.UtxoSeed>> escaped = new AtomicReference<>();
    IncrementalStakeRebuild.withUtxoSeeds(
        synthetic.index(),
        synthetic.tip(),
        values -> {
          escaped.set(values);
          return null;
        });
    assertThrows(IllegalStateException.class, () -> escaped.get().iterator());
  }

  private static Synthetic syntheticIndex() {
    InMemoryIndex index = new InMemoryIndex();
    byte[] baseA = Fixtures.baseAddress(0x01, 0x11);
    byte[] baseB = Fixtures.baseAddress(0x02, 0x22);
    byte[] enterprise = enterpriseAddress(0x03);
    byte[] enterpriseRich = enterpriseAddress(0x04);

    Transaction a = Fixtures.tx(0xA0, List.of(), List.of(Fixtures.adaOut(baseA, 100L)));
    Transaction b = Fixtures.tx(0xB0, List.of(), List.of(Fixtures.adaOut(baseB, 200L)));
    Transaction c = Fixtures.tx(0xC0, List.of(), List.of(Fixtures.adaOut(enterprise, 50L)));
    index.apply(
        new IngestBlock(
            Fixtures.point(1, 0xF1),
            1,
            List.of(Fixtures.btx(a), Fixtures.btx(b), Fixtures.btx(c))));

    MultiAsset assets =
        new MultiAsset(
            Map.of(
                Fixtures.asset(0x20, "z"), BigInteger.valueOf(9),
                Fixtures.asset(0x10, "a"), BigInteger.valueOf(7)));
    Transaction d =
        Fixtures.tx(
            0xD0,
            List.of(new Transaction.Input(b.txId(), 0)),
            List.of(Fixtures.assetOut(enterpriseRich, 300L, assets)));
    IndexPoint tip = Fixtures.point(2, 0xF2);
    index.apply(new IngestBlock(tip, 2, List.of(Fixtures.btx(d))));
    return new Synthetic(index, tip, enterprise);
  }

  private static byte[] enterpriseAddress(int paymentFill) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Fixtures.hash28(paymentFill), 0, address, 1, 28);
    return address;
  }

  private static List<LedgerAccountingProvider.UtxoSeed> copy(
      Iterable<LedgerAccountingProvider.UtxoSeed> values) {
    List<LedgerAccountingProvider.UtxoSeed> result = new ArrayList<>();
    values.forEach(result::add);
    return List.copyOf(result);
  }

  private static String signature(LedgerAccountingProvider.UtxoSeed seed) {
    HexFormat hex = HexFormat.of();
    return hex.formatHex(seed.output().address())
        + ":"
        + hex.formatHex(seed.input().transactionId())
        + "#"
        + seed.input().index()
        + ":"
        + seed.output().value().lovelace()
        + ":"
        + seed.output().value().assets().stream()
            .map(
                asset ->
                    hex.formatHex(asset.policyId())
                        + "."
                        + hex.formatHex(asset.assetName())
                        + "="
                        + asset.quantity())
            .toList();
  }
}
