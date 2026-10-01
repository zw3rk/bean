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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The L2.3 single-chain equivalence gate (#43): drive {@link SnapshotUtxoLsm} through a long
 * randomized sequence of block applications and rollbacks (a small flush cadence so flush + fold +
 * compaction fire repeatedly) and assert every query/validation surface — {@code byTxIn}, {@code
 * byAddress}, {@code liveView} and {@code forEachLiveOutput} — agrees with an <b>independent
 * reference live-UTxO model</b> (a plain {@code TxIn -> TxOut} map) throughout.
 *
 * <p>The reference applies each block's {@link UtxoBlockDiff} to its map and rolls back by
 * restoring a saved copy — semantics that owe nothing to the LSM machinery (memtable/runs/fold) the
 * engine uses internally. So this pins the engine's observable behaviour against an obvious-correct
 * oracle over hundreds of blocks and dozens of reorgs. It is the gate the B1–B4 handle cutover must
 * keep green: validated here against the current implementation, it equally guards the rewrite.
 */
final class SnapshotUtxoLsmDifferentialTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0; // testnet
  // Real MemPack TxOuts captured from a Preview snapshot: a tag-0 enterprise and a tag-2 base
  // output.
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  @Test
  void engineAgreesWithAReferenceModelOverApplyAndRollback(@TempDir Path dir) throws Exception {
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txid(0xAA), 0, tag0Conway),
                        new RawUtxoStore.Entry(txid(0xBB), 1, tag2Conway))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      LedgerPoint basePoint = new LedgerPoint(100, hashFor(0));
      int k = 16; // small rollback window + flush cadence so fold + compaction turn over
      SnapshotUtxoLsm impl =
          new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, k, /* flushEvery */ 8, null);

      // The independent reference: the live TxIn -> raw-Conway-TxOut map, seeded with the base.
      Map<Transaction.Input, byte[]> ref = new HashMap<>();
      ref.put(new Transaction.Input(txid(0xAA), 0), tag0Conway);
      ref.put(new Transaction.Input(txid(0xBB), 1), tag2Conway);

      // The current chain's points + the reference state after each, so a rollback restores the
      // exact state and re-forwards a DIFFERENT branch. Each block gets a UNIQUE hash (a real reorg
      // replaces a slot's block with a different one), and rollbacks stay ABOVE the flushed
      // boundary
      // (resumePoint) — the engine's contract is that settled (≥k-deep, flushed) data is never
      // rolled back; reaching below it is out of contract (the ChainDb is then the authority).
      List<LedgerPoint> chain = new ArrayList<>();
      List<Map<Transaction.Input, byte[]>> snaps = new ArrayList<>();
      Random rnd = new Random(42);
      long slot = basePoint.slot();
      int nonce = 1;
      Transaction.Input spend = new Transaction.Input(txid(0xAA), 0);

      for (int blk = 1; blk <= 220; blk++) {
        if (blk % 13 == 0 && chain.size() > 12) {
          long settled = impl.resumePoint().slot();
          int lo = Math.max(0, chain.size() - 10);
          while (lo < chain.size() - 1 && chain.get(lo).slot() <= settled) {
            lo++; // skip points at/below the flushed boundary — out of the rollback contract
          }
          if (lo < chain.size() - 1) {
            int ti = lo + rnd.nextInt(chain.size() - 1 - lo); // an index in [lo, size-2]
            LedgerPoint target = chain.get(ti);
            impl.rollbackTo(target);
            ref = new HashMap<>(snaps.get(ti));
            chain.subList(ti + 1, chain.size()).clear();
            snaps.subList(ti + 1, snaps.size()).clear();
            slot = target.slot();
          }
        }

        List<Transaction.Input> liveKeys = new ArrayList<>(ref.keySet());
        spend = liveKeys.get(rnd.nextInt(liveKeys.size()));
        List<byte[]> outs = new ArrayList<>();
        for (int i = 0, n = 1 + rnd.nextInt(2); i < n; i++) {
          outs.add(
              conwayTxOut(enterpriseAddr(rnd.nextInt(40)), 1_000_000L + rnd.nextInt(1_000_000)));
        }
        ConwayBlockBody body = block(List.of(spend), outs);
        slot++;
        LedgerPoint point =
            new LedgerPoint(slot, hashFor(1_000_000L + nonce++)); // unique per block
        impl.apply(point, body);
        applyToReference(ref, body);
        chain.add(point);
        snaps.add(new HashMap<>(ref));

        if (blk % 10 == 0) {
          assertAllSurfacesAgree(impl, ref, spend, rnd, "block " + blk + " (slot " + slot + ")");
        }
      }
    }
  }

  @Test
  void adoptHandleSwitchesTheLiveViewAcrossForks(@TempDir Path dir) throws Exception {
    // C2 at the sink: a multi-fork follower builds per-candidate handles over the sink's shared
    // settled backing and publishes its selected fork with adoptHandle — an O(1) view switch.
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txid(0xAA), 0, tag0Conway),
                        new RawUtxoStore.Entry(txid(0xBB), 1, tag2Conway))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm sink =
          new SnapshotUtxoLsm(
              tables, NET, base, overlay, new LedgerPoint(100, hashFor(0)), 16, 8, null);

      SettledStore backing = sink.settledBacking();
      MultiForkUtxo forks = new MultiForkUtxo(backing, "main");
      forks.fork("main", "A");
      forks.fork("main", "B");
      byte[] out3 = conwayTxOut(enterpriseAddr(7), 1234);
      forks.apply("A", Map.of(new UtxoKey(txid(3), 0), new UtxoLookup.Present(out3)), 101);
      forks.apply("B", Map.of(new UtxoKey(txid(0xAA), 0), UtxoLookup.TOMBSTONE), 101);

      Transaction.Input three = new Transaction.Input(txid(3), 0);
      Transaction.Input baseAa = new Transaction.Input(txid(0xAA), 0);

      forks.adopt("A");
      sink.adoptHandle(forks.selected());
      Map<Transaction.Input, byte[]> viewA =
          decodeUtxoMap(sink.byTxIn(txInSetOf(List.of(three, baseAa))));
      assertEquals(
          HEX.formatHex(StockTxOut.encode(out3)),
          HEX.formatHex(viewA.get(three)),
          "A created (3,0)");
      assertEquals(
          HEX.formatHex(StockTxOut.encode(tag0Conway)),
          HEX.formatHex(viewA.get(baseAa)),
          "base (0xAA,0) live on A");

      forks.adopt("B"); // O(1) switch
      sink.adoptHandle(forks.selected());
      Map<Transaction.Input, byte[]> viewB =
          decodeUtxoMap(sink.byTxIn(txInSetOf(List.of(three, baseAa))));
      assertTrue(viewB.isEmpty(), "B spent (0xAA,0) and never had (3,0)");
    }
  }

  /** Apply a block to the reference map via the (separately tested) pure diff. */
  private static void applyToReference(Map<Transaction.Input, byte[]> ref, ConwayBlockBody body) {
    UtxoBlockDiff.of(body)
        .forEach(
            (k, v) -> {
              Transaction.Input in = new Transaction.Input(k.txId(), k.ix());
              if (v instanceof UtxoLookup.Present p) {
                ref.put(in, p.value());
              } else {
                ref.remove(in); // Tombstone
              }
            });
  }

  private static void assertAllSurfacesAgree(
      SnapshotUtxoLsm impl,
      Map<Transaction.Input, byte[]> ref,
      Transaction.Input justSpent,
      Random rnd,
      String when) {
    // 1) byTxIn over the WHOLE live set — a full TxIn->TxOut comparison.
    Map<Transaction.Input, byte[]> got = decodeUtxoMap(impl.byTxIn(txInSetOf(ref.keySet())));
    assertEquals(hexValues(stock(ref)), hexValues(got), "byTxIn (full live set) diverged " + when);

    // 2) the just-spent input must read absent on both (a negative check).
    assertEquals(
        false,
        decodeUtxoMap(impl.byTxIn(txInSetOf(List.of(justSpent)))).containsKey(justSpent),
        "the just-spent input must be absent " + when);

    // 3) liveView lookups for a sample agree.
    List<Transaction.Input> keys = new ArrayList<>(ref.keySet());
    for (int i = 0; i < Math.min(8, keys.size()); i++) {
      Transaction.Input key = keys.get(rnd.nextInt(keys.size()));
      byte[] want = ref.get(key);
      // byTxIn returns the raw bytes; liveView returns the decoded entry — check both.
      Map<Transaction.Input, byte[]> one = decodeUtxoMap(impl.byTxIn(txInSetOf(List.of(key))));
      assertEquals(
          HEX.formatHex(StockTxOut.encode(want)),
          HEX.formatHex(one.get(key)),
          "byTxIn lookup diverged " + when);
      assertEquals(true, impl.liveView().containsKey(key), "liveView.containsKey " + when);
      UtxoEntry liveEntry = impl.liveView().get(key);
      assertEquals(
          ConwayTx.decodeTxOutEntry(want).coin(),
          liveEntry == null ? -1L : liveEntry.coin(),
          "liveView coin diverged " + when);
    }

    // 4) forEachLiveOutput enumerates exactly the reference's live set (input -> coin).
    Map<Transaction.Input, Long> implCoins = new HashMap<>();
    impl.forEachLiveOutput((in, addr, coin) -> implCoins.put(in, coin));
    Map<Transaction.Input, Long> refCoins = new HashMap<>();
    ref.forEach((in, txOut) -> refCoins.put(in, ConwayTx.decodeTxOutEntry(txOut).coin()));
    assertEquals(refCoins, implCoins, "forEachLiveOutput diverged " + when);

    // 5) byAddress for one address present in the live set agrees with the reference filtered.
    if (!ref.isEmpty()) {
      byte[] sampleTxOut = ref.values().iterator().next();
      byte[] addr = addressOf(sampleTxOut);
      Map<Transaction.Input, byte[]> byAddr = decodeUtxoMap(impl.byAddress(addrSet(addr)));
      Map<Transaction.Input, byte[]> refByAddr = new LinkedHashMap<>();
      ref.forEach(
          (in, txOut) -> {
            if (Arrays.equals(addressOf(txOut), addr)) {
              refByAddr.put(in, txOut);
            }
          });
      assertEquals(hexValues(stock(refByAddr)), hexValues(byAddr), "byAddress diverged " + when);
    }
  }

  /** The held outputs as a stock node serves them (WS80, StockTxOut). */
  private static Map<Transaction.Input, byte[]> stock(Map<Transaction.Input, byte[]> held) {
    Map<Transaction.Input, byte[]> out = new LinkedHashMap<>();
    held.forEach((in, txOut) -> out.put(in, StockTxOut.encode(txOut)));
    return out;
  }

  // ----------------------------------------------------------------- builders

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    return h;
  }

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

  /** One tx spending {@code spends} and creating {@code outs}. */
  private static ConwayBlockBody block(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    byte[] body = w.toByteArray();
    Transaction tx = new Transaction(new byte[0], List.copyOf(spends), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] txInSetOf(Iterable<Transaction.Input> ins) {
    List<Transaction.Input> list = new ArrayList<>();
    ins.forEach(list::add);
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(list.size());
    for (Transaction.Input in : list) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] addrSet(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }

  private static Map<Transaction.Input, byte[]> decodeUtxoMap(byte[] cbor) {
    Map<Transaction.Input, byte[]> m = new LinkedHashMap<>();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    // Either container form: the served map is definite up to 23 entries and indefinite above,
    // matching the stock node (SnapshotUtxoLsm.encodeUtxoMap) — a definite-only reader silently
    // decoded a >23-entry reply as EMPTY.
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      byte[] tx = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      byte[] out = r.readRawItem().toArray(JAVA_BYTE);
      m.put(new Transaction.Input(tx, ix), out);
    }
    return m;
  }

  /** The address of a Conway TxOut (map form {@code {0: addr, …}}), for the byAddress oracle. */
  private static byte[] addressOf(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    r.readMapHeader();
    r.readUInt(); // key 0
    return r.readByteString().toArray(JAVA_BYTE);
  }

  private static Map<Transaction.Input, String> hexValues(Map<Transaction.Input, byte[]> m) {
    Map<Transaction.Input, String> h = new HashMap<>();
    m.forEach((k, v) -> h.put(k, HEX.formatHex(v)));
    return h;
  }
}
