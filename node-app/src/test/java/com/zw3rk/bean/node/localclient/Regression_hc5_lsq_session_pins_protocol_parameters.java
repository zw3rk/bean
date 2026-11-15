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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * HC5 (the part that can be pinned): an Acquired session answers {@code GetCurrentPParams} from the
 * parameters held when it was acquired, together with the acquired tip, era and epoch.
 *
 * <p>Upstream ({@code ouroboros-consensus 0ce94ef21}): the server opens a read-only forker at the
 * acquired point and answers every query of the session from it ({@code
 * MiniProtocol/LocalStateQuery/Server.hs:47-81}, {@code Storage/LedgerDB/V2.hs:613-643}). bean's
 * served parameters are replaced, not mutated, by an enactment ({@link
 * SnapshotNodeQueryState#enact}), so the bytes held at acquire are that view.
 */
final class Regression_hc5_lsq_session_pins_protocol_parameters {

  private static final byte[] PPARAMS = HexFormat.of().parseHex("8200820082068103");

  /** A query state whose parameters and tip the follow loop replaces mid-session. */
  private static final class Moving implements NodeQueryState {
    volatile byte[] pparams = {(byte) 0xa0};
    volatile Optional<Tip> tip = Optional.of(new Tip(Point.at(100, new byte[32]), 7));

    @Override
    public Optional<Tip> tip() {
      return tip;
    }

    @Override
    public byte[] protocolParametersCbor() {
      return pparams;
    }
  }

  /** (−) An enactment after Acquire does not change the session's parameters. */
  @Test
  void minus_anEnactmentAfterAcquireIsNotSeenByTheSession() {
    Moving live = new Moving();
    LocalStateQueryHandler session =
        new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY).snapshotForSession();
    live.pparams = new byte[] {(byte) 0x80};
    live.tip = Optional.of(new Tip(Point.at(200, new byte[32]), 8));
    assertArrayEquals(new byte[] {(byte) 0x81, (byte) 0xa0}, session.answer(PPARAMS));
  }

  /** (+) A new acquisition (and the live dispatcher) sees the enacted parameters. */
  @Test
  void plus_aNewAcquisitionSeesTheEnactedParameters() {
    Moving live = new Moving();
    LocalStateQueryDispatcher node = new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY);
    live.pparams = new byte[] {(byte) 0x80};
    assertArrayEquals(new byte[] {(byte) 0x81, (byte) 0x80}, node.snapshotForSession().answer(PPARAMS));
    assertArrayEquals(new byte[] {(byte) 0x81, (byte) 0x80}, node.answer(PPARAMS));
  }
}
