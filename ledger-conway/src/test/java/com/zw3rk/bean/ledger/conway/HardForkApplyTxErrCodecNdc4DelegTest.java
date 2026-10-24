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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 DELEG: the three DELEG predicate failures the new rules raise, in the Conway and Dijkstra
 * envelopes. cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Deleg.hs:135-149} (encoder):
 * {@code StakeKeyNotRegisteredDELEG} is {@code [3, Credential]}, {@code
 * DelegateeDRepNotRegisteredDELEG} {@code [5, Credential]}, {@code
 * DelegateeStakePoolNotRegisteredDELEG} {@code [6, KeyHash]}; a credential is {@code [kind, hash]}
 * with {@code KeyHashObj} = 0. The expected tails are written by hand from those lines.
 */
final class HardForkApplyTxErrCodecNdc4DelegTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] HASH = filled(28, 0x11);
  private static final String KH = "581c" + "11".repeat(28);
  private static final ConwayApplyTxErr.Cred KEY = new ConwayApplyTxErr.Cred(0, HASH);

  @Test
  void theThreeDelegFailuresEndWithTheirUpstreamBytes() {
    assertTail(new ConwayApplyTxErr.StakeKeyNotRegistered(KEY), "8203" + "8200" + KH);
    assertTail(new ConwayApplyTxErr.DelegateeDRepNotRegistered(KEY), "8205" + "8200" + KH);
    assertTail(new ConwayApplyTxErr.DelegateeStakePoolNotRegistered(HASH), "8206" + KH);
  }

  @Test
  void aScriptCredentialIsKindOne() {
    assertTail(
        new ConwayApplyTxErr.DelegateeDRepNotRegistered(new ConwayApplyTxErr.Cred(1, HASH)),
        "8205" + "8201" + KH);
  }

  @Test
  void theConwayEnvelopeRoundTripsToTheSameFailure() {
    for (ConwayApplyTxErr failure :
        new ConwayApplyTxErr[] {
          new ConwayApplyTxErr.StakeKeyNotRegistered(KEY),
          new ConwayApplyTxErr.DelegateeDRepNotRegistered(KEY),
          new ConwayApplyTxErr.DelegateeStakePoolNotRegistered(HASH)
        }) {
      byte[] bytes = HardForkApplyTxErrCodec.encode(failure);
      ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(bytes).orElseThrow();
      assertEquals(failure.getClass(), decoded.getClass());
      assertArrayEquals(bytes, HardForkApplyTxErrCodec.encode(decoded), failure.toString());
    }
  }

  @Test
  void theDijkstraEnvelopeRoundTripsToTheSameFailure() {
    for (ConwayApplyTxErr failure :
        new ConwayApplyTxErr[] {
          new ConwayApplyTxErr.StakeKeyNotRegistered(KEY),
          new ConwayApplyTxErr.DelegateeDRepNotRegistered(KEY),
          new ConwayApplyTxErr.DelegateeStakePoolNotRegistered(HASH)
        }) {
      byte[] bytes = HardForkApplyTxErrCodec.encodeDijkstra(failure);
      ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(bytes).orElseThrow();
      assertEquals(failure.getClass(), decoded.getClass());
      assertArrayEquals(bytes, HardForkApplyTxErrCodec.encodeDijkstra(decoded), failure.toString());
    }
  }

  private static void assertTail(ConwayApplyTxErr failure, String tailHex) {
    byte[] tail = HEX.parseHex(tailHex);
    for (byte[] envelope :
        new byte[][] {
          HardForkApplyTxErrCodec.encode(failure), HardForkApplyTxErrCodec.encodeDijkstra(failure)
        }) {
      assertTrue(envelope.length > tail.length);
      assertArrayEquals(
          tail,
          Arrays.copyOfRange(envelope, envelope.length - tail.length, envelope.length),
          failure.toString());
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
