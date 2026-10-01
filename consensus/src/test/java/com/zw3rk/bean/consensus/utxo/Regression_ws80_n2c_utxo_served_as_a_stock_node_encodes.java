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
package com.zw3rk.bean.consensus.utxo;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS80 (owner decision 2026-10-01, option C): {@code GetUTxOByTxIn} / {@code GetUTxOByAddress}
 * serve every output the way a stock node encodes it, whatever bytes bean holds for it.
 *
 * <p>A stock node does not keep an output's bytes. It decodes the output into a {@code
 * BabbageTxOut} and answers the query with {@code EncCBOR} (cardano-ledger {@code a8202cd7f3}
 * {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:427-460} picks the constructor,
 * {@code :505-510} encodes it; ouroboros-consensus {@code 0ce94ef21} {@code
 * Shelley/Ledger/Query.hs:1014}, {@code :1022}, {@code :1160-1176}). Bean holds the block's bytes
 * (or its own re-encoding of a snapshot's MemPack value), so before WS80 it served a different byte
 * string for the same output whenever the two encodings differ. The vectors marked "mainnet" are
 * real outputs from mainnet Conway chunks (the WS80 scan, {@code logs/ws80-serve-scan.log}); the
 * snapshot vectors are the real Preview MemPack values {@code MemPackTxOutTest} pins.
 */
class Regression_ws80_n2c_utxo_served_as_a_stock_node_encodes {

  private static final HexFormat HEX = HexFormat.of();
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** Serve {@code held} as the only output of one input and return the served TxOut bytes. */
  private static String servedByTxIn(Path dir, byte[] held) throws Exception {
    byte[] id = new byte[32];
    id[31] = 1;
    try (RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"), List.of(new RawUtxoStore.Entry(id, 0, held)).iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, raw, overlay);
      byte[] query =
          new CborWriter()
              .writeTag(258)
              .writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeBytes(id)
              .writeUInt(0)
              .toByteArray();
      Map<String, String> reply = decodeUtxoMap(utxo.byTxIn(query));
      assertEquals(1, reply.size(), "one queried input, one entry");
      return reply.values().iterator().next();
    }
  }

  /** As {@link #servedByTxIn}, through {@code GetUTxOByAddress} (the address-scan path). */
  private static String servedByAddress(Path dir, byte[] held, byte[] address) throws Exception {
    byte[] id = new byte[32];
    id[31] = 2;
    try (RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"), List.of(new RawUtxoStore.Entry(id, 0, held)).iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, raw, overlay);
      byte[] query =
          new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(address).toByteArray();
      Map<String, String> reply = decodeUtxoMap(utxo.byAddress(query));
      assertEquals(1, reply.size(), "one output pays the queried address");
      return reply.values().iterator().next();
    }
  }

  private static Map<String, String> decodeUtxoMap(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    Map<String, String> m = new LinkedHashMap<>();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      m.put(
          HEX.formatHex(r.readRawItem().toArray(JAVA_BYTE)),
          HEX.formatHex(r.readRawItem().toArray(JAVA_BYTE)));
    }
    assertFalse(r.hasRemaining(), "the reply decodes exactly");
    return m;
  }

  // ---- real mainnet outputs (verbatim block bytes = what bean stores)
  // ----------------------------

  /** Mainnet chunk 8950, block 0, tx 4, output 0: a map {0, 1} output with no datum or script. */
  private static final String MAP_NO_DATUM =
      "a200583901834688e7a5d30e24495ef60310b1fe0fd973d5032a940cb070e59c26450f6eaa0170a63c2900e37da1"
          + "0d2e47b5dc57ca3eac918221ff4f93011a05f5e100";

  /** {@code mkTxOut} picks {@code TxOutCompact}, encoded {@code [addr, value]} (TxOut.hs:510). */
  private static final String MAP_NO_DATUM_STOCK =
      "82583901834688e7a5d30e24495ef60310b1fe0fd973d5032a940cb070e59c26450f6eaa0170a63c2900e37da10d"
          + "2e47b5dc57ca3eac918221ff4f931a05f5e100";

  @Test
  void aMapOutputWithoutDatumOrScriptIsServedAsTheTwoElementArray(@TempDir Path dir)
      throws Exception {
    assertEquals(MAP_NO_DATUM_STOCK, servedByTxIn(dir, HEX.parseHex(MAP_NO_DATUM)));
  }

  @Test
  void theAddressScanServesTheSameStockForm(@TempDir Path dir) throws Exception {
    byte[] address =
        HEX.parseHex(
            "01834688e7a5d30e24495ef60310b1fe0fd973d5032a940cb070e59c26450f6eaa0170a63c2900e37da10d"
                + "2e47b5dc57ca3eac918221ff4f93");
    assertEquals(MAP_NO_DATUM_STOCK, servedByAddress(dir, HEX.parseHex(MAP_NO_DATUM), address));
  }

  /**
   * Mainnet chunk 6188, block 95, tx 17, output 0: {@code [coin, {}]}. Conway's decoder accepts the
   * empty asset map ({@code eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:339}); {@code EncCBOR
   * MaryValue} writes a value without assets as the bare coin ({@code :350-353}).
   */
  @Test
  void aValueWithAnEmptyAssetMapIsServedAsTheBareCoin(@TempDir Path dir) throws Exception {
    assertEquals(
        "82581d61c26ac09931f2ff675857309be6eaf2d4bc18d2dd33f5290fc3a2add11ad74f52e0",
        servedByTxIn(
            dir,
            HEX.parseHex(
                "82581d61c26ac09931f2ff675857309be6eaf2d4bc18d2dd33f5290fc3a2add1821ad74f52e0a0")));
  }

  /**
   * Mainnet chunk 6195, block 12, tx 1, output 1: a map {0, 1, 2} output whose datum is a hash.
   * {@code mkTxOut} picks {@code TxOutCompactDH'}, encoded {@code [addr, value, hash]}
   * (TxOut.hs:509).
   */
  @Test
  void aMapOutputWithOnlyADatumHashIsServedAsTheThreeElementArray(@TempDir Path dir)
      throws Exception {
    assertEquals(
        "83581d71646ad13fb9e22d3b802049d85e95dc04edb6471eaa9237a932d38d491a00396620"
            + "5820fa9d37165dde5abbd7d611b4b9381ce26ff9a9405a46381a6e94b62f011d8ed4",
        servedByTxIn(
            dir,
            HEX.parseHex(
                "a300581d71646ad13fb9e22d3b802049d85e95dc04edb6471eaa9237a932d38d49011a00396620"
                    + "0282005820fa9d37165dde5abbd7d611b4b9381ce26ff9a9405a46381a6e94b62f011d8ed4")));
  }

  /**
   * Mainnet chunk 8950, block 3, tx 6, output 1: an inline-datum output whose asset names are in
   * shortest-first order. {@code EncCBOR MultiAsset} walks a {@code Data.Map} keyed by {@code
   * AssetName}, whose {@code Ord} is plain byte order ({@code Value.hs:108-114}; bytestring {@code
   * Data/ByteString/Short/Internal.hs:578-588}), so the 32-byte name {@code 2e23…} comes before the
   * 3-byte name {@code 4d5350}. The inline datum bytes are kept ({@code BinaryData}).
   */
  @Test
  void assetNamesAreServedInByteOrder(@TempDir Path dir) throws Exception {
    String prefix =
        "a300583911ea07b733d932129c378af627436e7cbc2ef0bf96e0036bb51b3bde6b52563c5410bff6a0d43ccebb"
            + "7c37e1f69f5eb260552521adff33b9c201821a169cf3a2a2581c42ab294358701f9893dcd26881674cdd"
            + "e01fac9a44664da873d9232da14441544d411b0000001040970492581cf5808c2c990d86da54bfc97d89"
            + "cee6efa20cd8461616359478d96b4ca2";
    String shortName = "434d535001";
    String longName =
        "58202e2338a898b5ca8553254e4b44fb3e255ffb7960387dc5bc72c8d546cc6668641b7fffffffd1faf2f2";
    String datum =
        "028201d818587ad8799fd8799fd87a9f581c1eae96baf29e27682ea3f815aba361a0c6059d45e4bfbe95bbd2f4"
            + "4affffd8799f4040ffd8799f581c42ab294358701f9893dcd26881674cdde01fac9a44664da873d9232d"
            + "4441544d41ff1a2e050d171a141fe3c21b0000000ef0e8d1461903e81903e8d8799f190682ffd87980ff";
    assertEquals(
        prefix + longName + shortName + datum,
        servedByTxIn(dir, HEX.parseHex(prefix + shortName + longName + datum)));
  }

  /** An output already in the stock form is served unchanged (guard). */
  @Test
  void anOutputAlreadyInTheStockFormIsServedUnchanged(@TempDir Path dir) throws Exception {
    assertEquals(MAP_NO_DATUM_STOCK, servedByTxIn(dir, HEX.parseHex(MAP_NO_DATUM_STOCK)));
  }

  // ---- header-first value record (WS75): held verbatim or normalized ---------------------------

  private static final String ADDR = "581d60" + "11".repeat(28);
  private static final String MA = "a1581c" + "22".repeat(28) + "a1416101";

  /**
   * A value record framed header-first ({@code 9f ff coin ma}, valid below decoder version 12) —
   * held verbatim, or normalized to {@code 98 02} as bean's block path stores it — is served as the
   * definite record {@code 82 coin ma}: upstream re-encodes the decoded {@code MaryValue} ({@code
   * Value.hs:350-357}).
   */
  @Test
  void aHeaderFirstValueRecordIsServedAsTheDefiniteRecord(@TempDir Path dir) throws Exception {
    String stock = "82" + ADDR + "82" + "1a000f4240" + MA;
    assertEquals(
        stock, servedByTxIn(dir.resolve("a"), HEX.parseHex("82" + ADDR + "9fff1a000f4240" + MA)));
    assertEquals(
        stock, servedByTxIn(dir.resolve("b"), HEX.parseHex("82" + ADDR + "98021a000f4240" + MA)));
  }

  /**
   * An asset map of more than 23 policies is served indefinite: {@code encodeMap} switches to the
   * indefinite form above 23 entries ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
   * Encoding/Encoder.hs:397-407}, {@code :433-443}).
   */
  @Test
  void moreThan23PoliciesAreServedAsAnIndefiniteMap(@TempDir Path dir) throws Exception {
    StringBuilder entries = new StringBuilder();
    for (int p = 1; p <= 24; p++) {
      entries.append("581c").append(String.format("%02x", p).repeat(28)).append("a1416101");
    }
    String held = "82" + ADDR + "8201b818" + entries;
    String stock = "82" + ADDR + "8201bf" + entries + "ff";
    assertEquals(stock, servedByTxIn(dir, HEX.parseHex(held)));
  }

  /**
   * A pointer address is re-serialized ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
   * Address.hs:471-474}, {@code putPtr} {@code :347-351}): a slot written with a redundant leading
   * {@code 80} group (accepted by {@code decode7BitVarLength}, {@code :808-824}) comes back
   * minimal.
   */
  @Test
  void aPointerAddressIsServedReSerialized(@TempDir Path dir) throws Exception {
    String hash = "33".repeat(28);
    // header 40 (pointer, key payment, testnet), payment hash, slot, txIx, certIx
    String held = "82" + "5821" + "40" + hash + "8005" + "00" + "00" + "1a000f4240";
    String stock = "82" + "5820" + "40" + hash + "05" + "00" + "00" + "1a000f4240";
    assertEquals(stock, servedByTxIn(dir, HEX.parseHex(held)));
  }

  // ---- snapshot-loaded outputs (bean's MemPack re-encoding) ----------------------------------

  /**
   * A snapshot output reaches the base as {@link MemPackTxOut#toConwayTxOut}'s map. Its MemPack tag
   * says which constructor the stock node holds (TxOut.hs:193-213): tag 0 {@code TxOutCompact'} and
   * tag 2 {@code TxOut_AddrHash28_AdaOnly} are served {@code [addr, value]}, tag 1 {@code
   * TxOutCompactDH'} {@code [addr, value, hash]}. Real Preview values.
   */
  @Test
  void aSnapshotLoadedOutputIsServedInTheStockForm(@TempDir Path dir) throws Exception {
    List<String[]> cases = new ArrayList<>();
    cases.add(
        new String[] {
          "001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01",
          "82581d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf021a001bae81"
        });
    cases.add(
        new String[] {
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba85b06c5a4edd9c1b857a1b55106"
              + "ee40191bb091025984a9d01000000f68597d600c99f00",
          "825839001b9cdd4e5a6cb08501e46e10551b7a859d4a98251009bb91d69785f65691d68ad87582fc89b9ac43"
              + "fd0227cfa4108efb791b9987b290a9ba1a00124f80"
        });
    cases.add(
        new String[] {
          "011d70c1649d5aaf546e9095318ed799e94df0c5fe2e6aa1c3e5007431ba2200d6a7ae40b9bf1bd610bcfb5"
              + "28b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4",
          "83581d70c1649d5aaf546e9095318ed799e94df0c5fe2e6aa1c3e5007431ba221a0ac9d7405820b9bf1bd61"
              + "0bcfb528b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4"
        });
    int i = 0;
    for (String[] c : cases) {
      byte[] held = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(HEX.parseHex(c[0])), 0);
      assertEquals(c[1], servedByTxIn(dir.resolve("s" + i++), held), "MemPack " + c[0]);
    }
  }
}
