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
import com.zw3rk.bean.ledger.conway.MaryCompactValue;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-SNAP — the bootstrap MemPack decode must fail closed on bytes the reference decoder rejects,
 * instead of producing a plausible but wrong UTxO.
 *
 * <p>The reference, read from source (not recalled):
 *
 * <ul>
 *   <li><b>TxIn key</b> — ouroboros-consensus {@code BigEndianTxIn} ({@code
 *       Shelley/Ledger/Ledger.hs}) packs the tx id as {@code PackedBytes32} (32 raw bytes,
 *       cardano-crypto-class {@code PackedBytes.hs}) and then the {@code Word16} {@code TxIx}
 *       byte-swapped to big-endian. The table codec unpacks with {@code unpackMonadFail}, which
 *       fails on too few bytes and on any byte left over, so a key is exactly 34 bytes. A real
 *       preview snapshot (Mithril ancillary e1431, cardano-node 11.1.2, 3,196,082 entries) agrees:
 *       every key is 34 bytes and the largest {@code TxIx} is 432.
 *   <li><b>Coin</b> — {@code VarLen Word64} (mempack {@code unpack7BitVarLenLast 0b11111110}): at
 *       most 10 bytes, and the first byte of a 10-byte form may carry only one data bit.
 *   <li><b>Asset count</b> — {@code VarLen Word32} (at most 5 bytes, first-byte mask {@code
 *       0b11110000}).
 * </ul>
 *
 * <p>The old decoder zero-padded a short key into a real-looking tx id, folded extra key bytes into
 * the index, let a VarLen wrap silently, and cast a 2^31 asset count to a negative {@code int} so
 * the native assets vanished. None of these shapes occur in the real snapshot scanned above, so a
 * well-formed snapshot decodes the same before and after. The fix closes only the fail-open path.
 */
final class Regression_l_snap_mempack_decode_fails_closed {

  @TempDir Path dir;

  private static final HexFormat HEX = HexFormat.of();

  /** A real tag-0 enterprise ada-only preview TxOut (as in {@code SnapshotLoaderForEachTest}). */
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  private Path writeTables(byte[] key, byte[] value) throws IOException {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(1);
    w.writeBytes(key).writeBytes(value);
    Path f = dir.resolve("tvar");
    Files.write(f, w.toByteArray());
    return f;
  }

  private static byte[] key(int length) {
    byte[] k = new byte[length];
    Arrays.fill(k, 0, Math.min(32, length), (byte) 0xAB);
    return k;
  }

  // ---- TxIn key -------------------------------------------------------------------------------

  @Test
  void aOneByteKeyIsRejectedNotZeroPaddedIntoATxId() throws IOException {
    Path f = writeTables(new byte[] {0x07}, TAG0);
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadUtxo(f));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.forEachUtxo(f, 0, (i, a, e) -> {}));
  }

  @Test
  void aBareTxIdWithNoIndexIsRejected() throws IOException {
    Path f = writeTables(key(32), TAG0);
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadUtxo(f));
  }

  @Test
  void anOverlongKeyIsRejectedNotFoldedIntoTheIndex() throws IOException {
    for (int length : new int[] {35, 41}) {
      Path f = writeTables(key(length), TAG0);
      assertThrows(
          RuntimeException.class, () -> SnapshotLoader.loadUtxo(f), "key of " + length + " bytes");
    }
  }

  @Test
  void theReferenceKeyShapeDecodesItsBigEndianTxIx() throws IOException {
    byte[] k = key(34);
    k[32] = 0x01;
    k[33] = (byte) 0xB0; // 432, the largest TxIx in the real preview scan
    Map<Transaction.Input, UtxoEntry> utxo = SnapshotLoader.loadUtxo(writeTables(k, TAG0));
    assertEquals(1, utxo.size());
    Transaction.Input in = utxo.keySet().iterator().next();
    assertEquals(432, in.index());
    assertArrayEquals(Arrays.copyOf(k, 32), in.txId(), "the tx id is the first 32 bytes");
  }

  // ---- CompactValue VarLen --------------------------------------------------------------------

  private static Transaction.Value decode(String hex) {
    return MaryCompactValue.decodeValue(MemorySegment.ofArray(HEX.parseHex(hex)), new long[] {0});
  }

  @Test
  void aTenByteCoinWithMoreThanSixtyFourBitsIsRejected() {
    // 0x82 as the first of ten bytes carries a 65th bit: mempack fails "Unexpected bits".
    assertThrows(IllegalStateException.class, () -> decode("00" + "82808080808080808000"));
  }

  @Test
  void anElevenByteCoinIsRejected() {
    assertThrows(IllegalStateException.class, () -> decode("00" + "8080808080808080808001"));
  }

  @Test
  void aCoinWithTheWord64HighBitIsRejectedNotReadAsNegative() {
    // 2^63 and 2^64-1 are legal Word64 VarLens, but they exceed any lovelace amount (max supply
    // 45e15) and do not fit the signed long the ledger carries: reject, never go negative.
    assertThrows(IllegalStateException.class, () -> decode("00" + "81808080808080808000"));
    assertThrows(IllegalStateException.class, () -> decode("00" + "81ffffffffffffffff7f"));
  }

  @Test
  void theLargestSignedCoinStillDecodes() {
    // 2^63 - 1 as a 9-byte VarLen: the positive control for the bound above.
    assertEquals(Long.MAX_VALUE, decode("00" + "ffffffffffffffff7f").coin());
  }

  @Test
  void anAssetCountOfTwoToTheThirtyOneIsRejectedNotDecodedAsAdaOnly() {
    // tag 1, coin 1, count = 2^31 (VarLen 88 80 80 80 00), rep length 0.
    assertThrows(IllegalStateException.class, () -> decode("01" + "01" + "8880808000" + "00"));
  }

  @Test
  void anAssetCountBeyondWord32IsRejected() {
    // count = 2^32 needs 33 bits: a first byte of 0x90 in a 5-byte form is outside the Word32 mask.
    assertThrows(IllegalStateException.class, () -> decode("01" + "01" + "9080808000" + "00"));
  }

  @Test
  void anAssetCountTheRepCannotHoldIsRejected() {
    // count 1 needs 12 header bytes; the rep is empty, and trailing bytes must not be read as it.
    assertThrows(
        IllegalStateException.class, () -> decode("01" + "01" + "01" + "00" + "00".repeat(48)));
  }

  // ---- pots -----------------------------------------------------------------------------------

  private static final byte[] UINT_2_63 = HEX.parseHex("1b8000000000000000");

  /** A minimal state whose NewEpochState carries {@code [treasury, reserves]} and {@code ssFee}. */
  private static byte[] stateWithPots(byte[] treasury, byte[] reserves, byte[] fee) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1) // [1, inner]
        .writeArrayHeader(1) // inner = [ledgerState]
        .writeArrayHeader(1) // telescope = [current era]
        .writeArrayHeader(2) // [bound, versioned]
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(2) // [2, shelleyLedgerState]
        .writeArrayHeader(2)
        .writeUInt(0) // [tip, NewEpochState]
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // nesEL, nesBprev, nesBcur
        .writeArrayHeader(3) // EpochState
        .writeArrayHeader(2)
        .writeEncoded(treasury)
        .writeEncoded(reserves)
        .writeUInt(0) // LedgerState (skipped)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // mark, set, go
        .writeEncoded(fee)
        .toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  @Test
  void potsAboveTheSignedRangeAreRejectedAtLoad() {
    assertThrows(
        IllegalStateException.class,
        () -> SnapshotLoader.loadPots(stateWithPots(UINT_2_63, uint(1), uint(1))));
    assertThrows(
        IllegalStateException.class,
        () -> SnapshotLoader.loadPots(stateWithPots(uint(1), UINT_2_63, uint(1))));
    assertThrows(
        IllegalStateException.class,
        () -> SnapshotLoader.loadPots(stateWithPots(uint(1), uint(1), UINT_2_63)));
  }

  @Test
  void wellFormedPotsStillLoad() {
    assertEquals(
        new Pots(7, 8, 9), SnapshotLoader.loadPots(stateWithPots(uint(7), uint(8), uint(9))));
  }
}
