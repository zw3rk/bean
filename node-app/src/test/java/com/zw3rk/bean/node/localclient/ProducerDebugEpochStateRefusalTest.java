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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * R6/F5: a producing node refuses GetCBOR(DebugEpochState) (tag 8) by default — the gather holds
 * the ledger tracker lock for its whole duration and would stall block application. The refusal
 * names the explicit opt-in ({@code --allow-debug-epoch-state}); a non-producer (refusal
 * disarmed) still reaches the splice and gets the splice's own missing-input refusal instead.
 */
final class ProducerDebugEpochStateRefusalTest {

  private static ChainReader reader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static SnapshotNodeQueryState unboundState() {
    SnapshotUtxoView emptyUtxo =
        new SnapshotUtxoView() {
          @Override
          public byte[] byTxIn(byte[] txInSetCbor) {
            throw new UnsupportedOperationException();
          }

          @Override
          public byte[] byAddress(byte[] addressSetCbor) {
            throw new UnsupportedOperationException();
          }
        };
    return new SnapshotNodeQueryState(null, emptyUtxo, reader());
  }

  @Test
  void producerRefusalNamesTheOptInFlag() {
    SnapshotNodeQueryState producer = unboundState();
    assertFalse(producer.refusesDebugEpochState(), "the refusal is disarmed by default");
    producer.setRefuseDebugEpochState(true);

    DebugEpochStateSplice.Unservable cbor =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> producer.debugEpochStateCbor(false),
            "a producing node refuses the tag-8 gather");
    assertTrue(
        cbor.getMessage().contains("--allow-debug-epoch-state"),
        "the refusal names the opt-in: " + cbor.getMessage());

    DebugEpochStateSplice.Unservable streamed =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> producer.debugEpochStateStreamed(false, new ByteArrayOutputStream(), () -> true),
            "a producing node refuses the streamed tag-8 gather too");
    assertTrue(
        streamed.getMessage().contains("--allow-debug-epoch-state"),
        "the streamed refusal names the opt-in: " + streamed.getMessage());
  }

  @Test
  void disarmedStateReachesTheSplice() {
    // Regression: without the producer refusal the query still reaches the splice — here the
    // splice refuses for its own reason (no snapshot bound), never the producer message.
    SnapshotNodeQueryState follower = unboundState();

    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> follower.debugEpochStateCbor(false),
            "an unbound state still refuses, but for a missing input");
    assertFalse(
        refused.getMessage().contains("--allow-debug-epoch-state"),
        "a non-producer must never see the producer refusal: " + refused.getMessage());
  }

  @Test
  void pastPointCopyKeepsTheRefusal() {
    // A pinned past-point session on a producer refuses tag 8 the same way (the pin does not
    // lift the forge stall).
    SnapshotNodeQueryState producer = unboundState();
    producer.setRefuseDebugEpochState(true);
    NodeQueryState at =
        producer.atPoint(new PointSources(reader(), null, null, null, null, null));

    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> at.debugEpochStateCbor(false),
            "the past-point copy of a producer state refuses tag 8");
    assertTrue(
        refused.getMessage().contains("--allow-debug-epoch-state"),
        "the copy carries the producer refusal: " + refused.getMessage());
  }

  @Test
  void pastPointCopyServesNoLiveNonces() {
    // R6/F7: a past-point copy must not serve the live η against a past epoch (the pinned-tip
    // tear: GetEpochNo at the point, nonces live). The copy drops both live sources, so tag-13
    // answers NeutralNonce here and the CLI refuses — fail-closed.
    SnapshotNodeQueryState live = unboundState();
    com.zw3rk.bean.ledger.conway.PraosNonces nonces =
        new com.zw3rk.bean.ledger.conway.PraosNonces(
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]),
            new com.zw3rk.bean.ledger.conway.Nonce(new byte[32]));
    live.bindPraosNonces(() -> nonces);
    live.bindOcertCounters(java.util.Map::of);

    NodeQueryState at = live.atPoint(new PointSources(reader(), null, null, null, null, null));
    assertNull(at.chainNonces(), "a past copy serves no live nonces");
    assertNull(at.ocertCountersCbor(), "a past copy serves no live op-cert counters");
    assertSame(nonces, live.chainNonces(), "the live state keeps serving its own nonces");
  }

  @Test
  void disarmingRestoresTheSplice() {
    SnapshotNodeQueryState state = unboundState();
    state.setRefuseDebugEpochState(true);
    state.setRefuseDebugEpochState(false);

    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> state.debugEpochStateCbor(false),
            "disarmed: the splice decides again");
    assertFalse(
        refused.getMessage().contains("--allow-debug-epoch-state"),
        "disarmed: no producer refusal: " + refused.getMessage());
  }
}
