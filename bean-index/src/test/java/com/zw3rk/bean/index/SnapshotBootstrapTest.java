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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SnapshotBootstrap} consumes only the bounded owner-neutral snapshot facade, preserving
 * exact output semantics while refusing a snapshot that cannot safely anchor a keyed index.
 */
final class SnapshotBootstrapTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final IndexPoint ANCHOR = Fixtures.point(7_777, 0xEE);
  private static final byte[] PPARAMS =
      new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf02";
  private static final byte[] POLICY = filled(0x61, 28);
  private static final byte[] ASSET_NAME = new byte[] {0x42};

  @TempDir Path temp;

  @Test
  void adaOnlyOutputBecomesUnspentMatchAtTheAnchor() {
    byte[] address = Fixtures.baseAddress(0x11, 0x22);
    Map<String, ScriptEntry> scripts = new HashMap<>();
    Map<String, byte[]> datums = new HashMap<>();

    Match match =
        SnapshotBootstrap.toMatch(
            output(0xA1, 3, address, 1_000, List.of(), new LedgerSnapshotReader.NoDatum()),
            ANCHOR,
            scripts,
            datums);

    assertEquals(new OutputRef(Fixtures.txId(0xA1), 3), match.ref());
    assertEquals(1_000, match.coin());
    assertEquals(0, match.transactionIndex());
    assertArrayEquals(address, match.address());
    assertEquals(ANCHOR, match.createdAt());
    assertTrue(match.isUnspent());
    assertEquals(Match.DatumRef.Kind.NONE, match.datum().kind());
    assertNull(match.scriptHash());
    assertTrue(scripts.isEmpty());
    assertTrue(datums.isEmpty());
  }

  @Test
  void exactInlineDatumIsHashedAndRegistered() {
    byte[] inline = new CborWriter().writeArrayHeader(1).writeUInt(90).toByteArray();
    Map<String, byte[]> datums = new HashMap<>();

    Match match =
        SnapshotBootstrap.toMatch(
            output(
                0xB2,
                0,
                Fixtures.baseAddress(0x33, 0x44),
                2_000,
                List.of(),
                new LedgerSnapshotReader.InlineDatum(inline)),
            ANCHOR,
            new HashMap<>(),
            datums);

    byte[] expectedHash = Blake2b.hash256(inline);
    assertEquals(Match.DatumRef.Kind.INLINE, match.datum().kind());
    assertArrayEquals(expectedHash, match.datum().hash());
    assertArrayEquals(inline, match.datum().inline());
    assertArrayEquals(
        inline, datums.get(HEX.formatHex(expectedHash)), "inline datum remains resolvable by hash");
  }

  @Test
  void datumHashPassesThroughWithoutRegisteringBytes() {
    byte[] hash = Fixtures.hash32(0x6C);
    Map<String, byte[]> datums = new HashMap<>();

    Match match =
        SnapshotBootstrap.toMatch(
            output(
                0xC3,
                1,
                Fixtures.baseAddress(0x55, 0x66),
                3_000,
                List.of(),
                new LedgerSnapshotReader.DatumHash(hash)),
            ANCHOR,
            new HashMap<>(),
            datums);

    assertEquals(Match.DatumRef.Kind.HASH, match.datum().kind());
    assertArrayEquals(hash, match.datum().hash());
    assertTrue(datums.isEmpty(), "a bare datum hash has no inline bytes to register");
  }

  @Test
  void nativeAndPlutusReferenceScriptsUseProviderIdentityAndExactBytes() {
    byte[] nativeCbor =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeUInt(0).toByteArray();
    byte[] plutusBytes = new byte[] {0x01, 0x02, 0x03, (byte) 0xFF};
    LedgerSnapshotReader.NativeScript nativeScript =
        new LedgerSnapshotReader.NativeScript(nativeCbor);
    LedgerSnapshotReader.PlutusScript plutusScript =
        new LedgerSnapshotReader.PlutusScript(LedgerSnapshotReader.PlutusLanguage.V2, plutusBytes);
    Map<String, ScriptEntry> scripts = new HashMap<>();

    Match nativeMatch =
        SnapshotBootstrap.toMatch(
            output(
                0xD4,
                2,
                Fixtures.baseAddress(0x77, 0x88),
                4_000,
                List.of(),
                new LedgerSnapshotReader.NoDatum(),
                nativeScript),
            ANCHOR,
            scripts,
            new HashMap<>());
    Match plutusMatch =
        SnapshotBootstrap.toMatch(
            output(
                0xE5,
                4,
                Fixtures.baseAddress(0x79, 0x89),
                5_000,
                List.of(),
                new LedgerSnapshotReader.NoDatum(),
                plutusScript),
            ANCHOR,
            scripts,
            new HashMap<>());

    assertArrayEquals(nativeScript.scriptHash(), nativeMatch.scriptHash());
    assertEquals(
        new ScriptEntry(ScriptEntry.NATIVE, nativeCbor),
        scripts.get(HEX.formatHex(nativeScript.scriptHash())));
    assertArrayEquals(plutusScript.scriptHash(), plutusMatch.scriptHash());
    assertEquals(
        new ScriptEntry(ScriptEntry.PLUTUS_V2, plutusBytes),
        scripts.get(HEX.formatHex(plutusScript.scriptHash())));
  }

  @Test
  void runStreamsExactCountAndRestoresTipAssetsAndSupply() throws Exception {
    byte[] frontierHash = filled(0x7A, 32);
    byte[] first = packedOutput(2_000, new AssetFixture(POLICY, ASSET_NAME, 7));
    byte[] second = packedOutput(3_000, new AssetFixture(POLICY, ASSET_NAME, 11));
    Path snapshot =
        writeSnapshot(
            temp.resolve("valid"),
            stateAt(7_777, frontierHash, 91, PPARAMS),
            table(true, List.of(txIn(1, 0), txIn(2, 1)), List.of(first, second)));
    InMemoryIndex index = new InMemoryIndex();

    SnapshotBootstrap.Result result = SnapshotBootstrap.run(index, snapshot, 0);

    assertEquals(2, result.entries(), "indefinite tables count decoded outputs, not framing");
    assertEquals(new IndexPoint(7_777, frontierHash), result.tip());
    assertEquals(Optional.of(result.tip()), index.tip());
    AssetId asset = new AssetId(POLICY, ASSET_NAME);
    assertEquals(BigInteger.valueOf(18), index.assetSupply(asset));
    assertEquals(
        BigInteger.valueOf(7),
        index
            .getMatch(new OutputRef(filled(1, 32), 0))
            .orElseThrow()
            .assets()
            .quantities()
            .get(asset));
    assertEquals(
        BigInteger.valueOf(11),
        index
            .getMatch(new OutputRef(filled(2, 32), 1))
            .orElseThrow()
            .assets()
            .quantities()
            .get(asset));
  }

  @Test
  void runRejectsOriginBeforePublishingAnyOutput() throws Exception {
    Path snapshot =
        writeSnapshot(
            temp.resolve("origin"),
            stateOrigin(PPARAMS),
            table(false, List.of(txIn(1, 0)), List.of(packedOutput(1_000))));
    InMemoryIndex index = new InMemoryIndex();

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> SnapshotBootstrap.run(index, snapshot, 0));

    assertTrue(failure.getMessage().contains("origin"), failure.getMessage());
    assertTrue(index.tip().isEmpty());
    assertTrue(index.getMatch(new OutputRef(filled(1, 32), 0)).isEmpty());
  }

  @Test
  void runFailsClosedOnMalformedOutputWithoutPublishingPrefix() throws Exception {
    Path snapshot =
        writeSnapshot(
            temp.resolve("malformed"),
            stateAt(8_888, filled(0x8B, 32), 92, PPARAMS),
            table(
                false,
                List.of(txIn(1, 0), txIn(2, 1)),
                List.of(packedOutput(1_000), new byte[] {(byte) 0x7F})));
    InMemoryIndex index = new InMemoryIndex();

    LedgerSnapshotReader.SnapshotFormatException failure =
        assertThrows(
            LedgerSnapshotReader.SnapshotFormatException.class,
            () -> SnapshotBootstrap.run(index, snapshot, 0));

    assertEquals(1, failure.ordinal().orElseThrow());
    assertTrue(index.tip().isEmpty());
    assertTrue(index.getMatch(new OutputRef(filled(1, 32), 0)).isEmpty());
  }

  @Test
  void runRejectsDuplicateOutputReferencesWithoutDoubleCountingSupply() throws Exception {
    byte[] duplicate = txIn(3, 2);
    Path snapshot =
        writeSnapshot(
            temp.resolve("duplicate"),
            stateAt(9_999, filled(0x9C, 32), 93, PPARAMS),
            table(
                false,
                List.of(duplicate, duplicate),
                List.of(
                    packedOutput(1_000, new AssetFixture(POLICY, ASSET_NAME, 5)),
                    packedOutput(1_000, new AssetFixture(POLICY, ASSET_NAME, 5)))));
    InMemoryIndex index = new InMemoryIndex();

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> SnapshotBootstrap.run(index, snapshot, 0));

    assertTrue(failure.getMessage().contains("duplicate"), failure.getMessage());
    assertTrue(index.tip().isEmpty());
    assertEquals(BigInteger.ZERO, index.assetSupply(new AssetId(POLICY, ASSET_NAME)));
  }

  @Test
  void providerAssetsConvertToTheTemporaryIndexValueWithoutAliasing() {
    LedgerSnapshotReader.Asset providerAsset =
        new LedgerSnapshotReader.Asset(POLICY, ASSET_NAME, BigInteger.valueOf(23));
    LedgerSnapshotReader.Output output =
        output(
            0xF6,
            6,
            Fixtures.baseAddress(0x7A, 0x8A),
            6_000,
            List.of(providerAsset),
            new LedgerSnapshotReader.NoDatum());

    Match match = SnapshotBootstrap.toMatch(output, ANCHOR, new HashMap<>(), new HashMap<>());

    AssetId expected = new AssetId(POLICY, ASSET_NAME);
    assertEquals(Map.of(expected, BigInteger.valueOf(23)), match.assets().quantities());
    byte[] exposedPolicy = providerAsset.policyId();
    exposedPolicy[0] ^= 0x01;
    assertFalse(Arrays.equals(exposedPolicy, expected.policyId()));
  }

  private static LedgerSnapshotReader.Output output(
      int txFill,
      long index,
      byte[] address,
      long lovelace,
      List<LedgerSnapshotReader.Asset> assets,
      LedgerSnapshotReader.Datum datum) {
    return output(txFill, index, address, lovelace, assets, datum, null);
  }

  private static LedgerSnapshotReader.Output output(
      int txFill,
      long index,
      byte[] address,
      long lovelace,
      List<LedgerSnapshotReader.Asset> assets,
      LedgerSnapshotReader.Datum datum,
      LedgerSnapshotReader.ReferenceScript referenceScript) {
    return new LedgerSnapshotReader.Output(
        new LedgerSnapshotReader.InputRef(Fixtures.txId(txFill), index),
        address,
        lovelace,
        assets,
        datum,
        Optional.ofNullable(referenceScript),
        new byte[] {(byte) 0xA0});
  }

  private static Path writeSnapshot(Path root, byte[] state, byte[] table) throws IOException {
    Files.createDirectories(root.resolve("tables"));
    Files.write(root.resolve("state"), state);
    Files.writeString(
        root.resolve("meta"),
        "{\"backend\":\"utxohd-mem\",\"checksum\":" + crc32(state) + ",\"tablesCodecVersion\":1}");
    Files.write(root.resolve("tables/tvar"), table);
    return root;
  }

  private static byte[] table(boolean indefinite, List<byte[]> references, List<byte[]> outputs) {
    CborWriter writer = new CborWriter().writeArrayHeader(1);
    if (indefinite) {
      writer.beginIndefiniteMap();
    } else {
      writer.writeMapHeader(references.size());
    }
    for (int i = 0; i < references.size(); i++) {
      writer.writeBytes(references.get(i)).writeBytes(outputs.get(i));
    }
    if (indefinite) {
      writer.writeBreak();
    }
    return writer.toByteArray();
  }

  private static byte[] txIn(int fill, long index) {
    if (index < 0 || index > 0xFF) {
      throw new IllegalArgumentException("fixture index must fit one byte");
    }
    return concat(filled(fill, 32), new byte[] {(byte) index});
  }

  private static byte[] packedOutput(long lovelace, AssetFixture... assets) {
    return concat(HEX.parseHex("00" + ENTERPRISE), multiAssetValue(lovelace, assets));
  }

  private record AssetFixture(byte[] policy, byte[] name, long quantityBits) {}

  private static byte[] multiAssetValue(long lovelace, AssetFixture... assets) {
    int count = assets.length;
    int header = 12 * count;
    int policiesStart = header;
    int namesStart = policiesStart + 28 * count;
    int namesLength = Arrays.stream(assets).mapToInt(asset -> asset.name().length).sum();
    ByteBuffer representation =
        ByteBuffer.allocate(namesStart + namesLength).order(ByteOrder.nativeOrder());
    int nameOffset = namesStart;
    for (int i = 0; i < count; i++) {
      representation.putLong(8 * i, assets[i].quantityBits());
      representation.putShort(8 * count + 2 * i, (short) (policiesStart + 28 * i));
      representation.putShort(10 * count + 2 * i, (short) nameOffset);
      representation.position(policiesStart + 28 * i);
      representation.put(assets[i].policy());
      representation.position(nameOffset);
      representation.put(assets[i].name());
      nameOffset += assets[i].name().length;
    }
    return concat(
        new byte[] {1},
        varLen(lovelace),
        varLen(count),
        varLen(representation.capacity()),
        representation.array());
  }

  private static byte[] varLen(long value) {
    byte[] result = new byte[10];
    int position = result.length;
    result[--position] = (byte) (value & 0x7F);
    value >>>= 7;
    while (value != 0) {
      result[--position] = (byte) (0x80 | (value & 0x7F));
      value >>>= 7;
    }
    return Arrays.copyOfRange(result, position, result.length);
  }

  private static byte[] stateOrigin(byte[] protocolParameters) {
    return state(protocolParameters, new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static byte[] stateAt(long slot, byte[] hash, long blockNo, byte[] protocolParameters) {
    byte[] tip =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(3)
            .writeUInt(slot)
            .writeBytes(hash)
            .writeUInt(blockNo)
            .toByteArray();
    return state(protocolParameters, tip);
  }

  private static byte[] state(byte[] protocolParameters, byte[] tip) {
    byte[] ledger =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(protocolParameters)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(ledger)
        .writeArrayHeader(2)
        .writeEncoded(tip)
        .writeUInt(0)
        .toByteArray();
  }

  private static long crc32(byte[] bytes) {
    CRC32 crc = new CRC32();
    crc.update(bytes);
    return crc.getValue();
  }

  private static byte[] filled(int value, int length) {
    byte[] result = new byte[length];
    Arrays.fill(result, (byte) value);
    return result;
  }

  private static byte[] concat(byte[]... arrays) {
    int length = Arrays.stream(arrays).mapToInt(array -> array.length).sum();
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] array : arrays) {
      System.arraycopy(array, 0, result, offset, array.length);
      offset += array.length;
    }
    return result;
  }
}
