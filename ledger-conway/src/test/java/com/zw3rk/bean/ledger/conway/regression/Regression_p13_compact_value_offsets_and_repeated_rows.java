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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MaryCompactValue;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P13: the snapshot decode of a {@code CompactForm (MaryValue)} keeps every policy id and asset
 * name inside regions D and E of its own rep, and reads each asset id once.
 *
 * <p>The rule is the writer of the form, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs}:
 *
 * <ul>
 *   <li>the layout: B holds policy-id offsets "within D" ({@code :527}), C holds asset-name offsets
 *       "within E" ({@code :530-535}), both relative to the whole rep ({@code :548-551});
 *   <li>{@code to} ({@code :591-711}) writes a policy offset as {@code 12n + 28k} ({@code
 *       pidOffsetMap}, {@code :676-683}) and a name offset as {@code 12n + 28p} plus the running
 *       sum of the name lengths ({@code assetNameOffsetMap}, {@code :695-700}); the rep ends where
 *       region E ends ({@code repSize}, {@code :707}), so an empty name points at the rep end;
 *   <li>its triples come from the nested map ({@code gettriples}, {@code :665}, {@code :932-940}),
 *       so an asset id appears once, and a quantity is one {@code Word64} ({@code :709-711});
 *   <li>an asset name is at most 32 bytes ({@code DecCBOR AssetName}, {@code :126-135}).
 * </ul>
 *
 * <p>The reader {@code from} ({@code :741-796}) checks none of this: it "assume[s]" an offset
 * points into region D or E ({@code :581}, {@code :587-588}) and folds the triples with {@code (+)}
 * ({@code valueFromList}, {@code :912-916}). The tag {@code cardano-ledger-conway-1.22.1.0} has the
 * same text 19 lines earlier ({@code to :572-692}, {@code from :722-777}).
 *
 * <p>{@code MaryCompactValue.decodeRep} trusted the offsets too, and added the quantities of a
 * repeated row. A rep that no writer produces was decoded into a live output whose asset id came
 * from the quantity and offset words, or from the bytes after the rep, or whose quantity was above
 * {@code 2^64-1}. {@code LedgerSnapshotCodec.decodeAssets}, the other reader of the same bytes,
 * refuses each of these.
 */
final class Regression_p13_compact_value_offsets_and_repeated_rows {

  @TempDir Path dir;

  private static final long WORD64_MAX = -1L; // 2^64 - 1 as stored bits
  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  private static final byte[] POLICY_A = filled(28, 0xA1);
  private static final byte[] POLICY_B = filled(28, 0xB2);
  private static final byte[] DATUM_HASH = filled(32, 0xDD);

  // ---- refused: an offset that leaves regions D and E -------------------------------------------

  /**
   * Three rows and nothing after regions A to C. Every row takes its policy id from offset 0 and
   * its name from offset 4, so the one asset id is made of the quantity and offset words, and the
   * three quantities were added. {@code SnapshotLoader.loadUtxo} returned it as an output.
   */
  @Test
  void aRepThatIsOnlyItsHeaderIsNotLoadedFromASnapshot() throws IOException {
    byte[] rep = rep(new long[] {1, 1, 1}, new int[] {0, 0, 0}, new int[] {4, 4, 4});
    assertEquals(36, rep.length, "regions A to C only");
    Path tables = writeTables(tag0TxOut(value(2_000_000, 3, rep)));

    assertThrows(IllegalStateException.class, () -> SnapshotLoader.loadUtxo(tables));
    assertThrows(
        IllegalStateException.class, () -> SnapshotLoader.forEachUtxo(tables, 0, (i, a, e) -> {}));
  }

  /** One byte before region D: the policy id starts on the last byte of the name-offset word. */
  @Test
  void aPolicyOffsetBeforeRegionDIsRefused() {
    byte[] name = ascii("A");
    byte[] rep = rep(new long[] {7}, new int[] {11}, new int[] {40}, POLICY_A, name);

    assertThrows(IllegalStateException.class, () -> decode(value(1_500_000, 1, rep)));
    assertThrows(IllegalStateException.class, () -> utxoEntry(tag0TxOut(value(1_500_000, 1, rep))));
  }

  /**
   * One byte before region D: the name runs from the last header byte to the rep end, 29 bytes, a
   * legal length. Only the offset tells it is not a name.
   */
  @Test
  void aNameOffsetBeforeRegionDIsRefused() {
    byte[] rep = rep(new long[] {7}, new int[] {12}, new int[] {11}, POLICY_A);

    assertThrows(IllegalStateException.class, () -> decode(value(1_500_000, 1, rep)));
    assertThrows(IllegalStateException.class, () -> utxoEntry(tag0TxOut(value(1_500_000, 1, rep))));
  }

  /**
   * One byte past the last place a policy id fits: its 28th byte is the first byte after the rep.
   * In a tag-1 TxOut that byte belongs to the datum hash, so the output got a policy id that is
   * part datum.
   */
  @Test
  void aPolicyIdThatRunsPastTheRepIsRefused() {
    byte[] rep = rep(new long[] {7}, new int[] {13}, new int[] {40}, POLICY_A);
    assertEquals(40, rep.length);
    byte[] txOut = tag1TxOut(value(1_500_000, 1, rep), DATUM_HASH);

    assertThrows(IllegalStateException.class, () -> utxoEntry(txOut));
    assertThrows(
        IllegalStateException.class,
        () -> MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(txOut), 0));
  }

  /** A name offset past the rep end has no name to read. */
  @Test
  void aNameOffsetPastTheRepIsRefused() {
    byte[] rep = rep(new long[] {7}, new int[] {12}, new int[] {41}, POLICY_A);
    byte[] txOut = tag1TxOut(value(1_500_000, 1, rep), DATUM_HASH);

    assertThrows(IllegalStateException.class, () -> utxoEntry(txOut));
  }

  /**
   * A name of 33 bytes, all of it inside region E. {@code toConwayTxOut} is the conversion the UTxO
   * base store is built with ({@code RawUtxoBootstrap.fromTables}), and it wrote the 33-byte name
   * into the output's bytes.
   */
  @Test
  void anAssetNameLongerThan32BytesIsRefused() {
    byte[] rep = rep(new long[] {7}, new int[] {12}, new int[] {40}, POLICY_A, filled(33, 0x4E));
    byte[] txOut = tag0TxOut(value(1_500_000, 1, rep));

    assertThrows(IllegalStateException.class, () -> decode(value(1_500_000, 1, rep)));
    assertThrows(
        IllegalStateException.class,
        () -> MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(txOut), 0));
  }

  // ---- refused: an asset id written twice -------------------------------------------------------

  /**
   * Two rows with the same policy offset and the same name offset. Their quantities were added: 1
   * and 1 gave an output holding 2, and {@code 2^64-1} and 1 gave {@code 2^64}, a quantity no
   * output can hold, written into the output's bytes as a bignum.
   */
  @Test
  void anAssetIdWrittenTwiceIsRefusedNotAdded() {
    byte[] name = ascii("A");
    int[] samePolicy = {24, 24};
    int[] sameName = {52, 52};

    byte[] small = rep(new long[] {1, 1}, samePolicy, sameName, POLICY_A, name);
    assertThrows(IllegalStateException.class, () -> decode(value(1_500_000, 2, small)));
    assertThrows(
        IllegalStateException.class, () -> utxoEntry(tag0TxOut(value(1_500_000, 2, small))));

    byte[] wide = rep(new long[] {WORD64_MAX, 1}, samePolicy, sameName, POLICY_A, name);
    byte[] wideTxOut = tag0TxOut(value(1_500_000, 2, wide));
    assertThrows(IllegalStateException.class, () -> decode(value(1_500_000, 2, wide)));
    assertThrows(
        IllegalStateException.class,
        () -> MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(wideTxOut), 0));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /**
   * The worked example of {@code Value.hs:491-519}: {@code Snark} and {@code Boojum} under one
   * policy and the empty name under another. Policy offsets 36, 36, 64; name offsets 92, 97 and
   * 103, which is the rep end ({@code scanl (+)} from the start of region E, {@code :699}).
   */
  @Test
  void theWorkedExampleOfTheWriterDecodes() {
    byte[] snark = ascii("Snark");
    byte[] boojum = ascii("Boojum");
    byte[] rep =
        rep(
            new long[] {1, 1, 42},
            new int[] {36, 36, 64},
            new int[] {92, 97, 103},
            POLICY_A,
            POLICY_B,
            snark,
            boojum);
    assertEquals(103, rep.length);

    MultiAsset assets = decode(value(3_000_000, 3, rep)).multiAsset();
    assertEquals(
        Map.of(
            new AssetId(POLICY_A, snark), BigInteger.ONE,
            new AssetId(POLICY_A, boojum), BigInteger.ONE,
            new AssetId(POLICY_B, new byte[0]), BigInteger.valueOf(42)),
        assets.quantities());
  }

  /**
   * A repeated name offset is not a repeated asset id: {@code Value.hs:537-542} names the case, one
   * name under two policies, with region C holding 92, 92, 97. A repeated policy offset under two
   * names is the ordinary shared policy.
   */
  @Test
  void oneNameUnderTwoPoliciesAndOnePolicyOverTwoNamesAreDistinctAssets() {
    byte[] snark = ascii("Snark");
    byte[] boojum = ascii("Boojum");
    byte[] rep =
        rep(
            new long[] {5, 7, 9},
            new int[] {36, 64, 36},
            new int[] {92, 92, 97},
            POLICY_A,
            POLICY_B,
            snark,
            boojum);

    MultiAsset assets = decode(value(3_000_000, 3, rep)).multiAsset();
    assertEquals(
        Map.of(
            new AssetId(POLICY_A, snark), BigInteger.valueOf(5),
            new AssetId(POLICY_B, snark), BigInteger.valueOf(7),
            new AssetId(POLICY_A, boojum), BigInteger.valueOf(9)),
        assets.quantities());
  }

  /**
   * The bounds themselves. A policy id may be the last 28 bytes of the rep with the empty name at
   * the rep end; a name may be 32 bytes; a quantity may be {@code 2^64-1}.
   */
  @Test
  void offsetsOnTheBoundsDecode() {
    byte[] noNames = rep(new long[] {WORD64_MAX}, new int[] {12}, new int[] {40}, POLICY_A);
    assertEquals(40, noNames.length);
    assertEquals(
        Map.of(new AssetId(POLICY_A, new byte[0]), TWO_POW_64.subtract(BigInteger.ONE)),
        decode(value(1_500_000, 1, noNames)).multiAsset().quantities());

    byte[] longest = filled(32, 0x4E);
    byte[] rep = rep(new long[] {3}, new int[] {12}, new int[] {40}, POLICY_A, longest);
    assertEquals(
        Map.of(new AssetId(POLICY_A, longest), BigInteger.valueOf(3)),
        decode(value(1_500_000, 1, rep)).multiAsset().quantities());
  }

  /**
   * The same well-formed value through the snapshot load, in a tag-1 TxOut: the policy id ends
   * where the rep ends and the datum hash that follows stays the datum hash.
   */
  @Test
  void aWellFormedMultiAssetOutputStillLoadsFromASnapshot() throws IOException {
    byte[] name = ascii("A");
    byte[] rep = rep(new long[] {7, 8}, new int[] {24, 24}, new int[] {52, 53}, POLICY_A, name);
    assertEquals(53, rep.length);
    Path tables = writeTables(tag1TxOut(value(2_000_000, 2, rep), DATUM_HASH));

    Map<Transaction.Input, UtxoEntry> utxo = SnapshotLoader.loadUtxo(tables);
    assertEquals(1, utxo.size());
    UtxoEntry entry = utxo.values().iterator().next();
    assertEquals(2_000_000, entry.coin());
    assertEquals(
        Map.of(
            new AssetId(POLICY_A, name), BigInteger.valueOf(7),
            new AssetId(POLICY_A, new byte[0]), BigInteger.valueOf(8)),
        entry.assets().quantities());
    assertArrayEquals(
        DATUM_HASH, entry.datum().hash(), "the bytes after the rep are still the datum hash");
  }

  // ---- builders: MemPack CompactForm (MaryValue), see MaryCompactValue's layout -----------------

  private static Transaction.Value decode(byte[] value) {
    return MaryCompactValue.decodeValue(MemorySegment.ofArray(value), new long[] {0});
  }

  private static UtxoEntry utxoEntry(byte[] txOut) {
    return MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(txOut), 0);
  }

  /**
   * A rep: regions A, B and C from the three arrays (one row per index), then {@code tail}, the
   * bytes of regions D and E, verbatim.
   */
  private static byte[] rep(
      long[] quantities, int[] policyOffsets, int[] nameOffsets, byte[]... tail) {
    int n = quantities.length;
    byte[] header = new byte[12 * n];
    for (int i = 0; i < n; i++) {
      putU64(header, 8 * i, quantities[i]);
      putU16(header, 8 * n + 2 * i, policyOffsets[i]);
      putU16(header, 10 * n + 2 * i, nameOffsets[i]);
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(header);
    for (byte[] part : tail) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  /** A MemPack value: {@code [tag 1][VarLen coin][VarLen n][VarLen repLen][rep]}. */
  private static byte[] value(long coin, int n, byte[] rep) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(1);
    writeVarLen(out, coin);
    writeVarLen(out, n);
    writeVarLen(out, rep.length);
    out.writeBytes(rep);
    return out.toByteArray();
  }

  /** A tag-0 MemPack TxOut: {@code [0][VarLen addrLen][address][value]}. */
  private static byte[] tag0TxOut(byte[] value) {
    return txOut(0, value, new byte[0]);
  }

  /** A tag-1 MemPack TxOut: a tag-0 body, then the 32 raw bytes of the datum hash. */
  private static byte[] tag1TxOut(byte[] value, byte[] datumHash) {
    return txOut(1, value, datumHash);
  }

  private static byte[] txOut(int tag, byte[] value, byte[] appendix) {
    // A testnet enterprise address: header 0x60, then a 28-byte payment key hash.
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0xCD);
    address[0] = 0x60;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(tag);
    writeVarLen(out, address.length);
    out.writeBytes(address);
    out.writeBytes(value);
    out.writeBytes(appendix);
    return out.toByteArray();
  }

  /** A one-entry snapshot {@code tables} file: {@code [ { TxIn : TxOut } ]}. */
  private Path writeTables(byte[] txOut) throws IOException {
    byte[] key = filled(34, 0xAB); // 32-byte tx id, then the big-endian TxIx
    key[32] = 0;
    key[33] = 1;
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(1);
    w.writeBytes(key).writeBytes(txOut);
    Path f = dir.resolve("tvar");
    Files.write(f, w.toByteArray());
    return f;
  }

  private static byte[] filled(int length, int b) {
    byte[] out = new byte[length];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static void putU64(byte[] b, int off, long v) {
    for (int i = 0; i < 8; i++) {
      b[off + i] = (byte) (v >>> (8 * i)); // little-endian, the host order of a real snapshot
    }
  }

  private static void putU16(byte[] b, int off, int v) {
    b[off] = (byte) v;
    b[off + 1] = (byte) (v >>> 8);
  }

  /** MemPack VarLen: base-128, most-significant 7-bit group first, high bit continues. */
  private static void writeVarLen(ByteArrayOutputStream out, long v) {
    List<Integer> groups = new ArrayList<>();
    do {
      groups.add((int) (v & 0x7F));
      v >>>= 7;
    } while (v != 0);
    for (int i = 0; i < groups.size(); i++) {
      int g = groups.get(groups.size() - 1 - i);
      out.write(i < groups.size() - 1 ? (g | 0x80) : g);
    }
  }
}
