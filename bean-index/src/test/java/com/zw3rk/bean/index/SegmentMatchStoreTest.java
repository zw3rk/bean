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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.index.Match.DatumRef;
import com.zw3rk.bean.index.Match.Spend;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Off-heap match store: MatchCodec round-trip + IndexSegment-backed reads vs in-memory (rules 4/8).
 */
final class SegmentMatchStoreTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String EMPTY_AND_NULL_LEGACY_HEX =
      "8a582011111111111111111111111111111111111111111111111111111111111111110002426101"
          + "1a000f4240808300f6f6f68218645820a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
          + "a1a1a1a1a1a1a1a1a1a1a1a1a1a1f6";
  private static final String NEGATIVE_LEGACY_HEX =
      "8a582022222222222222222222222222222222222222222222222222222222222222220503426102"
          + "182a8183581c0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a"
          + "444245414ec349010000000000000000830158200303030303030303030303030303030303030303"
          + "030303030303030303030303f6581c444444444444444444444444444444444444444444444444"
          + "444444448218c85820b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2"
          + "b2b2b2b2858218fa5820c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3"
          + "c3c3c3c3c3c358203333333333333333333333333333333333333333333333333333333333333333"
          + "07f6";
  private static final String LARGE_LEGACY_HEX =
      "8a58204444444444444444444444444444444444444444444444444444444444444444090442610318648183"
          + "581c0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b43424947c24b0100000000000000"
          + "0000078302582005050505050505050505050505050505050505050505050505050505050505054180f68219"
          + "012c5820d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4f6";

  private static final String TWO_ASSET_AB_LEGACY_HEX =
      "8a5820666666666666666666666666666666666666666666666666666666666666666602054261041904d282"
          + "83581c0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a41410783581c0b0b0b0b0b0b0b"
          + "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b424242288300f6f6f6821901905820e5e5e5e5e5e5e5e5"
          + "e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5f6";
  private static final String TWO_ASSET_BA_LEGACY_HEX =
      "8a582066666666666666666666666666666666666666666666666666666666666666660205426104"
          + "1904d28283581c0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b4242422883"
          + "581c0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a4141078300f6f6f68219"
          + "01905820e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5f6";

  @TempDir Path dir;

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);

  @Test
  void matchCodecKeepsPinnedLegacyBytesForEmptyAndNullArms() {
    Match match =
        Match.created(
            new OutputRef(Fixtures.txId(0x11), 0),
            2,
            new byte[] {0x61, 0x01},
            1_000_000L,
            MultiAsset.EMPTY,
            DatumRef.NONE,
            null,
            Fixtures.point(100, 0xA1));

    assertLegacyBytes(match, EMPTY_AND_NULL_LEGACY_HEX);
  }

  @Test
  void matchCodecReadsBothLegacyMultiAssetOrdersAndUsesTheCurrentMapIterationOrder() {
    AssetId assetA = KalxasFixtures.asset(0x0A, "A");
    AssetId assetB = KalxasFixtures.asset(0x0B, "BB");
    Match match =
        Match.created(
            new OutputRef(Fixtures.txId(0x66), 2),
            5,
            new byte[] {0x61, 0x04},
            1_234L,
            new MultiAsset(Map.of(assetA, BigInteger.valueOf(7), assetB, BigInteger.valueOf(-9))),
            DatumRef.NONE,
            null,
            Fixtures.point(400, 0xE5));

    // MultiAsset currently snapshots with Map.copyOf, whose MapN iteration order is deliberately
    // randomized between JVM starts. KVM1 preserves that legacy normalization: both persisted
    // orders remain readable, while re-encoding follows this JVM's decoded entrySet order.
    boolean aFirst = match.assets().quantities().keySet().iterator().next().equals(assetA);
    String currentOrderHex = aFirst ? TWO_ASSET_AB_LEGACY_HEX : TWO_ASSET_BA_LEGACY_HEX;
    String alternateOrderHex = aFirst ? TWO_ASSET_BA_LEGACY_HEX : TWO_ASSET_AB_LEGACY_HEX;

    assertLegacyBytes(match, currentOrderHex);
    Match alternate = MatchCodec.decode(HEX.parseHex(alternateOrderHex));
    assertEquals(match, alternate, "both historical asset-entry orders stay readable");
    assertEquals(
        currentOrderHex,
        HEX.formatHex(MatchCodec.encode(alternate)),
        "legacy re-encode follows the decoded MultiAsset entrySet order");
  }

  @Test
  void matchCodecKeepsPinnedLegacyBytesForNegativeBignumAndSpentArm() {
    // The legacy spend arm declares five entries but carries four. Pin that byte-level contract so
    // any future correction requires an explicit, readable persistence migration.
    BigInteger quantity = BigInteger.ONE.shiftLeft(64).negate().subtract(BigInteger.ONE);
    AssetId asset = KalxasFixtures.asset(0x0A, "BEAN");
    Match match =
        Match.created(
                new OutputRef(Fixtures.txId(0x22), 5),
                3,
                new byte[] {0x61, 0x02},
                42L,
                new MultiAsset(Map.of(asset, quantity)),
                DatumRef.ofHash(Fixtures.hash32(0x03)),
                Fixtures.hash28(0x44),
                Fixtures.point(200, 0xB2))
            .withSpend(new Spend(Fixtures.point(250, 0xC3), Fixtures.txId(0x33), 7, null));

    assertLegacyBytes(match, NEGATIVE_LEGACY_HEX);
  }

  @Test
  void matchCodecRejectsUnknownTaggedAssetQuantities() {
    // The quantity in this pinned match is tag 3 (negative bignum). Replacing only that tag with
    // tag 4 must not silently reinterpret a future or unrelated tagged value as an asset quantity.
    String unsupportedTagHex =
        NEGATIVE_LEGACY_HEX.replace(
            "c349010000000000000000", "c449010000000000000000");

    assertThrows(CborException.class, () -> MatchCodec.decode(HEX.parseHex(unsupportedTagHex)));
  }

  @Test
  void matchCodecKeepsPinnedLegacyBytesForLargeBignumAndInlineDatum() {
    BigInteger quantity = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(7));
    AssetId asset = new AssetId(Fixtures.hash28(0x0B), "BIG".getBytes(StandardCharsets.UTF_8));
    Match match =
        Match.created(
            new OutputRef(Fixtures.txId(0x44), 9),
            4,
            new byte[] {0x61, 0x03},
            100L,
            new MultiAsset(Map.of(asset, quantity)),
            DatumRef.ofInline(Fixtures.hash32(0x05), new byte[] {(byte) 0x80}),
            null,
            Fixtures.point(300, 0xD4));

    assertLegacyBytes(match, LARGE_LEGACY_HEX);
  }

  @Test
  void matchCodecRoundTripsEveryField() {
    Match spent =
        Match.created(
                new OutputRef(Fixtures.txId(0x11), 0),
                2,
                addrA,
                1_000_000L,
                KalxasFixtures.oneAsset(KalxasFixtures.asset(0x0A, "BEAN"), 5),
                DatumRef.ofInline(Fixtures.hash32(0x01), new byte[] {(byte) 0x80}),
                Fixtures.hash28(0x44),
                Fixtures.point(100, 0xA1))
            .withSpend(
                new Spend(
                    Fixtures.point(200, 0xB2),
                    Fixtures.txId(0x22),
                    1,
                    new byte[] {(byte) 0x9f, (byte) 0xff}));

    assertEquals(spent, MatchCodec.decode(MatchCodec.encode(spent)), "lossless round-trip");
  }

  @Test
  void segmentBackedReadsMatchInMemory() throws IOException {
    InMemoryIndex index = new InMemoryIndex();
    Transaction tx =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(
                Fixtures.adaOut(addrA, 1_000_000L), // (0x10,0) — will be spent
                Fixtures.assetOut(
                    addrB,
                    2_000_000L,
                    Fixtures.oneAsset(Fixtures.asset(0x0A, "BEAN"), 7)), // assets
                Fixtures.datumOut(
                    addrA,
                    3_000_000L,
                    new Transaction.Output.OutputDatum(
                        null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80})), // inline datum
                new Transaction.Output(
                    addrB,
                    Transaction.Value.ada(4_000_000L),
                    0,
                    0,
                    null,
                    Fixtures.hash28(0x44),
                    null,
                    0))); // ref-script hash
    index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx))));
    index.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x20,
                        List.of(Fixtures.input(0x10, 0)),
                        List.of(Fixtures.adaOut(addrA, 900_000L)))))));

    try (SegmentMatchStore store =
        SegmentMatchStore.build(dir.resolve("matches"), index.allMatches())) {
      assertEquals(index.matchCount(), store.size());
      for (Match m : index.allMatches()) {
        assertEquals(m, store.get(m.ref()).orElseThrow(), m.ref().toString());
      }
      assertTrue(store.get(new OutputRef(Fixtures.txId(0x99), 0)).isEmpty());
    }

    // Reopen from disk and re-check one entry.
    try (SegmentMatchStore reopened = SegmentMatchStore.open(dir.resolve("matches"))) {
      OutputRef ref = new OutputRef(Fixtures.txId(0x10), 1);
      assertEquals(index.getMatch(ref).orElseThrow(), reopened.get(ref).orElseThrow());
    }
  }

  private static void assertLegacyBytes(Match expected, String legacyHex) {
    byte[] legacy = HEX.parseHex(legacyHex);
    assertEquals(expected, MatchCodec.decode(legacy), "legacy bytes still decode");
    assertEquals(
        legacyHex, HEX.formatHex(MatchCodec.encode(expected)), "current bytes stay pinned");
    assertEquals(
        legacyHex,
        HEX.formatHex(MatchCodec.encode(MatchCodec.decode(legacy))),
        "decode/re-encode preserves the legacy bytes");
  }
}
