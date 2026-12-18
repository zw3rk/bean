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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The inbound listener hands a fetched transaction to its owner with the era arm it arrived under.
 * 2026-12-18 the relay's forward buffer got only the bytes, pushed the Dijkstra tx 4c9349b8 to the
 * producer under the Conway arm, and the producer refused it. An owner that does not take the arm
 * still gets the bytes.
 */
final class Regression_inbound_delivery_keeps_the_arm_4c9349b8 {

  private static InboundN2nListener.Settings settings(
      InboundN2nListener.TransactionDelivery delivery) {
    return new InboundN2nListener.Settings(
        0, 2, 1, false, false, true, false, 1, false, List.of(), false, Optional.of(delivery));
  }

  @Test
  void theArmReachesAnOwnerThatTakesIt() {
    byte[][] bytes = new byte[1][];
    AtomicInteger arm = new AtomicInteger(Integer.MIN_VALUE);
    var consumer =
        InboundN2nListener.transactionConsumer(
            settings(
                new InboundN2nListener.TransactionDelivery() {
                  @Override
                  public boolean hasTransaction(byte[] transactionId) {
                    return false;
                  }

                  @Override
                  public void deliver(byte[] rawCbor) {
                    throw new AssertionError("the arm-carrying delivery must be used");
                  }

                  @Override
                  public void deliver(byte[] rawCbor, int a) {
                    bytes[0] = rawCbor;
                    arm.set(a);
                  }
                }),
            ignored -> {});
    consumer.receive(new byte[] {1, 2, 3}, TxSubmission2.DIJKSTRA_ERA);
    assertEquals(TxSubmission2.DIJKSTRA_ERA, arm.get());
    assertArrayEquals(new byte[] {1, 2, 3}, bytes[0]);
    // A receive without an arm delivers -1 ("unknown").
    consumer.receive(new byte[] {4});
    assertEquals(-1, arm.get());
  }

  @Test
  void anOwnerWithoutTheArmStillGetsTheBytes() {
    byte[][] bytes = new byte[1][];
    var consumer =
        InboundN2nListener.transactionConsumer(
            settings(
                new InboundN2nListener.TransactionDelivery() {
                  @Override
                  public boolean hasTransaction(byte[] transactionId) {
                    return false;
                  }

                  @Override
                  public void deliver(byte[] rawCbor) {
                    bytes[0] = rawCbor;
                  }
                }),
            ignored -> {});
    consumer.receive(new byte[] {7}, TxSubmission2.DIJKSTRA_ERA);
    assertArrayEquals(new byte[] {7}, bytes[0]);
  }
}
