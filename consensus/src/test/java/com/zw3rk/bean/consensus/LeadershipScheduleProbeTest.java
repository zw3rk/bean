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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The offline probe is the exact bounded sweep of the production forge predicate. */
final class LeadershipScheduleProbeTest {

  @Test
  void matchesBlockForgeExactlyAcrossDeterministicFixtures() {
    for (int fixture = 1; fixture <= 3; fixture++) {
      byte[] eta = bytes(fixture, 32);
      byte[] sk = SodiumVrf.keypairFromSeed(bytes(10 + fixture, SodiumVrf.SEED_SIZE)).secretKey();
      Ratio sigma = Ratio.of(fixture, 5);
      Ratio f = Ratio.of(1, 20);
      long from = 1_000L * fixture;
      long to = from + 64;
      List<Long> expected = new ArrayList<>();
      for (long slot = from; slot < to; slot++) {
        if (BlockForge.leadsSlot(slot, eta, sk, sigma, f)) {
          expected.add(slot);
        }
      }

      LeadershipScheduleProbe.Result result =
          LeadershipScheduleProbe.probe(
              new LeadershipScheduleProbe.Request(from, to, eta, sk, sigma, f));

      assertEquals(expected, result.leaderSlots(), "fixture " + fixture);
    }
  }

  @Test
  void rangeIsHalfOpenAndAnEmptyRangeDoesNoWork() {
    byte[] eta = bytes(1, 32);
    byte[] sk = SodiumVrf.keypairFromSeed(bytes(2, SodiumVrf.SEED_SIZE)).secretKey();
    LeadershipScheduleProbe.Result one =
        LeadershipScheduleProbe.probe(
            new LeadershipScheduleProbe.Request(77, 78, eta, sk, Ratio.ONE, Ratio.ONE));
    assertEquals(List.of(77L), one.leaderSlots(), "f=1 and sigma>0 leads the sole included slot");
    assertEquals(
        List.of(),
        LeadershipScheduleProbe.probe(
                new LeadershipScheduleProbe.Request(78, 78, eta, sk, Ratio.ONE, Ratio.ONE))
            .leaderSlots());
  }

  @Test
  void requestAndResultAreImmutableAndDefensivelyCopied() {
    byte[] eta = bytes(1, 32);
    byte[] sk = SodiumVrf.keypairFromSeed(bytes(2, SodiumVrf.SEED_SIZE)).secretKey();
    byte[] expectedEta = eta.clone();
    byte[] expectedSk = sk.clone();
    LeadershipScheduleProbe.Request request =
        new LeadershipScheduleProbe.Request(1, 2, eta, sk, Ratio.ONE, Ratio.ONE);
    eta[0] = 99;
    sk[0] = 99;
    request.epochNonce()[1] = 99;
    request.vrfSecretKey()[1] = 99;
    assertArrayEquals(expectedEta, request.epochNonce());
    assertArrayEquals(expectedSk, request.vrfSecretKey());

    LeadershipScheduleProbe.Result result = new LeadershipScheduleProbe.Result(List.of(1L));
    assertThrows(UnsupportedOperationException.class, () -> result.leaderSlots().add(2L));
  }

  @Test
  void requestUsesArrayContentValueSemantics() {
    byte[] eta = bytes(1, 32);
    byte[] sk = SodiumVrf.keypairFromSeed(bytes(2, SodiumVrf.SEED_SIZE)).secretKey();
    LeadershipScheduleProbe.Request left =
        new LeadershipScheduleProbe.Request(
            1, 2, eta.clone(), sk.clone(), Ratio.ONE, Ratio.of(1, 20));
    LeadershipScheduleProbe.Request equal =
        new LeadershipScheduleProbe.Request(
            1, 2, eta.clone(), sk.clone(), Ratio.ONE, Ratio.of(1, 20));
    LeadershipScheduleProbe.Request different =
        new LeadershipScheduleProbe.Request(
            1, 2, bytes(9, 32), sk.clone(), Ratio.ONE, Ratio.of(1, 20));

    assertEquals(left, equal);
    assertEquals(left.hashCode(), equal.hashCode());
    org.junit.jupiter.api.Assertions.assertNotEquals(left, different);
  }

  @Test
  void rejectsInvalidRangesKeyMaterialAndProbabilities() {
    byte[] eta = bytes(1, 32);
    byte[] sk = SodiumVrf.keypairFromSeed(bytes(2, SodiumVrf.SEED_SIZE)).secretKey();
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeadershipScheduleProbe.Request(-1, 0, eta, sk, Ratio.ONE, Ratio.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeadershipScheduleProbe.Request(2, 1, eta, sk, Ratio.ONE, Ratio.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeadershipScheduleProbe.Request(1, 2, new byte[31], sk, Ratio.ONE, Ratio.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeadershipScheduleProbe.Request(1, 2, eta, new byte[63], Ratio.ONE, Ratio.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeadershipScheduleProbe.Request(1, 2, eta, sk, Ratio.of(-1, 2), Ratio.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeadershipScheduleProbe.Request(1, 2, eta, sk, Ratio.ONE, Ratio.of(2, 1)));
  }

  private static byte[] bytes(int first, int length) {
    byte[] value = new byte[length];
    for (int i = 0; i < length; i++) {
      value[i] = (byte) (first + i);
    }
    return value;
  }
}
