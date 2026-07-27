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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** CIP-68 datum parse + reference-NFT resolution over the live index (ADR-0011; rules 4/8). */
final class Cip68Test {

  private static byte[] fill(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] cip68Datum(String name, String image) {
    return new CborWriter()
        .writeTag(121) // Constr 0
        .writeArrayHeader(3) // [ metadata, version, extra ]
        .writeMapHeader(2)
        .writeBytes("name".getBytes(StandardCharsets.UTF_8))
        .writeBytes(name.getBytes(StandardCharsets.UTF_8))
        .writeBytes("image".getBytes(StandardCharsets.UTF_8))
        .writeBytes(image.getBytes(StandardCharsets.UTF_8))
        .writeUInt(1) // version
        .writeArrayHeader(0) // extra
        .toByteArray();
  }

  @Test
  void parsesReferenceDatum() {
    Cip68Metadata md = Cip68.parseDatum(cip68Datum("Bean #1", "ipfs://QmHash")).orElseThrow();
    assertEquals(1L, md.version());
    assertEquals("Bean #1", md.name());
    assertEquals("ipfs://QmHash", md.image());
  }

  @Test
  void referenceAssetNameSwapsLabelTo100() {
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    byte[] userName = Cip67.withLabel(Cip67.LABEL_NFT, inner); // 222
    assertArrayEquals(
        Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner), Cip68.referenceAssetName(userName));
  }

  @Test
  void resolvesCurrentMetadataViaLiveIndex() {
    byte[] policy = fill(28, 0xAA);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    AssetId userToken = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_NFT, inner));

    // An output (at a script address) holds the reference NFT with the CIP-68 inline datum.
    Transaction.Output out =
        new Transaction.Output(
            fill(57, 0x10),
            new Transaction.Value(
                2_000_000L,
                KalxasFixtures.toLedger(KalxasFixtures.oneAsset(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum("Bean #1", "ipfs://QmHash")));
    Transaction tx = new Transaction(fill(32, 0x11), List.of(), List.of(out), 0L);
    BlockTransaction btx =
        new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);

    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(new IndexPoint(100, fill(32, 0xA1)), 1, List.of(btx)));

    Cip68Metadata md = Cip68.resolve(index, userToken).orElseThrow();
    assertEquals("Bean #1", md.name());
  }

  @Test
  void resolvesCurrentMetadataWithReferenceUtxoProvenance() {
    byte[] policy = fill(28, 0xBB);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    AssetId userToken = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_NFT, inner));

    Transaction.Output out =
        new Transaction.Output(
            fill(57, 0x10),
            new Transaction.Value(
                2_000_000L,
                KalxasFixtures.toLedger(KalxasFixtures.oneAsset(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum("Bean #1", "ipfs://QmHash")));
    Transaction tx = new Transaction(fill(32, 0x21), List.of(), List.of(out), 0L);
    BlockTransaction btx =
        new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(new IndexPoint(200, fill(32, 0xB1)), 2, List.of(btx)));

    Cip68.Resolved resolved = Cip68.resolveWithProvenance(index, userToken).orElseThrow();
    assertEquals("Bean #1", resolved.metadata().name());
    assertEquals(200L, resolved.referenceSlot());
    assertArrayEquals(tx.txId(), resolved.referenceTxId());
    assertEquals(0L, resolved.referenceIndex());
  }

  @Test
  void resolveFromPrecomputedEqualsResolveWithProvenance() {
    byte[] policy = fill(28, 0xCC);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    AssetId user222 = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_NFT, inner));
    AssetId user333 = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_FUNGIBLE, inner));

    Transaction.Output out =
        new Transaction.Output(
            fill(57, 0x10),
            new Transaction.Value(
                2_000_000L,
                KalxasFixtures.toLedger(KalxasFixtures.oneAsset(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum("Bean #1", "ipfs://QmHash")));
    Transaction tx = new Transaction(fill(32, 0x31), List.of(), List.of(out), 0L);
    BlockTransaction btx =
        new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(new IndexPoint(100, fill(32, 0xC1)), 1, List.of(btx)));

    // The precomputed table: the reference NFT's current Resolved keyed by the reference asset —
    // exactly what a batched sort-merge produces. resolveFromPrecomputed must read that entry via
    // the derived reference asset, byte-identically to the point-read resolveWithProvenance.
    Cip68.Resolved refResolved = Cip68.resolveWithProvenance(index, user222).orElseThrow();
    Map<AssetId, Cip68.Resolved> table = Map.of(refNft, refResolved);

    // Two user tokens (222 + 333) share one reference NFT — both resolve from the single table
    // entry.
    assertSame(refResolved, Cip68.resolveFromPrecomputed(user222, table).orElseThrow());
    assertSame(refResolved, Cip68.resolveFromPrecomputed(user333, table).orElseThrow());
    assertEquals(
        "Bean #1", Cip68.resolveFromPrecomputed(user222, table).orElseThrow().metadata().name());

    // Absent reference (empty table) and a non-labelled token ⇒ empty, as the point path returns.
    assertTrue(Cip68.resolveFromPrecomputed(user222, Map.of()).isEmpty(), "absent reference");
    assertTrue(
        Cip68.resolveFromPrecomputed(
                new AssetId(policy, "plain".getBytes(StandardCharsets.UTF_8)), table)
            .isEmpty(),
        "non-labelled token");
  }

  @Test
  void resolvedFromAppliesTheSameAcceptTestAsThePointLoop() {
    // resolvedFrom is the shared accept test: unspent + INLINE + parseable. A non-INLINE or
    // unparseable datum yields empty, so the sort-merge and point paths select the identical
    // winner.
    byte[] policy = fill(28, 0xDD);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    Transaction.Output parseable =
        new Transaction.Output(
            fill(57, 0x10),
            new Transaction.Value(
                2_000_000L,
                KalxasFixtures.toLedger(KalxasFixtures.oneAsset(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum("Bean #1", "ipfs://QmHash")));
    Transaction tx = new Transaction(fill(32, 0x41), List.of(), List.of(parseable), 0L);
    BlockTransaction btx =
        new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(new IndexPoint(100, fill(32, 0xD1)), 1, List.of(btx)));

    com.zw3rk.bean.index.Match match = index.matchesByAsset(refNft).get(0);
    assertTrue(Cip68.resolvedFrom(match).isPresent(), "unspent inline parseable ⇒ resolved");
    assertEquals("Bean #1", Cip68.resolvedFrom(match).orElseThrow().metadata().name());
    assertTrue(Cip68.resolvedFrom(match.withSpend(spend())).isEmpty(), "spent ⇒ not resolved");
  }

  private static com.zw3rk.bean.index.Match.Spend spend() {
    return new com.zw3rk.bean.index.Match.Spend(
        new IndexPoint(200, fill(32, 0xE1)), fill(32, 0xE2), 0L, null);
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void malformedOrWrongShapeDatumYieldsEmpty() {
    assertTrue(Cip68.parseDatum(new byte[] {0x00}).isEmpty(), "plain int, not a constr");
    assertTrue(Cip68.parseDatum(new byte[] {(byte) 0xff, 0x00}).isEmpty(), "garbage: no crash");
  }

  @Test
  void resolveAbsentReferenceNftYieldsEmpty() {
    AssetId userToken =
        new AssetId(
            fill(28, 0x01), Cip67.withLabel(Cip67.LABEL_NFT, "X".getBytes(StandardCharsets.UTF_8)));
    assertTrue(Cip68.resolve(new InMemoryIndex(), userToken).isEmpty());
  }

  @Test
  void referenceAssetNameRequiresLabel() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip68.referenceAssetName("plain".getBytes(StandardCharsets.UTF_8)));
  }
}
