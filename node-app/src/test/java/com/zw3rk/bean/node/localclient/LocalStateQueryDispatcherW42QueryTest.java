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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * W42-8: query tags 40 ({@code GetStakePoolState}) and 41 ({@code GetLeiosCommittee}) are served
 * only while the generation supplier reports at least W42. The supplier is not {@code arm}: these
 * tests stay out of the boot harness. ouroboros-consensus {@code 840e789b} {@code
 * Shelley/Ledger/Query.hs:528-531} marks both {@code blockQueryIsSupportedOnVersion} as {@code
 * const True}, and this dispatcher has no per-session version, so the gate is the generation alone.
 */
final class LocalStateQueryDispatcherW42QueryTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Top-level {@code [0, [0, [7, inner]]]}. */
  private static byte[] query(String innerHex) {
    return HEX.parseHex("820082008207" + innerHex);
  }

  /** {@code [41]}. */
  private static final byte[] COMMITTEE = query("811829");

  /** {@code [40, [], false]} — Nothing set, delegators omitted. */
  private static final byte[] POOLS_FALSE = query("83182880f4");

  /** {@code [40, [], true]}. */
  private static final byte[] POOLS_TRUE = query("83182880f5");

  /** (-, below W42) Tags 40 and 41 keep the old refusal and do not read the ledger answer. */
  @Test
  void belowW42TheNewTagsAreRefused() {
    for (LeiosPrototype generation :
        new LeiosPrototype[] {LeiosPrototype.NONE, LeiosPrototype.W36}) {
      NodeQueryState state =
          new NodeQueryState() {
            @Override
            public byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
              throw new AssertionError("stake pool state was read at " + generation);
            }

            @Override
            public byte[] leiosCommitteeCbor() {
              throw new AssertionError("committee was read at " + generation);
            }
          };
      LocalStateQueryDispatcher dispatcher = dispatcher(state, () -> generation);
      UnsupportedOperationException pools =
          assertThrows(UnsupportedOperationException.class, () -> dispatcher.answer(POOLS_FALSE));
      assertTrue(pools.getMessage().contains("tag 40"), pools.getMessage());
      UnsupportedOperationException committee =
          assertThrows(UnsupportedOperationException.class, () -> dispatcher.answer(COMMITTEE));
      assertTrue(committee.getMessage().contains("tag 41"), committee.getMessage());
    }
  }

  /**
   * (−) With no ledger, W42 refuses tags 40 and 41. An empty map or an empty committee would tell
   * the client that the pools and the committee are empty.
   */
  @Test
  void w42RefusesWhenTheReaderHasNoLedger() {
    LocalStateQueryDispatcher dispatcher =
        dispatcher(NodeQueryState.GENESIS, () -> LeiosPrototype.W42);
    UnsupportedOperationException pools =
        assertThrows(UnsupportedOperationException.class, () -> dispatcher.answer(POOLS_FALSE));
    assertTrue(pools.getMessage().contains("tag 40"), pools.getMessage());
    UnsupportedOperationException committee =
        assertThrows(UnsupportedOperationException.class, () -> dispatcher.answer(COMMITTEE));
    assertTrue(committee.getMessage().contains("tag 41"), committee.getMessage());
  }

  /** (+) The maybe-set item and the bool are handed to the reader unchanged. */
  @Test
  void w42PassesTheStakePoolFilterAndTheDelegatorFlag() {
    AtomicBoolean include = new AtomicBoolean();
    AtomicReference<byte[]> filter = new AtomicReference<>();
    NodeQueryState state =
        new NodeQueryState() {
          @Override
          public byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
            filter.set(maybePoolIdSetCbor);
            include.set(includeDelegators);
            return includeDelegators ? new byte[] {0x01} : new byte[] {0x00};
          }
        };
    LocalStateQueryDispatcher dispatcher = dispatcher(state, () -> LeiosPrototype.W42);
    assertArrayEquals(HEX.parseHex("8100"), dispatcher.answer(POOLS_FALSE));
    assertFalse(include.get());
    assertArrayEquals(HEX.parseHex("80"), filter.get());
    assertArrayEquals(HEX.parseHex("8101"), dispatcher.answer(POOLS_TRUE));
    assertTrue(include.get());
  }

  /** (+) A reader that has built the committee is served inside {@code [1, result]}. */
  @Test
  void w42ServesTheReadersCommitteeBytes() {
    byte[] committee = HEX.parseHex("820080");
    NodeQueryState state =
        new NodeQueryState() {
          @Override
          public byte[] leiosCommitteeCbor() {
            return committee;
          }
        };
    assertArrayEquals(
        HEX.parseHex("81820080"), dispatcher(state, () -> LeiosPrototype.W42).answer(COMMITTEE));
  }

  /** A short inner array is refused by name, and only after the generation gate has passed. */
  @Test
  void aShortStakePoolQueryIsRefusedByName() {
    byte[] shortQuery = query("811828"); // [40], missing the set and the bool
    UnsupportedOperationException below =
        assertThrows(
            UnsupportedOperationException.class,
            () -> dispatcher(NodeQueryState.GENESIS, () -> LeiosPrototype.W36).answer(shortQuery));
    assertTrue(below.getMessage().contains("tag 40"), below.getMessage());
    UnsupportedOperationException armed =
        assertThrows(
            UnsupportedOperationException.class,
            () -> dispatcher(NodeQueryState.GENESIS, () -> LeiosPrototype.W42).answer(shortQuery));
    assertTrue(armed.getMessage().contains("GetStakePoolState"), armed.getMessage());
  }

  private static LocalStateQueryDispatcher dispatcher(
      NodeQueryState state, java.util.function.Supplier<LeiosPrototype> generation) {
    return new LocalStateQueryDispatcher(2, state, () -> Era.DIJKSTRA, null, null, generation);
  }
}
