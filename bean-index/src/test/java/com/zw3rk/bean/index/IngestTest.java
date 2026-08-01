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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Block-fold ingest into the multi-key index (ADR-0011 Tier 1; rules 4/8). */
final class IngestTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final byte[] addrC = Fixtures.baseAddress(0x05, 0x06);

  @Test
  void createsOutputsKeyedManyWays() {
    InMemoryIndex idx = new InMemoryIndex();
    Transaction tx = Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)));
    idx.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx))));

    assertEquals(Fixtures.point(100, 0xA1), idx.tip().orElseThrow());
    assertEquals(1, idx.matchCount());

    OutputRef ref = new OutputRef(Fixtures.txId(0x10), 0);
    Match m = idx.getMatch(ref).orElseThrow();
    assertTrue(m.isUnspent());
    assertEquals(1_000_000L, m.coin());
    assertArrayEquals(addrA, m.address());

    assertEquals(1, idx.matchesByAddress(addrA).size());
    assertEquals(
        1,
        idx.matchesByPaymentCredential(
                com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter.paymentCredentialOf(addrA))
            .size());
    assertEquals(1, idx.tx(Fixtures.txId(0x10)).orElseThrow().blockNo());
  }

  @Test
  void spendCompletesLifecycleAndMintTracksSupply() {
    InMemoryIndex idx = new InMemoryIndex();
    OutputRef refA = new OutputRef(Fixtures.txId(0x10), 0);
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));

    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    MultiAsset mint = Fixtures.oneAsset(bean, 5);
    Transaction spendTx =
        Fixtures.txMint(
            0x20,
            List.of(Fixtures.input(0x10, 0)),
            List.of(Fixtures.assetOut(addrB, 2_000_000L, mint)),
            mint);
    idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btx(spendTx))));

    Match spent = idx.getMatch(refA).orElseThrow();
    assertFalse(spent.isUnspent(), "input now spent");
    Match.Spend s = spent.spent().orElseThrow();
    assertEquals(Fixtures.point(200, 0xB2), s.point());
    assertArrayEquals(Fixtures.txId(0x20), s.spendingTxId());
    assertEquals(0, s.inputIndex());

    assertEquals(BigInteger.valueOf(5), idx.assetSupply(KalxasFixtures.asset(bean)));
    assertEquals(200L, idx.assetFirstMintSlot(KalxasFixtures.asset(bean)).orElseThrow());
    OutputRef refB = new OutputRef(Fixtures.txId(0x20), 0);
    assertTrue(
        idx.matchesByAsset(KalxasFixtures.asset(bean)).stream()
            .anyMatch(m -> m.ref().equals(refB)));
    assertTrue(idx.matchesByPolicy(bean.policyId()).stream().anyMatch(m -> m.ref().equals(refB)));
    assertEquals(1, idx.matchesByAddress(addrA).size(), "spent match kept for history");
    assertEquals(2, idx.matchCount());
  }

  @Test
  void indexesDatumsScriptsAndMetadata() {
    InMemoryIndex idx = new InMemoryIndex();
    byte[] inline = {(byte) 0xd8, 0x79, (byte) 0x80}; // a plutus-data CBOR blob
    byte[] witnessDatum = {0x01};
    WitnessSet.PlutusScript script = Fixtures.plutusScript(Language.V2, 0x42);
    WitnessSet wits =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(witnessDatum),
            List.of());
    byte[] aux = {(byte) 0xa1, 0x00, 0x01};

    Transaction tx =
        Fixtures.tx(
            0x30,
            List.of(),
            List.of(
                Fixtures.datumOut(
                    addrA, 1_000_000L, new Transaction.Output.OutputDatum(null, inline))));
    idx.apply(
        new IngestBlock(Fixtures.point(300, 0xC3), 3, List.of(Fixtures.btx(tx, wits, aux, true))));

    assertArrayEquals(witnessDatum, idx.datum(Blake2b.hash256(witnessDatum)).orElseThrow());
    assertArrayEquals(
        inline,
        idx.datum(Blake2b.hash256(inline)).orElseThrow(),
        "inline datum resolvable by hash");
    assertEquals(ScriptEntry.PLUTUS_V2, idx.script(script.scriptHash()).orElseThrow().language());

    Match m = idx.getMatch(new OutputRef(Fixtures.txId(0x30), 0)).orElseThrow();
    assertEquals(Match.DatumRef.Kind.INLINE, m.datum().kind());
    assertArrayEquals(Blake2b.hash256(inline), m.datum().hash());

    List<InMemoryIndex.MetadataEntry> md = idx.metadata(300);
    assertEquals(1, md.size());
    assertArrayEquals(aux, md.get(0).bytes());
  }

  @Test
  void invalidTxConsumesCollateralNotRegularInputsOutputs() {
    InMemoryIndex idx = new InMemoryIndex();
    // Block 1 creates a regular output (refA) and a collateral-eligible output (refColl).
    Transaction funding =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(Fixtures.adaOut(addrA, 1_000_000L), Fixtures.adaOut(addrC, 5_000_000L)));
    idx.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(funding))));

    // Block 2: a phase-2-FAILED tx. Regular output must NOT be created; collateral input must be
    // spent; collateral return output appears at index = #regular-outputs (= 1).
    Transaction.Collateral coll =
        new Transaction.Collateral(
            List.of(Fixtures.input(0x10, 1)), Fixtures.adaOut(addrC, 3_000_000L), 2_000_000L);
    Transaction failed =
        Fixtures.txWithCollateral(0x20, List.of(Fixtures.adaOut(addrB, 9_000_000L)), coll);
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(Fixtures.btx(failed, Fixtures.emptyWits(), null, false))));

    assertTrue(
        idx.getMatch(new OutputRef(Fixtures.txId(0x20), 0)).isEmpty(),
        "regular output not created");
    Match collReturn = idx.getMatch(new OutputRef(Fixtures.txId(0x20), 1)).orElseThrow();
    assertEquals(3_000_000L, collReturn.coin(), "collateral return at index past regular outputs");

    assertFalse(
        idx.getMatch(new OutputRef(Fixtures.txId(0x10), 1)).orElseThrow().isUnspent(),
        "collateral spent");
    assertTrue(
        idx.getMatch(new OutputRef(Fixtures.txId(0x10), 0)).orElseThrow().isUnspent(),
        "regular input untouched");
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void rejectsNonMonotonicApply() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> idx.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of())));
    assertThrows(
        IllegalArgumentException.class,
        () -> idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of())),
        "equal point is also non-monotonic");
  }

  @Test
  void spendingUnknownOutputIsNoop() {
    InMemoryIndex idx = new InMemoryIndex();
    Transaction tx =
        Fixtures.tx(0x20, List.of(Fixtures.input(0x99, 0)), List.of(Fixtures.adaOut(addrA, 1L)));
    idx.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx))));
    assertTrue(idx.getMatch(new OutputRef(Fixtures.txId(0x99), 0)).isEmpty());
    assertEquals(1, idx.matchCount(), "only the created output is indexed");
  }
}
