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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-8-R1. The 08:11 run quarantined σ on a CertRB: the body is empty and the {@code
 * is_valid = false} spend is in the certified closure. {@code W42Dev8ClosureCollateralFeeTest}
 * calls {@link CollateralFeeRecorder#applyCertifiedBlock} itself, so it never sees the live order.
 *
 * <p>This drives {@link NodeBootstrap#composeFollowSink} the way {@code FollowSinkStage} does: the
 * UTxO slot and the σ slot are each an {@link EbFoldingBlockSink}, and the blocks enter through
 * the composite's 2-arg {@code applyBlock}. A second compose is the settled-replay wrap meeting
 * the same folder. The fee is recorded for the CertRB point and σ does not quarantine.
 */
final class W42Dev8R1CertRbCollateralFeeWiringTest {

  private static final long ANNOUNCE_SLOT = 100L;
  private static final long CERT_SLOT = 111L;
  private static final byte[] PARENT_COLLATERAL = DijkstraSubTxWire.filled(32, 0x22);
  private static final long PARENT_COIN = 5_000_000L;
  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @Test
  void aW42CertRbClosureRecordsTheFeeThroughTheFollowSink() {
    byte[] body = forfeiting(PARENT_COLLATERAL, 0);
    byte[] entry =
        TxEnvelope.blockInclusion(body, DijkstraSubTxWire.emptyWitnessSet(), null, false);
    byte[] txId = ConwayTx.txId(body);
    EbFoldingBlockSink.ClosureResolver closures =
        (slot, ebHash) ->
            slot == ANNOUNCE_SLOT ? Optional.of(List.of(entry)) : Optional.empty();
    AcceptingSink rawUtxo = new AcceptingSink();
    EbFoldingBlockSink utxoFolder = new EbFoldingBlockSink(rawUtxo, closures);

    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (CollateralFeeStore store = CollateralFeeStore.inMemory()) {
      LedgerStateTracker sigma = sigma(store);
      EbFoldingBlockSink sigmaFolder = new EbFoldingBlockSink(sigma, closures);
      LiveUtxo utxo = new LookupUtxo(new Transaction.Input(PARENT_COLLATERAL, 0), PARENT_COIN);
      BlockSink follow =
          NodeBootstrap.composeFollowSink(
              utxo,
              utxoFolder,
              null,
              null,
              null,
              sigmaFolder,
              null,
              null,
              closures,
              null,
              store);
      // FinishStage wraps this same folder again for the settled replay. That second wrap must
      // not put another recorder around one that already sits inside the folder.
      NodeBootstrap.composeFollowSink(
          utxo,
          utxoFolder,
          null,
          null,
          null,
          sigmaFolder,
          null,
          null,
          closures,
          null,
          store);

      SyntheticLeiosBlocks.Built announcer =
          SyntheticLeiosBlocks.v2Block(
              1,
              ANNOUNCE_SLOT,
              DijkstraSubTxWire.filled(32, 1),
              SyntheticLeiosBlocks.announcement(DijkstraSubTxWire.filled(32, 0x0E), 1082),
              false,
              null,
              List.of());
      SyntheticLeiosBlocks.Built certRb =
          SyntheticLeiosBlocks.v2Block(
              2,
              CERT_SLOT,
              announcer.headerHash(),
              null,
              true,
              SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      LedgerPoint certAt = new LedgerPoint(CERT_SLOT, certRb.headerHash());
      follow.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
      follow.applyBlock(certAt, certRb.block());

      assertEquals(
          PARENT_COIN,
          store.fee(certAt.hash(), txId).orElse(-1L),
          "the CertRB point records the closure's collAdaBalance");
      assertEquals(0L, sigma.sigmaFoldCensus().partial(), "σ does not quarantine");
      assertEquals(PARENT_COIN, sigma.ledgerState().pots().orElseThrow().fees());
      assertTrue(sigma.sigmaDependentStateReady());
      assertInstanceOf(
          CollateralFeeRecorder.class,
          utxoFolder.delegate(),
          "the recorder is inside the UTxO folder, where the certified closure is applied");
      assertInstanceOf(
          AcceptingSink.class,
          ((CollateralFeeRecorder) utxoFolder.delegate()).delegate(),
          "a second compose does not nest another recorder");
    } finally {
      System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
      LeiosPrototype.resetForTesting();
    }
  }

  private static LedgerStateTracker sigma(CollateralFeeStore store) {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(PARENT_COLLATERAL, 0), ADDRESS, PARENT_COIN);
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setCollateralFeeSource(CollateralFeeSource.of(store));
    return tracker;
  }

  /** {@code {0: [dummy], 1: [], 2: 0, 13: [collateral]}}. */
  private static byte[] forfeiting(byte[] collateralTx, long index) {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(DijkstraSubTxWire.filled(32, 0x7F), 0),
            1, DijkstraSubTxWire.outputs(),
            2, fee(0),
            13, DijkstraSubTxWire.inputSet(collateralTx, index)));
  }

  private static byte[] fee(long coin) {
    return new CborWriter().writeUInt(coin).toByteArray();
  }

  /** The parent-UTxO lookup {@link CollateralFeeRecorder#of} reads. Nothing else is applied. */
  private static final class LookupUtxo implements LiveUtxo {
    private final Map<Transaction.Input, UtxoEntry> view;

    LookupUtxo(Transaction.Input input, long coin) {
      this.view = Map.of(input, UtxoEntry.ofCoin(coin));
    }

    @Override
    public Map<Transaction.Input, UtxoEntry> liveView() {
      return view;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {}

    @Override
    public LedgerPoint currentPoint() {
      return new LedgerPoint(0, new byte[32]);
    }

    @Override
    public void attachBaseStore(RawUtxoStore base) {}

    @Override
    public void persist() {}

    @Override
    public void reset(LedgerPoint base) {}

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      return new byte[0];
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      return new byte[0];
    }
  }

  private static final class AcceptingSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
