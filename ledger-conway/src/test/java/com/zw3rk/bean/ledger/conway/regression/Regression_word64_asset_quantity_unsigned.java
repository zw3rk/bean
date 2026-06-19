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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.MaryCompactValue;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a native-asset output quantity in {@code (2^63-1, 2^64-1]} disabled the live
 * ledger-state tracker on the snapshot scan, stopping all block production.
 *
 * <p><b>Symptom (Preview, 2026-06-18).</b> Seeding the tracker from the dl1333 snapshot ({@code
 * FullNodeMain.buildLedgerStateTracker} → {@code SnapshotUtxo.forEachLiveOutput}) threw {@code
 * IllegalStateException: output asset amount must be >= 1 (positive_coin), was
 * -4611684500000000002}. That exception was caught and the whole tracker disabled ("live
 * ledger-state tracker disabled: …"), so the producer had no live σ / leadership schedule and
 * forged nothing.
 *
 * <p><b>Root cause.</b> The on-disk MemPack {@code CompactForm (MaryValue)} stores region-A asset
 * quantities as {@code Word64} — the full <em>unsigned</em> 64-bit range (cardano-ledger {@code
 * Cardano.Ledger.Mary.Value}: "A sequence of Word64s representing asset quantities", in range when
 * {@code 0 <= x <= 2^64-1}). {@code MaryCompactValue.decodeRep} read the word as a <em>signed</em>
 * {@code long} and wrapped it with {@code BigInteger.valueOf}, so a quantity with the high bit set
 * (here {@code 13835059573709551614}) decoded to the negative {@code -4611684500000000002}. The
 * snapshot scan re-encodes every output to Conway CBOR ({@code MemPackTxOut.toConwayTxOut}); the
 * canonical {@code CborWriter.writeInteger} then wrote that negative as a CBOR negative integer,
 * which {@code ConwayTx.decodeTxOutEntry} rejects under the Conway {@code positive_coin} rule.
 *
 * <p>The bug was latent for a while: the previous {@code writeMultiAsset} encoder used {@code
 * writeUInt(amount.longValue())}, whose two's-complement bits round-tripped the negative straight
 * back to the same large positive on read — masking the wrong decode until the encoder was made
 * canonical (commit a238a2f6).
 *
 * <p>This walks the exact production path — {@code MemPackTxOut.toConwayTxOut} (which decodes the
 * MemPack value then re-encodes it canonically) → {@code ConwayTx.decodeTxOutEntry} (the throw
 * site) — over a tag-0 TxOut carrying the offending quantity. It fails with the original {@code
 * positive_coin} exception before the {@code unsignedWord64} fix.
 */
final class Regression_word64_asset_quantity_unsigned {

  /** The exact Preview bit pattern that threw: a Word64 whose signed reading is negative. */
  private static final long STORED_BITS = -4611684500000000002L;

  private static final BigInteger EXPECTED =
      BigInteger.valueOf(STORED_BITS).add(BigInteger.ONE.shiftLeft(64)); // 13835059573709551614

  @Test
  void largeWord64OutputQuantitySurvivesTheSnapshotScan() {
    byte[] policy = new byte[28];
    Arrays.fill(policy, (byte) 0xAB);
    byte[] name = {0x42}; // "B"
    // A minimal enterprise (key-hash) address: header 0x60 (testnet) ‖ 28-byte payment key hash.
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0xCD);

    byte[] memPackTxOut = memPackTag0TxOut(address, 3_000_000L, policy, name, STORED_BITS);
    MemorySegment seg = MemorySegment.ofArray(memPackTxOut);

    // 1) The direct decode: MaryCompactValue must read the Word64 as its exact unsigned magnitude,
    //    not a negative. (Before the fix this already produces -4611684500000000002.)
    long[] pos = {0};
    pos[0] = 1 + 1 + address.length; // skip tag(0) + VarLen addrLen(29 < 128 → 1 byte) + address
    Transaction.Value value = MaryCompactValue.decodeValue(seg, pos);
    BigInteger direct = value.multiAsset().quantities().get(new AssetId(policy, name));
    assertEquals(EXPECTED, direct, "Word64 quantity decodes to its exact unsigned magnitude");
    assertTrue(direct.signum() > 0, "a Word64 output quantity is never decoded as negative");

    // 2) The full production path: re-encode to canonical Conway CBOR, then decode the TxOut the
    //    way the live snapshot scan does — this is the call that threw `positive_coin` and disabled
    //    the tracker. It must not throw, and the quantity must be preserved byte-exact.
    UtxoEntry entry =
        assertDoesNotThrow(
            () -> ConwayTx.decodeTxOutEntry(MemPackTxOut.toConwayTxOut(seg, 0)),
            "a large-but-legal Word64 output quantity must not trip the positive_coin check");
    assertEquals(
        EXPECTED,
        entry.assets().quantities().get(new AssetId(policy, name)),
        "the quantity is preserved across the MemPack → Conway round trip");
  }

  // --- MemPack CompactForm(MaryValue) builders (see MaryCompactValue's layout doc) ---------------

  /** A tag-0 MemPack TxOut: {@code [0][VarLen addrLen][address][value]} (no datum / script). */
  private static byte[] memPackTag0TxOut(
      byte[] address, long coin, byte[] policy, byte[] name, long quantityBits) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0); // MemPack TxOut tag 0
    writeVarLen(out, address.length);
    out.writeBytes(address);
    out.writeBytes(memPackMultiAssetValue(coin, policy, name, quantityBits));
    return out.toByteArray();
  }

  /** A MemPack value: {@code [tag 1][VarLen coin][VarLen n][VarLen repLen][rep]} with one asset. */
  private static byte[] memPackMultiAssetValue(
      long coin, byte[] policy, byte[] name, long quantityBits) {
    int n = 1;
    int repLen = 12 * n + policy.length + name.length;
    byte[] rep = new byte[repLen];
    putU64(rep, 0, quantityBits); // region A: the Word64 quantity under test
    putU16(rep, 8 * n, 12 * n); // region B: policy at region D start
    putU16(rep, 10 * n, 12 * n + policy.length); // region C: name after the policy
    System.arraycopy(policy, 0, rep, 12 * n, policy.length);
    System.arraycopy(name, 0, rep, 12 * n + policy.length, name.length);

    ByteArrayOutputStream blob = new ByteArrayOutputStream();
    blob.write(1); // value tag: multi-asset
    writeVarLen(blob, coin);
    writeVarLen(blob, n);
    writeVarLen(blob, repLen);
    blob.writeBytes(rep);
    return blob.toByteArray();
  }

  private static void putU64(byte[] b, int off, long v) {
    for (int i = 0; i < 8; i++) {
      b[off + i] = (byte) (v >>> (8 * i)); // little-endian (host order for real snapshots)
    }
  }

  private static void putU16(byte[] b, int off, int v) {
    b[off] = (byte) v;
    b[off + 1] = (byte) (v >>> 8);
  }

  /** MemPack VarLen: base-128, most-significant 7-bit group first, high bit continues. */
  private static void writeVarLen(ByteArrayOutputStream out, long v) {
    java.util.List<Integer> groups = new java.util.ArrayList<>();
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
