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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD82: the N2C socket is served from stage 3, the ledger is bound in stages 5 to 8. A query that
 * needs the ledger and arrives in between used to be answered from nothing (an empty
 * "unregistered" for tag 10) or refused with a mux-closing exception (tags 40/41). It is now
 * parked until the boot binds the ledger and then answered; queries that need no ledger answer at
 * once. Upstream never serves N2C before its ledger exists ({@code Node.hs:572, :646, :692}).
 */
final class Regression_zd82_ledger_queries_park_until_the_ledger_is_bound {

  /**
   * Own threads for the parked queries: on a 2-core CI runner the common pool has one worker, so a
   * second query would never start and its "parked" check would pass without being tested.
   */
  private final ExecutorService pool = Executors.newCachedThreadPool();

  @AfterEach
  void stopPool() {
    pool.shutdownNow();
  }

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] query(String innerHex) {
    return HEX.parseHex("820082008207" + innerHex);
  }

  private static final byte[] POOLS = query("83182880f4"); // [40, [], false]
  private static final byte[] COMMITTEE = query("811829"); // [41]
  private static final byte[] DELEGATIONS = query("820a80"); // [10, []]
  private static final byte[] POOL_STATE = query("8209821380"); // GetCBOR [19, []]
  private static final byte[] EPOCH_NO = query("8101"); // [1]

  /** A state whose ledger answers appear only once {@code bound} is set. */
  private static final class LateLedger implements NodeQueryState {
    final LedgerBindLatch latch = new LedgerBindLatch();
    final AtomicBoolean bound = new AtomicBoolean();

    LateLedger() {
      latch.expect();
    }

    @Override
    public LedgerBindLatch ledgerBind() {
      return latch;
    }

    @Override
    public byte[] stakePoolStateCbor(byte[] maybePoolIdSetCbor, boolean includeDelegators) {
      return bound.get() ? new byte[] {0x00} : null;
    }

    @Override
    public byte[] leiosCommitteeCbor() {
      return bound.get() ? new byte[] {0x01} : null;
    }

    @Override
    public byte[] delegationsAndRewardsCbor(byte[] stakeCredSetCbor) {
      return bound.get() ? new byte[] {(byte) 0x82, (byte) 0xA1, 0x01, 0x02, (byte) 0xA0} : null;
    }

    @Override
    public byte[] poolStateCbor(byte[] maybePoolIdSetCbor) {
      return bound.get() ? new byte[] {(byte) 0xD8, 0x18, 0x41, 0x00} : null;
    }

    void bind() {
      bound.set(true);
      latch.resolve();
    }
  }

  private static LocalStateQueryDispatcher dispatcher(NodeQueryState state) {
    return new LocalStateQueryDispatcher(
        2, state, () -> Era.DIJKSTRA, null, null, () -> LeiosPrototype.W42);
  }

  private static void assertParked(CompletableFuture<byte[]> answer) throws Exception {
    Thread.sleep(250);
    assertFalse(answer.isDone(), "the query is parked, not answered or refused");
  }

  /** (-) Tags 40 and 41 are parked, then answered, instead of closing the connection. */
  @Test
  @Timeout(30)
  void theLeiosTagsWaitForTheBindAndAreThenAnswered() throws Exception {
    LateLedger state = new LateLedger();
    LocalStateQueryDispatcher d = dispatcher(state);
    CompletableFuture<byte[]> pools = CompletableFuture.supplyAsync(() -> d.answer(POOLS), pool);
    CompletableFuture<byte[]> committee =
        CompletableFuture.supplyAsync(() -> d.answer(COMMITTEE), pool);
    assertParked(pools);
    assertParked(committee);
    state.bind();
    assertArrayEquals(HEX.parseHex("8100"), pools.get(10, TimeUnit.SECONDS));
    assertArrayEquals(HEX.parseHex("8101"), committee.get(10, TimeUnit.SECONDS));
  }

  /** (-) A staking query is not answered with the empty "unregistered" before the bind. */
  @Test
  @Timeout(30)
  void aStakingQueryWaitsInsteadOfAnsweringEmpty() throws Exception {
    LateLedger state = new LateLedger();
    LocalStateQueryDispatcher d = dispatcher(state);
    CompletableFuture<byte[]> answer =
        CompletableFuture.supplyAsync(() -> d.answer(DELEGATIONS), pool);
    assertParked(answer);
    state.bind();
    assertArrayEquals(
        HEX.parseHex("8182a10102a0"), answer.get(10, TimeUnit.SECONDS), "the bound answer");
  }

  /** (-) The GetCBOR-wrapped pool-state query parks too. */
  @Test
  @Timeout(30)
  void theWrappedPoolStateQueryWaits() throws Exception {
    LateLedger state = new LateLedger();
    LocalStateQueryDispatcher d = dispatcher(state);
    CompletableFuture<byte[]> answer =
        CompletableFuture.supplyAsync(() -> d.answer(POOL_STATE), pool);
    assertParked(answer);
    state.bind();
    answer.get(10, TimeUnit.SECONDS);
  }

  /** (+) A query that needs no ledger answers at once while the bind is pending. */
  @Test
  @Timeout(30)
  void aQueryThatNeedsNoLedgerIsNeverParked() throws Exception {
    LateLedger state = new LateLedger();
    LocalStateQueryDispatcher d = dispatcher(state);
    assertTrue(state.latch.isPending());
    CompletableFuture<byte[]> epoch = CompletableFuture.supplyAsync(() -> d.answer(EPOCH_NO), pool);
    epoch.get(5, TimeUnit.SECONDS);
  }

  /** (+) Once the bind is resolved with no ledger, tags 40/41 are refused as before. */
  @Test
  @Timeout(30)
  void aResolvedBindWithNoLedgerKeepsTheOldRefusal() {
    LateLedger state = new LateLedger();
    state.latch.resolve(); // the boot decided there is no ledger to bind
    assertThrows(UnsupportedOperationException.class, () -> dispatcher(state).answer(POOLS));
  }

  /** (+) A state that never expected a bind is never parked (replay tools, tests). */
  @Test
  @Timeout(30)
  void aStateWithoutAnExpectedBindAnswersImmediately() {
    assertThrows(
        UnsupportedOperationException.class,
        () -> dispatcher(NodeQueryState.GENESIS).answer(POOLS));
  }
}
