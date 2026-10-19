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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The phase-2 soak's carried full-output UTxO, held compactly (NDC-R8, {@code PLUTUS_TEXT_MEMORY}).
 *
 * <p>The replay's measured heap grew linearly with the carried UTxO at 795-935 bytes per entry (a
 * decoded {@link UtxoEntry} owns its own {@code Credential}s and their hash arrays, an {@code
 * Addresses.PaymentAddress.Shelley} with a third copy of the payment credential, the {@code
 * Transaction.Input} key with its cloned 32-byte tx id, and a {@code HashMap.Node}), which at the
 * ~11-12 M entries mainnet carries by Conway does not fit a 10 GB heap. This map keeps one {@code
 * byte[]} per output instead, {@code [txId(32) | index(4, big-endian) | payload]}, in an
 * open-addressing table of those arrays (linear probing, backward-shift deletion, so no tombstones
 * and no per-entry node), and decodes a {@link UtxoEntry} only when something reads it. Only a
 * script-bearing transaction (and the script-integrity judge) reads entries, so decoding is rare;
 * the fold's writes and spends never decode.
 *
 * <p><b>Exactness.</b> {@link #get} returns an entry equal, field for field, to {@link
 * LedgerValidator#entryOf} of the stored output. The payload holds the output's raw address, coin,
 * multi-asset quantities and datum. The payment credential, the stake credential and the
 * discriminated payment address are pure functions of the raw address ({@link Addresses}),
 * recomputed by the same functions {@code entryOf} calls, so nothing derived is stored. An output
 * the compact form cannot represent exactly (a reference script or its hash or size, a missing
 * address, a tx id that is not 32 bytes, an index outside a non-negative int) is kept as the full
 * {@link UtxoEntry} in a small side map; those are a few per cent of outputs. A key is in at most
 * one of the two.
 *
 * <p><b>Threading.</b> Fold thread only, like the soak's other mutable state. Phase-2 worker
 * threads never see this map: they read the frozen per-transaction snapshot.
 *
 * <p>This is a harness structure ({@code replay} package); the ledger decoders, the costing and the
 * evaluation paths are untouched.
 */
final class CompactUtxoMap extends AbstractMap<Transaction.Input, UtxoEntry> {

  private static final int TXID_LEN = 32;
  private static final int HEADER = TXID_LEN + 4;
  private static final int INITIAL_CAPACITY = 1 << 12;
  private static final int MAX_CAPACITY = 1 << 30;

  // payload flags
  private static final int F_ASSETS = 1;
  private static final int F_DATUM = 2;
  private static final int F_DATUM_HASH = 4;
  private static final int F_DATUM_INLINE = 8;

  /** Open-addressing table of {@code [txId|index|payload]} arrays; length is a power of two. */
  private byte[][] table = new byte[INITIAL_CAPACITY][];

  private int compactCount;

  /** Outputs the compact form cannot represent (reference scripts etc.), and {@link #put}s. */
  private final Map<Transaction.Input, UtxoEntry> overflow = new HashMap<>();

  /** Verify every compact encoding by decoding it back and comparing (default off; test aid). */
  private final boolean verify;

  CompactUtxoMap() {
    this(Boolean.getBoolean("cardano.bean.replay.compactVerify"));
  }

  CompactUtxoMap(boolean verify) {
    this.verify = verify;
  }

  // ── Map surface (Overlay base: get / containsKey / size) ─────────────────

  @Override
  public int size() {
    return compactCount + overflow.size();
  }

  /** How many entries are held in the compact form (the rest are in the side map). */
  int compactSize() {
    return compactCount;
  }

  /** How many entries are held as full {@link UtxoEntry} objects. */
  int overflowSize() {
    return overflow.size();
  }

  /** The bytes of the retained compact arrays plus the table (an estimate for the heap probe). */
  long compactBytesEstimate() {
    long bytes = 16L + (long) table.length * 4;
    for (byte[] e : table) {
      if (e != null) {
        bytes += (16L + e.length + 7) & ~7L;
      }
    }
    return bytes;
  }

  @Override
  public UtxoEntry get(Object key) {
    if (!(key instanceof Transaction.Input in)) {
      return null;
    }
    byte[] e = findCompact(in);
    if (e != null) {
      return decode(e);
    }
    return overflow.isEmpty() ? null : overflow.get(in);
  }

  @Override
  public boolean containsKey(Object key) {
    if (!(key instanceof Transaction.Input in)) {
      return false;
    }
    return findCompact(in) != null || (!overflow.isEmpty() && overflow.containsKey(in));
  }

  /**
   * Store a full entry for {@code key} (tests, seeds): kept as the object, in the side map. Returns
   * the prior entry, decoded when it was compact.
   */
  @Override
  public UtxoEntry put(Transaction.Input key, UtxoEntry value) {
    UtxoEntry prior = get(key);
    removeCompact(key);
    overflow.put(key, value);
    return prior;
  }

  @Override
  public UtxoEntry remove(Object key) {
    if (!(key instanceof Transaction.Input in)) {
      return null;
    }
    UtxoEntry prior = get(in);
    discard(in);
    return prior;
  }

  @Override
  public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
    throw new UnsupportedOperationException(
        "CompactUtxoMap is not iterable — use get/containsKey/put/remove");
  }

  @Override
  public String toString() {
    return "CompactUtxoMap[compact=" + compactCount + ", overflow=" + overflow.size() + "]";
  }

  // ── the fold's hot paths: no decode ───────────────────────────────────────

  /**
   * Store {@code out} at {@code in}: compactly when it is exactly representable, else as the
   * decoded entry. Replaces any prior entry at {@code in}. Never decodes the prior entry.
   */
  void putOutput(Transaction.Input in, Transaction.Output out) {
    byte[] e = encode(in, out);
    if (e == null) {
      removeCompact(in);
      overflow.put(in, LedgerValidator.entryOf(out));
      return;
    }
    if (verify) {
      verifyRoundTrip(e, out);
    }
    if (!overflow.isEmpty()) {
      overflow.remove(in);
    }
    insertCompact(e);
  }

  /** Remove {@code in} without decoding what it held; true when something was removed. */
  boolean discard(Transaction.Input in) {
    boolean removed = removeCompact(in);
    if (!overflow.isEmpty() && overflow.remove(in) != null) {
      removed = true;
    }
    return removed;
  }

  // ── table ─────────────────────────────────────────────────────────────────

  private static boolean compactKey(Transaction.Input in) {
    return in.index() >= 0 && in.index() <= Integer.MAX_VALUE;
  }

  private static int hash(byte[] txId, int index) {
    long h = 0;
    for (int i = 0; i < 8; i++) {
      h = (h << 8) | (txId[i] & 0xffL);
    }
    h ^= index * 0x9E3779B97F4A7C15L;
    h ^= h >>> 33;
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    return (int) h;
  }

  private static int hashOf(byte[] e) {
    int index =
        ((e[TXID_LEN] & 0xff) << 24)
            | ((e[TXID_LEN + 1] & 0xff) << 16)
            | ((e[TXID_LEN + 2] & 0xff) << 8)
            | (e[TXID_LEN + 3] & 0xff);
    return hash(e, index);
  }

  private static boolean matches(byte[] e, byte[] txId, int index) {
    return e[TXID_LEN] == (byte) (index >>> 24)
        && e[TXID_LEN + 1] == (byte) (index >>> 16)
        && e[TXID_LEN + 2] == (byte) (index >>> 8)
        && e[TXID_LEN + 3] == (byte) index
        && Arrays.equals(e, 0, TXID_LEN, txId, 0, TXID_LEN);
  }

  private byte[] findCompact(Transaction.Input in) {
    if (!compactKey(in)) {
      return null;
    }
    byte[] txId = in.txId();
    if (txId.length != TXID_LEN) {
      return null;
    }
    int index = (int) in.index();
    int mask = table.length - 1;
    for (int i = hash(txId, index) & mask; ; i = (i + 1) & mask) {
      byte[] e = table[i];
      if (e == null) {
        return null;
      }
      if (matches(e, txId, index)) {
        return e;
      }
    }
  }

  private void insertCompact(byte[] entry) {
    if ((compactCount + 1) * 10L > table.length * 7L) {
      grow();
    }
    int mask = table.length - 1;
    for (int i = hashOf(entry) & mask; ; i = (i + 1) & mask) {
      byte[] e = table[i];
      if (e == null) {
        table[i] = entry;
        compactCount++;
        return;
      }
      if (Arrays.equals(e, 0, HEADER, entry, 0, HEADER)) {
        table[i] = entry; // replace
        return;
      }
    }
  }

  private boolean removeCompact(Transaction.Input in) {
    if (compactCount == 0 || !compactKey(in)) {
      return false;
    }
    byte[] txId = in.txId();
    if (txId.length != TXID_LEN) {
      return false;
    }
    int index = (int) in.index();
    int mask = table.length - 1;
    int i = hash(txId, index) & mask;
    while (true) {
      byte[] e = table[i];
      if (e == null) {
        return false;
      }
      if (matches(e, txId, index)) {
        break;
      }
      i = (i + 1) & mask;
    }
    // Backward-shift deletion: pull later probe-chain members into the hole when their home slot
    // does not lie cyclically in (hole, j], so every remaining entry stays reachable.
    int hole = i;
    int j = i;
    while (true) {
      j = (j + 1) & mask;
      byte[] e = table[j];
      if (e == null) {
        break;
      }
      int home = hashOf(e) & mask;
      boolean homeInGap = hole <= j ? (hole < home && home <= j) : (hole < home || home <= j);
      if (!homeInGap) {
        table[hole] = e;
        hole = j;
      }
    }
    table[hole] = null;
    compactCount--;
    return true;
  }

  private void grow() {
    if (table.length >= MAX_CAPACITY) {
      throw new IllegalStateException("CompactUtxoMap is full at " + compactCount + " entries");
    }
    byte[][] old = table;
    byte[][] next = new byte[old.length << 1][];
    int mask = next.length - 1;
    for (byte[] e : old) {
      if (e == null) {
        continue;
      }
      int i = hashOf(e) & mask;
      while (next[i] != null) {
        i = (i + 1) & mask;
      }
      next[i] = e;
    }
    table = next;
  }

  // ── payload codec ─────────────────────────────────────────────────────────

  /**
   * The compact array for {@code out} at {@code in}, or null when it is not exactly representable.
   */
  static byte[] encode(Transaction.Input in, Transaction.Output out) {
    if (!compactKey(in)
        || out.address() == null
        || out.referenceScript() != null
        || out.referenceNativeScript() != null
        || out.referenceScriptHash() != null
        || out.refScriptSize() != 0) {
      return null;
    }
    byte[] txId = in.txId();
    if (txId.length != TXID_LEN) {
      return null;
    }
    byte[] address = out.address();
    Transaction.Output.OutputDatum datum = out.datum();
    MultiAsset assets = out.value().multiAsset();
    boolean hasAssets = assets != null && !assets.isEmpty();
    int flags = hasAssets ? F_ASSETS : 0;
    byte[] datumHash = null;
    byte[] datumInline = null;
    if (datum != null) {
      flags |= F_DATUM;
      datumHash = datum.hash();
      datumInline = datum.inline();
      if (datumHash != null) {
        flags |= F_DATUM_HASH;
      }
      if (datumInline != null) {
        flags |= F_DATUM_INLINE;
      }
    }
    ByteArrayOutputStream bos = new ByteArrayOutputStream(HEADER + 16 + address.length);
    bos.write(txId, 0, TXID_LEN);
    int index = (int) in.index();
    bos.write(index >>> 24);
    bos.write(index >>> 16);
    bos.write(index >>> 8);
    bos.write(index);
    bos.write(flags);
    varint(bos, out.value().coin());
    varint(bos, address.length);
    bos.write(address, 0, address.length);
    if (hasAssets) {
      varint(bos, assets.quantities().size());
      for (Map.Entry<AssetId, BigInteger> q : assets.quantities().entrySet()) {
        byte[] policy = q.getKey().policyId();
        byte[] name = q.getKey().assetName();
        byte[] amount = q.getValue().toByteArray();
        varint(bos, policy.length);
        bos.write(policy, 0, policy.length);
        varint(bos, name.length);
        bos.write(name, 0, name.length);
        varint(bos, amount.length);
        bos.write(amount, 0, amount.length);
      }
    }
    if (datumHash != null) {
      varint(bos, datumHash.length);
      bos.write(datumHash, 0, datumHash.length);
    }
    if (datumInline != null) {
      varint(bos, datumInline.length);
      bos.write(datumInline, 0, datumInline.length);
    }
    return bos.toByteArray();
  }

  /** Decode a compact array to the entry {@link LedgerValidator#entryOf} would have built. */
  static UtxoEntry decode(byte[] e) {
    int[] pos = {HEADER};
    int flags = e[pos[0]++] & 0xff;
    long coin = readVarint(e, pos);
    byte[] address = readBytes(e, pos);
    MultiAsset assets = MultiAsset.EMPTY;
    if ((flags & F_ASSETS) != 0) {
      int n = (int) readVarint(e, pos);
      Map<AssetId, BigInteger> quantities = HashMap.newHashMap(n);
      for (int i = 0; i < n; i++) {
        byte[] policy = readBytes(e, pos);
        byte[] name = readBytes(e, pos);
        byte[] amount = readBytes(e, pos);
        quantities.put(new AssetId(policy, name), new BigInteger(amount));
      }
      assets = new MultiAsset(quantities);
    }
    Transaction.Output.OutputDatum datum = null;
    if ((flags & F_DATUM) != 0) {
      byte[] hash = (flags & F_DATUM_HASH) != 0 ? readBytes(e, pos) : null;
      byte[] inline = (flags & F_DATUM_INLINE) != 0 ? readBytes(e, pos) : null;
      datum = new Transaction.Output.OutputDatum(hash, inline);
    }
    return new UtxoEntry(
        coin,
        Addresses.paymentCredentialOf(address),
        Addresses.stakeCredentialOf(address),
        assets,
        null,
        null,
        null,
        datum,
        0,
        Addresses.decodePaymentAddress(address));
  }

  private static void varint(ByteArrayOutputStream bos, long v) {
    while ((v & ~0x7fL) != 0) {
      bos.write((int) ((v & 0x7f) | 0x80));
      v >>>= 7;
    }
    bos.write((int) v);
  }

  private static long readVarint(byte[] b, int[] pos) {
    long v = 0;
    int shift = 0;
    while (true) {
      int x = b[pos[0]++] & 0xff;
      v |= (long) (x & 0x7f) << shift;
      if ((x & 0x80) == 0) {
        return v;
      }
      shift += 7;
    }
  }

  private static byte[] readBytes(byte[] b, int[] pos) {
    int n = (int) readVarint(b, pos);
    byte[] r = Arrays.copyOfRange(b, pos[0], pos[0] + n);
    pos[0] += n;
    return r;
  }

  // ── verification (default off) ────────────────────────────────────────────

  private static void verifyRoundTrip(byte[] compact, Transaction.Output out) {
    UtxoEntry want = LedgerValidator.entryOf(out);
    UtxoEntry got = decode(compact);
    if (!sameEntry(want, got)) {
      throw new IllegalStateException(
          "CompactUtxoMap round trip differs: want " + want + " got " + got);
    }
  }

  /** Field-for-field equality of two entries (the records compare their byte[] by reference). */
  static boolean sameEntry(UtxoEntry a, UtxoEntry b) {
    return a.coin() == b.coin()
        && java.util.Objects.equals(a.paymentCredential(), b.paymentCredential())
        && java.util.Objects.equals(a.stakingCredential(), b.stakingCredential())
        && a.assets().equals(b.assets())
        && a.referenceScript() == null
        && b.referenceScript() == null
        && a.referenceNativeScript() == null
        && b.referenceNativeScript() == null
        && Arrays.equals(a.referenceScriptHash(), b.referenceScriptHash())
        && sameDatum(a.datum(), b.datum())
        && a.refScriptSize() == b.refScriptSize()
        && samePaymentAddress(a.paymentAddress(), b.paymentAddress());
  }

  private static boolean sameDatum(
      Transaction.Output.OutputDatum a, Transaction.Output.OutputDatum b) {
    if (a == null || b == null) {
      return a == b;
    }
    return Arrays.equals(a.hash(), b.hash()) && Arrays.equals(a.inline(), b.inline());
  }

  private static boolean samePaymentAddress(
      Addresses.PaymentAddress a, Addresses.PaymentAddress b) {
    if (a instanceof Addresses.PaymentAddress.Bootstrap x
        && b instanceof Addresses.PaymentAddress.Bootstrap y) {
      return Arrays.equals(x.root(), y.root())
          && Arrays.equals(x.attributesCbor(), y.attributesCbor())
          && x.addressType() == y.addressType()
          && x.networkId() == y.networkId();
    }
    if (a instanceof Addresses.PaymentAddress.Malformed x
        && b instanceof Addresses.PaymentAddress.Malformed y) {
      return Arrays.equals(x.raw(), y.raw()) && x.reason().equals(y.reason());
    }
    return a.equals(b);
  }
}
