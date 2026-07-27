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

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class IndexCodecs {

  static final int OUTPUT_REF_KEY_BYTES = 40;
  static final int POLICY_ID_BYTES = 28;

  private IndexCodecs() {}

  /** The 40-byte sorted key: 32-byte txId followed by the output index as big-endian u64. */
  static byte[] refKey(OutputRef ref) {
    byte[] k = new byte[OUTPUT_REF_KEY_BYTES];
    System.arraycopy(ref.txId(), 0, k, 0, OutputRef.TXID_LEN);
    long ix = ref.index();
    for (int b = 0; b < Long.BYTES; b++) {
      k[OUTPUT_REF_KEY_BYTES - 1 - b] = (byte) (ix >>> (8 * b));
    }
    return k;
  }

  static OutputRef refFromKey(byte[] key) {
    if (key.length != OUTPUT_REF_KEY_BYTES) {
      throw new IllegalArgumentException(
          "output-ref key must be " + OUTPUT_REF_KEY_BYTES + " bytes, got " + key.length);
    }
    return new OutputRef(Arrays.copyOfRange(key, 0, OutputRef.TXID_LEN), readLong(key, 32));
  }

  static byte[] credKey(Credential c) {
    byte[] h = c.hash();
    byte[] k = new byte[h.length + 1];
    k[0] = (byte) (c.isScript() ? 1 : 0);
    System.arraycopy(h, 0, k, 1, h.length);
    return k;
  }

  static byte[] assetKey(AssetId a) {
    byte[] p = a.policyId();
    byte[] n = a.assetName();
    byte[] k = new byte[p.length + n.length];
    System.arraycopy(p, 0, k, 0, p.length);
    System.arraycopy(n, 0, k, p.length, n.length);
    return k;
  }

  static AssetId assetIdFromKey(byte[] key) {
    if (key.length < POLICY_ID_BYTES) {
      throw new IllegalArgumentException(
          "asset key must include a " + POLICY_ID_BYTES + "-byte policy id");
    }
    return new AssetId(
        Arrays.copyOfRange(key, 0, POLICY_ID_BYTES),
        Arrays.copyOfRange(key, POLICY_ID_BYTES, key.length));
  }

  static byte[] slotKey(long slot) {
    return ByteBuffer.allocate(Long.BYTES).putLong(slot).array();
  }

  /** A by-slot output key: {@code slotKey(slot) ‖ refKey(ref)} — sorts by slot then output ref. */
  static byte[] slotRefKey(long slot, OutputRef ref) {
    byte[] rk = refKey(ref);
    return ByteBuffer.allocate(Long.BYTES + rk.length).putLong(slot).put(rk).array();
  }

  /** Recover the output ref from a {@link #slotRefKey} (strip the 8-byte slot prefix). */
  static OutputRef refFromSlotRefKey(byte[] slotRef) {
    return refFromKey(Arrays.copyOfRange(slotRef, Long.BYTES, slotRef.length));
  }

  static long readLong(byte[] b, int off) {
    return ByteBuffer.wrap(b, off, Long.BYTES).getLong();
  }

  /** A block-protocol value: {@code int major ‖ int minor}. */
  static byte[] protoValue(int major, int minor) {
    return ByteBuffer.allocate(2 * Integer.BYTES).putInt(major).putInt(minor).array();
  }

  static int protoMajor(byte[] v) {
    return ByteBuffer.wrap(v).getInt(0);
  }

  static int protoMinor(byte[] v) {
    return ByteBuffer.wrap(v).getInt(Integer.BYTES);
  }

  static byte[] encodeTxRecord(TxRecord r) {
    byte[] hash = r.point().hash();
    return ByteBuffer.allocate(
            Long.BYTES + Integer.BYTES + hash.length + Long.BYTES + Integer.BYTES)
        .putLong(r.point().slot())
        .putInt(hash.length)
        .put(hash)
        .putLong(r.blockNo())
        .putInt(r.blockIndex())
        .array();
  }

  static TxRecord decodeTxRecord(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    long slot = buf.getLong();
    byte[] hash = new byte[buf.getInt()];
    buf.get(hash);
    long blockNo = buf.getLong();
    int blockIndex = buf.getInt();
    return new TxRecord(new IndexPoint(slot, hash), blockNo, blockIndex);
  }

  static byte[] encodeScript(ScriptEntry e) {
    byte[] lang = e.language().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(Integer.BYTES + lang.length + Integer.BYTES + e.bytes().length)
        .putInt(lang.length)
        .put(lang)
        .putInt(e.bytes().length)
        .put(e.bytes())
        .array();
  }

  static ScriptEntry decodeScript(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    byte[] lang = new byte[buf.getInt()];
    buf.get(lang);
    byte[] bytes = new byte[buf.getInt()];
    buf.get(bytes);
    return new ScriptEntry(new String(lang, StandardCharsets.UTF_8), bytes);
  }

  static byte[] encodeMintEvent(QueryIndex.MintEvent e) {
    byte[] tx = e.txId();
    byte[] qty = e.quantity().toByteArray(); // signed two's-complement, round-trips the sign
    return ByteBuffer.allocate(Long.BYTES + Integer.BYTES + tx.length + Integer.BYTES + qty.length)
        .putLong(e.slot())
        .putInt(tx.length)
        .put(tx)
        .putInt(qty.length)
        .put(qty)
        .array();
  }

  static QueryIndex.MintEvent decodeMintEvent(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    long slot = buf.getLong();
    byte[] tx = new byte[buf.getInt()];
    buf.get(tx);
    byte[] qty = new byte[buf.getInt()];
    buf.get(qty);
    return new QueryIndex.MintEvent(slot, tx, new java.math.BigInteger(qty));
  }

  static byte[] encodeAccountUpdate(QueryIndex.AccountUpdate e) {
    byte[] tx = e.txId();
    byte[] target = e.target();
    return ByteBuffer.allocate(
            1 + Long.BYTES + Integer.BYTES + tx.length + Integer.BYTES + target.length)
        .put(e.type())
        .putLong(e.slot())
        .putInt(tx.length)
        .put(tx)
        .putInt(target.length)
        .put(target)
        .array();
  }

  static QueryIndex.AccountUpdate decodeAccountUpdate(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    byte type = buf.get();
    long slot = buf.getLong();
    byte[] tx = new byte[buf.getInt()];
    buf.get(tx);
    byte[] target = new byte[buf.getInt()];
    buf.get(target);
    return new QueryIndex.AccountUpdate(type, slot, tx, target);
  }

  static byte[] encodeMetadata(MetadataEntry e) {
    byte[] id = e.txId().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(Integer.BYTES + id.length + Integer.BYTES + e.bytes().length)
        .putInt(id.length)
        .put(id)
        .putInt(e.bytes().length)
        .put(e.bytes())
        .array();
  }

  static MetadataEntry decodeMetadata(byte[] b) {
    ByteBuffer buf = ByteBuffer.wrap(b);
    byte[] id = new byte[buf.getInt()];
    buf.get(id);
    byte[] bytes = new byte[buf.getInt()];
    buf.get(bytes);
    return new MetadataEntry(new String(id, StandardCharsets.UTF_8), bytes);
  }
}
