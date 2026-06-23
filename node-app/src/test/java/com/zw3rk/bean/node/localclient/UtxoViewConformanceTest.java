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
package com.zw3rk.bean.node.localclient;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The anti-bitrot guard for the two coexisting live-UTxO paths (the {@code --lsm-utxo} flag): the
 * proven heap overlay {@link SnapshotUtxo} and the off-heap {@link SnapshotUtxoLsm} must answer
 * {@code GetUTxOByTxIn} / {@code GetUTxOByAddress} with the <b>same set of UTxOs</b> through the
 * same snapshot base, applied block, and rollback. (The CBOR map's entry <i>order</i> is an
 * implementation detail the live byte-exact soak pins for whichever path is wired; here we compare
 * the logical {@code (txin → txout)} maps.) Any logic change that drifts one path from the other
 * fails this test.
 */
final class UtxoViewConformanceTest {

  private static final HexFormat HEX = HexFormat.of();
  // Real MemPack TxOuts captured from a Preview snapshot: a tag-0 enterprise and a tag-2 base
  // output.
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  /** A two-entry {@code tables} file: {@code array(1)} wrapping {MemPack TxIn => MemPack TxOut}. */
  private static Path writeTables(Path dir) throws Exception {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(TAG0);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn(int fill, int ix) {
    byte[] key = new byte[34]; // 32-byte tx id + 2-byte big-endian index
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  @Test
  void bothViewsAgreeThroughApplyAndRollback(@TempDir Path dir) throws Exception {
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), 0);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), 0);
    byte[] tag0Addr = MemPackTxOut.addressOf(MemorySegment.ofArray(TAG0), 0);

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txid(0xAA), 0, tag0Conway),
                        new RawUtxoStore.Entry(txid(0xBB), 1, tag2Conway))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxo proven = new SnapshotUtxo(tables, 0, dir.resolve("ov-proven"), basePoint);
      proven.attachBaseStore(base);
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(tables, 0, base, overlay, basePoint, 2160, null);

      byte[] newAddr = enterpriseAddr(0xCC);
      byte[] newTxOut = conwayTxOut(newAddr, 1_000_000);
      ConwayBlockBody block = spendAndCreate(txid(0xAA), newTxOut);
      byte[] newTxId = ConwayTx.txId(block.transactions().get(0).bodyBytes());

      // Queries that span base hits, a spend, a fresh output, an absent key, and two addresses.
      byte[] txInQ = txInSet(txid(0xAA), 0, txid(0xBB), 1, newTxId, 0, new byte[32], 9);
      byte[] addrQ0 = addrSet(tag0Addr);
      byte[] addrQc = addrSet(newAddr);

      assertSameViews(proven, lsm, txInQ, addrQ0, addrQc, "before apply");

      proven.apply(new LedgerPoint(100, new byte[] {1}), block);
      lsm.apply(new LedgerPoint(100, new byte[] {1}), block);
      assertSameViews(proven, lsm, txInQ, addrQ0, addrQc, "after apply");

      proven.rollbackTo(basePoint);
      lsm.rollbackTo(basePoint);
      assertSameViews(proven, lsm, txInQ, addrQ0, addrQc, "after rollback");
    }
  }

  private static void assertSameViews(
      SnapshotUtxo a, SnapshotUtxoLsm b, byte[] txInQ, byte[] addrQ0, byte[] addrQc, String when) {
    assertEquals(map(a.byTxIn(txInQ)), map(b.byTxIn(txInQ)), "byTxIn diverged " + when);
    assertEquals(
        map(a.byAddress(addrQ0)), map(b.byAddress(addrQ0)), "byAddress(addr0) diverged " + when);
    assertEquals(
        map(a.byAddress(addrQc)), map(b.byAddress(addrQc)), "byAddress(addrCC) diverged " + when);
    // The validation view (liveView) must agree input-by-input — same presence, same coin — so a
    // tx the mempool/BlockValidator accepts over one path is accepted over the other.
    for (Transaction.Input in : decodeInputs(txInQ)) {
      UtxoEntry ea = a.liveView().get(in);
      UtxoEntry eb = b.liveView().get(in);
      assertEquals(ea == null, eb == null, "liveView presence diverged for " + in + " " + when);
      if (ea != null) {
        assertEquals(ea.coin(), eb.coin(), "liveView coin diverged " + when);
      }
    }
    // The stake-seed view (forEachLiveOutput) must enumerate the same live (input -> coin) set.
    assertEquals(liveOutputs(a), liveOutputs(b), "forEachLiveOutput diverged " + when);
  }

  /** The live (input -> ada coin) set as enumerated by {@code forEachLiveOutput}. */
  private static Map<String, Long> liveOutputs(LiveUtxo u) {
    Map<String, Long> m = new TreeMap<>();
    u.forEachLiveOutput(
        (in, addr, coin) -> m.put(HEX.formatHex(in.txId()) + "#" + in.index(), coin));
    return m;
  }

  /** Decode a {@code Set TxIn} (optional tag 258) of {@code [txid, ix]} pairs. */
  private static List<Transaction.Input> decodeInputs(byte[] txInSetCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(txInSetCbor));
    if (r.peekMajorType() == 6) {
      r.readTag();
    }
    long n = r.readArrayHeader();
    List<Transaction.Input> ins = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      byte[] txid = r.readByteString().toArray(JAVA_BYTE);
      ins.add(new Transaction.Input(txid, r.readUInt()));
    }
    return ins;
  }

  /** Parse a {@code { [txid, ix] => txOut }} CBOR map into an order-independent logical map. */
  private static Map<String, String> map(byte[] utxoMapCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(utxoMapCbor));
    long n = r.readMapHeader();
    Map<String, String> m = new TreeMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      byte[] txid = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      byte[] out = r.readRawItem().toArray(JAVA_BYTE);
      m.put(HEX.formatHex(txid) + "#" + ix, HEX.formatHex(out));
    }
    return m;
  }

  // ---- builders ----

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] txInSet(Object... pairs) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(pairs.length / 2);
    for (int i = 0; i < pairs.length; i += 2) {
      w.writeArrayHeader(2)
          .writeBytes((byte[]) pairs[i])
          .writeUInt(((Number) pairs[i + 1]).longValue());
    }
    return w.toByteArray();
  }

  private static byte[] addrSet(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }
}
