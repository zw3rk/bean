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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Serving {@code GetUTxOByTxIn}/{@code GetUTxOByAddress} from a UTxO-HD {@code tables} file: build
 * a tiny two-entry table (the value bytes are real MemPack TxOuts captured from a Preview snapshot
 * — a tag-0 enterprise output and a tag-2 compact base-address output), then assert each query
 * returns the matching {@code { [txid, ix] => txOut }} map and re-encodes the output as {@link
 * MemPackTxOut}.
 */
final class SnapshotUtxoTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  private static byte[] txInKey(int fill, int ix) {
    byte[] key = new byte[34]; // 32-byte tx id + 2-byte big-endian index
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  /** A two-entry {@code tables} file: {@code array(1)} wrapping {key => MemPack TxOut}. */
  private static Path writeTables(Path dir) throws Exception {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(txInKey(0xAA, 0)).writeBytes(TAG0); // entry A: tag-0 enterprise
    w.writeBytes(txInKey(0xBB, 1)).writeBytes(TAG2); // entry B: tag-2 base address
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  @Test
  void byTxInReturnsOnlyTheRequestedInput(@TempDir Path dir) throws Exception {
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), /* testnet */ 0);

    // Set TxIn = 258([ [txidAA, 0] ]) — request entry A only.
    byte[] query =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Arrays.copyOf(txInKey(0xAA, 0), 32))
            .writeUInt(0)
            .toByteArray();

    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byTxIn(query)));
    assertEquals(1, r.readMapHeader(), "exactly the one requested input");
    assertEquals(2, r.readArrayHeader()); // TxIn = [txid, ix]
    byte[] txid = r.readByteString().toArray(JAVA_BYTE);
    assertArrayEquals(Arrays.copyOf(txInKey(0xAA, 0), 32), txid);
    assertEquals(0, r.readUInt());
    byte[] txOut = r.readRawItem().toArray(JAVA_BYTE);
    assertArrayEquals(MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), 0), txOut);
  }

  @Test
  void byAddressFiltersToThePayingOutput(@TempDir Path dir) throws Exception {
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0);
    byte[] addr0 = Arrays.copyOfRange(TAG0, 2, 2 + 29); // entry A's enterprise address

    // Set Addr = 258([ addr0 ]).
    byte[] query =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr0).toByteArray();

    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byAddress(query)));
    assertEquals(1, r.readMapHeader(), "only the output paying addr0");
    assertEquals(2, r.readArrayHeader());
    assertArrayEquals(Arrays.copyOf(txInKey(0xAA, 0), 32), r.readByteString().toArray(JAVA_BYTE));
    assertEquals(0, r.readUInt());
    byte[] txOut = r.readRawItem().toArray(JAVA_BYTE);
    assertArrayEquals(MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), 0), txOut);
  }

  @Test
  void unknownTxInYieldsEmptyMap(@TempDir Path dir) throws Exception {
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0);
    byte[] query =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32]) // a tx id not in the table
            .writeUInt(7)
            .toByteArray();
    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byTxIn(query)));
    assertEquals(0, r.readMapHeader(), "no matches → empty UTxO map");
  }

  @Test
  void appliedBlockSpendsAndCreatesThenRollsBack(@TempDir Path dir) throws Exception {
    LedgerPoint base = new LedgerPoint(50, new byte[32]); // snapshot base — a known rollback anchor
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0, dir.resolve("rb-overlay"), base);
    byte[] txidA = Arrays.copyOf(txInKey(0xAA, 0), 32); // snapshot entry A

    // A block that spends entry A and creates a new ada output to addrCC.
    byte[] addrCC = new byte[29];
    addrCC[0] = 0x60; // enterprise, testnet
    Arrays.fill(addrCC, 1, 29, (byte) 0xCC);
    byte[] newTxOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addrCC)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txidA)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(txidA, 0)), List.of(), 0);
    ConwayBlockBody block =
        new ConwayBlockBody(
            List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
    byte[] newTxId = ConwayTx.txId(body);

    assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A present before");
    assertEquals(0, mapSize(utxo.byAddress(addrQuery(addrCC))), "addrCC empty before");

    utxo.apply(new LedgerPoint(100, new byte[32]), block);

    assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A spent after apply");
    assertEquals(1, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output present by txin");
    assertEquals(1, mapSize(utxo.byAddress(addrQuery(addrCC))), "new output present by address");

    // An unknown target (not the base, not a block we applied) is declined — overlay untouched.
    utxo.rollbackTo(new LedgerPoint(75, new byte[] {1}));
    assertEquals(
        0,
        mapSize(utxo.byTxIn(txInQuery(txidA, 0))),
        "unknown rollback is a no-op — A still spent");

    // Rolling back to the known base undoes the block (full-point match, not slot-only).
    utxo.rollbackTo(base);

    assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A restored after rollback to base");
    assertEquals(0, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output gone after rollback");
  }

  @Test
  void applyingTheSameBlockTwiceIsIdempotent(@TempDir Path dir) throws Exception {
    LedgerPoint base = new LedgerPoint(50, new byte[32]);
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0, dir.resolve("idem-overlay"), base);
    byte[] txidA = Arrays.copyOf(txInKey(0xAA, 0), 32);

    byte[] addrCC = new byte[29];
    addrCC[0] = 0x60; // enterprise, testnet
    Arrays.fill(addrCC, 1, 29, (byte) 0xCC);
    byte[] newTxOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addrCC)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txidA)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(txidA, 0)), List.of(), 0);
    ConwayBlockBody block =
        new ConwayBlockBody(
            List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
    byte[] newTxId = ConwayTx.txId(body);
    LedgerPoint at100 = new LedgerPoint(100, new byte[32]);

    utxo.apply(at100, block);
    // Re-applying the very same block (a re-fetch/retry after a transient follow failure) must be a
    // no-op, never a double-spend/double-create — that's what makes apply-before-persist safe.
    utxo.apply(at100, block);

    assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A spent exactly once");
    assertEquals(1, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output present exactly once");

    // Undo history intact: a single rollback to base cleanly restores A (a double-apply would
    // have left a stray diff or corrupted state).
    utxo.rollbackTo(base);
    assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txidA, 0))), "A restored after rollback to base");
    assertEquals(0, mapSize(utxo.byTxIn(txInQuery(newTxId, 0))), "new output gone after rollback");
  }

  @Test
  void overlayPersistsAndReloadsAcrossRestart(@TempDir Path dir) throws Exception {
    Path tables = writeTables(dir);
    Path overlay = dir.resolve("utxo-overlay");
    LedgerPoint base = new LedgerPoint(50, new byte[32]); // the snapshot point
    byte[] txidA = Arrays.copyOf(txInKey(0xAA, 0), 32);

    byte[] addrCC = new byte[29];
    addrCC[0] = 0x60;
    Arrays.fill(addrCC, 1, 29, (byte) 0xCC);
    byte[] newTxOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addrCC)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txidA)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    ConwayBlockBody block =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    new Transaction(
                        new byte[0], List.of(new Transaction.Input(txidA, 0)), List.of(), 0),
                    body,
                    null,
                    null,
                    null,
                    true)));
    byte[] newTxId = ConwayTx.txId(body);

    // First run: apply a block (spend A, create a new output) and checkpoint to disk.
    SnapshotUtxo u1 = new SnapshotUtxo(tables, 0, overlay, base);
    u1.apply(new LedgerPoint(100, new byte[32]), block);
    u1.persist();
    assertEquals(true, Files.isRegularFile(overlay), "overlay checkpoint written");

    // Restart: a fresh instance reloads the overlay and resumes from the checkpoint, not the
    // snapshot.
    SnapshotUtxo u2 = new SnapshotUtxo(tables, 0, overlay, base);
    assertEquals(100, u2.currentPoint().slot(), "resumes from the checkpoint point");
    assertEquals(0, mapSize(u2.byTxIn(txInQuery(txidA, 0))), "A still spent after reload");
    assertEquals(
        1, mapSize(u2.byTxIn(txInQuery(newTxId, 0))), "created output restored after reload");

    // A node built on a different snapshot discards the overlay — including a SAME-slot, different-
    // hash base (the full-point check; a slot-only check would have wrongly loaded it).
    byte[] otherHash = new byte[32];
    Arrays.fill(otherHash, (byte) 0xEE);
    SnapshotUtxo u3 = new SnapshotUtxo(tables, 0, overlay, new LedgerPoint(50, otherHash));
    assertEquals(
        50, u3.currentPoint().slot(), "mismatched base (same slot, diff hash) → discarded");
    assertEquals(1, mapSize(u3.byTxIn(txInQuery(txidA, 0))), "A present again (overlay discarded)");
  }

  @Test
  void liveViewReflectsTheOverlayForMempoolValidation(@TempDir Path dir) throws Exception {
    // Regression: the mempool must validate submitted txs against the SAME UTxO query-utxo serves
    // (snapshot base + the follow-loop overlay), not the frozen snapshot — otherwise every
    // post-snapshot UTxO is "input not found" on submit and nothing the wallet shows is spendable.
    LedgerPoint base = new LedgerPoint(50, new byte[32]);
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0, dir.resolve("lv-overlay"), base);
    byte[] txidA = Arrays.copyOf(txInKey(0xAA, 0), 32);
    Transaction.Input inputA = new Transaction.Input(txidA, 0);

    assertTrue(utxo.liveView().containsKey(inputA), "a snapshot UTxO is in the live view");
    assertNotNull(utxo.liveView().get(inputA));

    // A block that spends A and creates a new post-snapshot output worth 3 ADA.
    byte[] addrCC = new byte[29];
    addrCC[0] = 0x60; // enterprise, testnet
    Arrays.fill(addrCC, 1, 29, (byte) 0xCC);
    byte[] newTxOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addrCC)
            .writeUInt(1)
            .writeUInt(3_000_000)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txidA)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    ConwayBlockBody block =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    new Transaction(new byte[0], List.of(inputA), List.of(), 0),
                    body,
                    null,
                    null,
                    null,
                    true)));
    byte[] newTxId = ConwayTx.txId(body);
    utxo.apply(new LedgerPoint(100, new byte[32]), block);

    Transaction.Input createdInput = new Transaction.Input(newTxId, 0);
    assertFalse(utxo.liveView().containsKey(inputA), "a spent input drops out of the live view");
    assertTrue(
        utxo.liveView().containsKey(createdInput),
        "a post-snapshot created UTxO IS in the live view (so the mempool accepts spending it)");
    UtxoEntry created = utxo.liveView().get(createdInput);
    assertNotNull(created);
    assertEquals(3_000_000, created.coin(), "the created output's value is decodable");
  }

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
  }

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  private static byte[] addrQuery(byte[] address) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(address).toByteArray();
  }

  /**
   * N2C-A2: concurrent by-address scans are bounded to {@link
   * SnapshotUtxo#MAX_CONCURRENT_BY_ADDRESS_SCANS}, so a spamming local client cannot fan out one
   * full-table scan per N2C connection and peg every core. Exercises the {@code runBoundedScan}
   * guard directly (no table needed): more callers than the cap, each holding its slot, and we
   * assert the observed concurrency never exceeds the cap.
   */
  @Test
  @Timeout(15)
  void byAddressScansAreBoundedToTheConcurrencyCap() throws InterruptedException {
    SnapshotUtxo utxo =
        new SnapshotUtxo(Path.of("no-such-tables"), 0); // guard never touches tables
    int cap = SnapshotUtxo.MAX_CONCURRENT_BY_ADDRESS_SCANS;
    int callers = cap + 3;
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    CountDownLatch capEntered = new CountDownLatch(cap);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch allDone = new CountDownLatch(callers);
    for (int i = 0; i < callers; i++) {
      Thread.ofVirtual()
          .start(
              () -> {
                utxo.runBoundedScan(
                    () -> {
                      int c = inFlight.incrementAndGet();
                      peak.accumulateAndGet(c, Math::max);
                      capEntered.countDown();
                      try {
                        release.await();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      inFlight.decrementAndGet();
                      return null;
                    });
                allDone.countDown();
              });
    }
    assertTrue(capEntered.await(5, TimeUnit.SECONDS), "the cap scans should run");
    Thread.sleep(200); // give the extra callers a chance to (wrongly) enter
    assertEquals(cap, inFlight.get(), "no more than the cap scans run concurrently");
    release.countDown();
    assertTrue(allDone.await(5, TimeUnit.SECONDS), "all scans finish once released");
    assertEquals(cap, peak.get(), "observed concurrency never exceeded the cap");
  }
}
