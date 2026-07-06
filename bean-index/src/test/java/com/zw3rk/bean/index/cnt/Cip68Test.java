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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.AssetId;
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
            new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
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
            new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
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
