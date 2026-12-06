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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 38f730205 (S7-R5-C1) made {@link EbFoldingBlockSink} hand an announcing RB's predecode to its
 * delegate ({@code delegate.applyDecoded(pre)}) instead of dropping to the raw 2-arg apply. Eight
 * closure-fold regressions then counted one fold too many: their recording doubles do not override
 * {@code applyDecoded}, so {@link BlockSink}'s default re-dispatches the announcer's body-only
 * apply to the 3-arg overload they count as "folded".
 *
 * <p>This pins what the real folds see, not what a seam counter sees. The production follow
 * composite ({@link NodeBootstrap#composeFollowSink}) drives a real {@link SnapshotUtxoLsm} and a
 * real {@link LedgerStateTracker}, each behind its own {@link EbFoldingBlockSink}, through an
 * announcing RB that spends input A in its body and a CertRB whose certified closure spends input
 * B. Each block must reach the UTxO store exactly once, the closure exactly once and only at the
 * CertRB, and σ's fee pot must hold each fee exactly once. Both entry points are covered: the live
 * follow's 2-arg apply and the parallel boot replay's predecoded carrier.
 */
final class Regression_predecoded_announcer_folds_each_block_once {

  private static final long ANNOUNCE_SLOT = 100L;
  private static final long CERT_SLOT = 111L;
  private static final long COIN = 10_000_000L;
  private static final long FEE_A = 200_000L;
  private static final long FEE_B = 300_000L;
  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB1);
  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();
  private static final byte[] EB_HASH = DijkstraSubTxWire.filled(32, 0x0E);

  private static final byte[] BODY_A =
      DijkstraSubTxWire.conwayShapedBody(INPUT_A, 0, ADDRESS, COIN - FEE_A, FEE_A);
  private static final byte[] BODY_B =
      DijkstraSubTxWire.conwayShapedBody(INPUT_B, 0, ADDRESS, COIN - FEE_B, FEE_B);

  /** Records every entry into the real UTxO store, forwarding each to the SAME overload. */
  private static final class EntryLog implements BlockSink {
    private final SnapshotUtxoLsm lsm;
    final List<String> entries = new ArrayList<>();

    EntryLog(SnapshotUtxoLsm lsm) {
      this.lsm = lsm;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      entries.add("bodyOnly@" + point.slot());
      lsm.applyBlock(point, rawBlock);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> eb) {
      entries.add("local@" + point.slot() + " eb=" + eb.size());
      lsm.applyBlock(point, rawBlock, eb);
    }

    @Override
    public void applyCertifiedBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> eb) {
      entries.add("certified@" + point.slot() + " eb=" + eb.size());
      lsm.applyCertifiedBlock(point, rawBlock, eb);
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      entries.add(
          "decoded@" + pre.point().slot() + " eb=" + pre.endorserBlockTxBodies().size());
      lsm.applyDecoded(pre);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      lsm.rollbackTo(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return lsm.appliedPoint();
    }
  }

  private record Stack(
      SnapshotUtxoLsm lsm, EntryLog log, LedgerStateTracker sigma, BlockSink sink) {}

  private static Stack stack(Path dir, EbFoldingBlockSink.ClosureResolver closures)
      throws Exception {
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(
                    new RawUtxoStore.Entry(INPUT_A, 0, DijkstraSubTxWire.txOut(ADDRESS, COIN)),
                    new RawUtxoStore.Entry(INPUT_B, 0, DijkstraSubTxWire.txOut(ADDRESS, COIN)))
                .iterator());
    LsmUtxoStore overlay =
        LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm lsm =
        new SnapshotUtxoLsm(null, 0, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
    EntryLog log = new EntryLog(lsm);

    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(INPUT_A, 0), ADDRESS, COIN);
    state.seedUtxo(new Transaction.Input(INPUT_B, 0), ADDRESS, COIN);
    LedgerStateTracker sigma = new LedgerStateTracker(state);

    BlockSink follow =
        NodeBootstrap.composeFollowSink(
            lsm,
            new EbFoldingBlockSink(log, closures),
            null,
            null,
            null,
            new EbFoldingBlockSink(sigma, closures),
            null,
            null,
            closures,
            null);
    return new Stack(lsm, log, sigma, follow);
  }

  private static EbFoldingBlockSink.ClosureResolver closureOfB() {
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(BODY_B)
            .writeEncoded(DijkstraSubTxWire.emptyWitnessSet())
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return (slot, eb) ->
        slot == ANNOUNCE_SLOT && java.util.Arrays.equals(eb, EB_HASH)
            ? Optional.of(List.of(standalone))
            : Optional.empty();
  }

  private record Chain(LedgerPoint announceAt, byte[] announcer, LedgerPoint certAt, byte[] cert) {}

  private static Chain chain() {
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            ANNOUNCE_SLOT,
            DijkstraSubTxWire.filled(32, 1),
            SyntheticLeiosBlocks.announcement(EB_HASH, 1082),
            false,
            null,
            List.of(DijkstraSubTxWire.subTransaction(BODY_A)));
    SyntheticLeiosBlocks.Built cert =
        SyntheticLeiosBlocks.v2Block(
            2,
            CERT_SLOT,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    return new Chain(
        new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()),
        announcer.block(),
        new LedgerPoint(CERT_SLOT, cert.headerHash()),
        cert.block());
  }

  /** How a block enters the follow composite. */
  @FunctionalInterface
  private interface Entry {
    void apply(BlockSink sink, LedgerPoint point, byte[] raw);
  }

  /** The live follow's entry: the composite's ordinary 2-arg apply. */
  private static final Entry LIVE = BlockSink::applyBlock;

  /** The parallel boot replay's entry: the carrier {@code ParallelSettledReplay} builds. */
  private static final Entry PARALLEL_REPLAY =
      (sink, point, raw) -> {
        BlockView view = BlockView.decode(raw);
        ConwayBlockBody body = ConwayShapedBody.of(view);
        sink.applyDecoded(
            new PreDecodedBlock(
                point, raw, List.of(), true, view, body, UtxoBlockDiff.of(body, List.of())));
      };

  private static byte[] txInQuery(byte[] txid) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(0)
        .toByteArray();
  }

  private static int present(SnapshotUtxoLsm lsm, byte[] txid) {
    return (int)
        new CborReader(MemorySegment.ofArray(lsm.byTxIn(txInQuery(txid)))).readMapHeader();
  }

  private static long fees(LedgerStateTracker sigma) {
    return sigma.ledgerState().pots().orElseThrow().fees();
  }

  private static void foldsEachBlockOnce(Path dir, Entry drive) throws Exception {
    Chain c = chain();
    Stack s = stack(dir, closureOfB());
    drive.apply(s.sink(), c.announceAt(), c.announcer());

    assertEquals(0, present(s.lsm(), INPUT_A), "the announcer's own body spent A");
    assertEquals(1, present(s.lsm(), ConwayTx.txId(BODY_A)), "and created its output once");
    assertEquals(1, present(s.lsm(), INPUT_B), "the uncertified closure is NOT folded yet");
    assertEquals(0, present(s.lsm(), ConwayTx.txId(BODY_B)));
    assertEquals(FEE_A, fees(s.sigma()), "σ folded the announcer's body exactly once");

    drive.apply(s.sink(), c.certAt(), c.cert());

    assertEquals(
        List.of("decoded@" + ANNOUNCE_SLOT + " eb=0", "certified@" + CERT_SLOT + " eb=1"),
        s.log().entries,
        "one UTxO entry per block: the announcer body-only, the closure only at the CertRB");
    assertEquals(0, present(s.lsm(), INPUT_B), "the certified closure spent B");
    assertEquals(1, present(s.lsm(), ConwayTx.txId(BODY_B)), "and created its output once");
    assertEquals(1, present(s.lsm(), ConwayTx.txId(BODY_A)), "the announcer's output survives");
    assertEquals(FEE_A + FEE_B, fees(s.sigma()), "σ holds each fee exactly once");
  }

  @Test
  void liveFollowFoldsTheAnnouncerAndTheClosureOnceEach(@TempDir Path dir) throws Exception {
    foldsEachBlockOnce(dir, LIVE);
  }

  @Test
  void parallelReplayFoldsTheAnnouncerAndTheClosureOnceEach(@TempDir Path dir) throws Exception {
    foldsEachBlockOnce(dir, PARALLEL_REPLAY);
  }

  /** (-) An unobtainable closure folds nothing: the CertRB is HELD, not applied (CN26). */
  @Test
  void anUnobtainableClosureIsNeverFolded(@TempDir Path dir) throws Exception {
    Chain c = chain();
    Stack s = stack(dir, (slot, eb) -> Optional.empty());
    LIVE.apply(s.sink(), c.announceAt(), c.announcer());
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
        () -> LIVE.apply(s.sink(), c.certAt(), c.cert()));

    assertEquals(
        List.of("decoded@" + ANNOUNCE_SLOT + " eb=0"),
        s.log().entries,
        "only the announcer reached the UTxO: the held CertRB was not applied body-only");
    assertEquals(0, present(s.lsm(), INPUT_A));
    assertEquals(1, present(s.lsm(), INPUT_B), "B is untouched: nothing folded the closure");
    assertEquals(0, present(s.lsm(), ConwayTx.txId(BODY_B)));
    assertEquals(FEE_A, fees(s.sigma()), "σ never saw B's fee");
  }
}
