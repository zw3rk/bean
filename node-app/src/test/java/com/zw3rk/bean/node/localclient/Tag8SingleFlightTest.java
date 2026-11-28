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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * R6/F7: the tag-8 single-flight gate refuses a second concurrent tag-8 fast — with the refusal
 * named — instead of doubling a GB-scale assembly next to the forging thread, and the flag
 * releases so the next query proceeds. (Ending the refused connection is the N2C protocol's
 * mandate — {@code MsgFailure} is illegal after {@code MsgQuery}, so the server logs the refusal
 * and closes — never a wire-format lie.)
 */
final class Tag8SingleFlightTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /** The tag-8 query: BlockQuery / QueryIfCurrent era 6 / GetCBOR [8]. */
  private static byte[] tag8Query() {
    return hex("82 00 82 00 82 06 82 09 81 08");
  }

  private static LocalStateQueryDispatcher dispatcher() {
    ChainReader reader =
        new ChainReader() {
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
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(null, null, reader);
    state.ledgerBind().resolve();
    return new LocalStateQueryDispatcher(2, state);
  }

  private static AtomicBoolean inFlightFlag() throws Exception {
    Field f = LocalStateQueryDispatcher.class.getDeclaredField("TAG8_IN_FLIGHT");
    f.setAccessible(true);
    return (AtomicBoolean) f.get(null);
  }

  @AfterEach
  void releaseTheFlag() throws Exception {
    inFlightFlag().set(false);
  }

  @Test
  void secondMaterialisedTag8RefusesNamed() throws Exception {
    inFlightFlag().set(true);
    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> dispatcher().answer(tag8Query()),
            "a second concurrent tag-8 refuses instead of doubling the assembly");
    assertTrue(
        refused.getMessage().contains("already running"),
        "the refusal names single-flight: " + refused.getMessage());
  }

  @Test
  void secondStreamedTag8RefusesNamed() throws Exception {
    inFlightFlag().set(true);
    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () ->
                dispatcher()
                    .answerTo(tag8Query(), new ByteArrayOutputStream(), () -> true),
            "a second concurrent streamed tag-8 refuses instead of doubling the assembly");
    assertTrue(
        refused.getMessage().contains("already running"),
        "the refusal names single-flight: " + refused.getMessage());
  }

  @Test
  void releasedFlagLetsTheNextQueryThrough() throws Exception {
    // The gate releases: with the flag clear the query proceeds PAST single-flight to the
    // splice, which refuses for its own (missing-input) reason instead.
    inFlightFlag().set(false);
    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> dispatcher().answer(tag8Query()),
            "with the flag clear the splice decides");
    assertFalse(
        refused.getMessage().contains("already running"),
        "a released gate must not refuse: " + refused.getMessage());
  }
}
