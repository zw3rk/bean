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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * HC21 review 3, R3-1: with past points served or shadowed, F3 kept the UTxO's newest k+2 points
 * unsettled, so the UTxO frontier settled at least one block below the chain store's settled tip.
 * The settled ledger checkpoint and the η checkpoint key to that tip, and {@link
 * LedgerCheckpointResume#validate} resumes only when the checkpoint's settled point is the UTxO
 * frontier, so every TRUST restart with either flag fell back to a full refold. The settle is now
 * bounded by the ledger window's anchor slot, which is the durable tip whenever the chain store
 * does not lead the ledger (quiet, and at the shutdown persist).
 *
 * <p>The fixture is the node's: a real chain store (k = 4), {@link MultiForkUtxoSink} and ledger
 * tracker, wired by {@link PastPointWiring}; the settle the {@code overlay-checkpoint} task (and
 * the shutdown) makes, {@code persistUpTo(durable tip)}; and the boot's resume check on a
 * checkpoint at the chain store's settled tip.
 */
final class Regression_hc21_r3_trust_resume_validates_with_past_points {

  private static final int K = 4;
  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");
  private static final LedgerPoint BASE = point(100);

  @AfterEach
  void clearTheFlags() {
    System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
  }

  /**
   * (−) for {@code serving} and {@code shadow}, (+) for {@code off}: after the settle at the chain
   * store's durable tip, the UTxO frontier is the chain store's settled tip, and a checkpoint there
   * validates (the restart resumes instead of refolding).
   */
  @ParameterizedTest
  @ValueSource(strings = {"off", "serving", "shadow"})
  void aTrustRestartValidatesAfterTheSettle(String mode, @TempDir Path dir) throws Exception {
    if (mode.equals("serving")) {
      System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    } else if (mode.equals("shadow")) {
      System.setProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY, "true");
    }
    try (Node n = new Node(dir)) {
      n.follow(101, 140);
      n.chainDb.awaitSettled();
      long durable = n.chainDb.immutable().tipSlot().orElseThrow();
      ImmutableDb.StoredBlock settled = n.chainDb.settledTip().orElseThrow();
      assertEquals(durable, settled.slotNo(), "fixture: the settled tip is the durable tip");

      n.sink.persistUpTo(durable); // the periodic tick and the shutdown persist

      LedgerPoint frontier = n.lsm.resumePoint();
      assertEquals(settled.slotNo(), frontier.slot(), "the UTxO frontier is the settled tip");
      Optional<LedgerCheckpointResume.Validated> resumed =
          LedgerCheckpointResume.validate(
              Optional.of(checkpointAt(settled)), n.chainDb, frontier, nonceAt(settled));
      assertTrue(resumed.isPresent(), "the TRUST restart resumes; it does not refold");
    }
  }

  /**
   * (+) F3 still holds with the anchor bound: mid-adoption (the chain store and the UTxO one block
   * past the ledger) the settle stops at the anchor, which stays pinnable.
   */
  @ParameterizedTest
  @ValueSource(strings = {"serving", "shadow"})
  void midAdoptionTheSettleStillStopsAtTheAnchor(String mode, @TempDir Path dir) throws Exception {
    System.setProperty(
        mode.equals("serving")
            ? LocalStateQueryDispatcher.PAST_POINTS_PROPERTY
            : LocalStateQueryDispatcher.SHADOW_PROPERTY,
        "true");
    try (Node n = new Node(dir)) {
      n.follow(101, 120);
      n.storeAndUtxoOnly(121);
      n.sink.persistUpTo(121 - K);
      assertEquals(116, n.lsm.highestFlushedSlot(), "stopped at the ledger window's anchor");
      n.sink.pin(point(116)).orElseThrow().close();
    }
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static LedgerCheckpoint checkpointAt(ImmutableDb.StoredBlock b) {
    return new LedgerCheckpoint(
        Point.at(b.slotNo(), b.hash()),
        LedgerStateCheckpointCodec.encode(new LedgerState().snapshot()),
        GovStateCheckpointCodec.encode(
            GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY));
  }

  private static Optional<PraosNonceCheckpoint> nonceAt(ImmutableDb.StoredBlock b) {
    Nonce z = Nonce.NEUTRAL;
    return Optional.of(
        new PraosNonceCheckpoint(
            b.slotNo(), b.hash(), 0L, new PraosNonces(z, z, z, z, z), Map.of()));
  }

  private static final class Node implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxoSink sink;
    final ChainDb chainDb;
    final LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);

    Node(Path dir) throws Exception {
      Path tables = writeTables(dir);
      base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(
                          txid(0xAA),
                          0,
                          MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET)),
                      new RawUtxoStore.Entry(
                          txid(0xBB),
                          1,
                          MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET)))
                  .iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      lsm = new SnapshotUtxoLsm(tables, NET, base, overlay, BASE, K, 1000, dir.resolve("point"));
      MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
      sink = new MultiForkUtxoSink(forks, "main", lsm, BASE, K, 1000, null);
      chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
      tracker.ledgerState().seedJournalAnchor(BASE);
      ChainReader reader =
          new ChainReader() {
            @Override
            public Tip tip() {
              return chainDb
                  .tip()
                  .map(b -> new Tip(new Point(b.slotNo(), b.hash()), b.blockNo()))
                  .orElse(new Tip(Point.ORIGIN, 0));
            }

            @Override
            public Optional<Point> findIntersect(List<Point> points) {
              return Optional.empty();
            }

            @Override
            public Optional<ServedHeader> nextHeader(Point cursor) {
              return Optional.empty();
            }

            @Override
            public Optional<byte[]> block(Point point) {
              return Optional.empty();
            }
          };
      ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
      LocalStateQueryDispatcher queries = new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY);
      PastPointWiring.bind(queries, live, reader, tracker, null, sink, chainDb, null, K, null);
    }

    /** Store and adopt blocks {@code from..to}: chain store, UTxO, then ledger. */
    void follow(long from, long to) {
      for (long s = from; s <= to; s++) {
        storeAndUtxoOnly(s);
        tracker.applyBlock(point(s), conwayBlock());
      }
    }

    void storeAndUtxoOnly(long slot) {
      chainDb.addBlock(
          new ChainDb.Block(
              slot - BASE.slot() - 1,
              slot,
              hashFor(slot),
              hashFor(slot - 1),
              new byte[] {0x01},
              new byte[] {0x02}));
      sink.applyBlock(point(slot), conwayBlock());
    }

    @Override
    public void close() throws Exception {
      chainDb.close();
      overlay.close();
      base.close();
    }
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, hashFor(slot));
  }

  private static byte[] hashFor(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    h[31] = 0x3F;
    return h;
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  /** The snapshot UTxO-HD {@code tables} map, two entries. */
  private static Path writeTables(Path dir) throws Exception {
    Files.createDirectories(dir);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(TAG0);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn(int fill, int ix) {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  /** {@code [7, [header, [], [], {}, []]]}: an empty Conway block. */
  private static byte[] conwayBlock() {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80])
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(new byte[448])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
