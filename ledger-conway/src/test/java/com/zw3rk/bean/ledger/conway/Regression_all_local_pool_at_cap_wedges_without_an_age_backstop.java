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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>An all-local mempool at the tx-count cap refuses EVERYTHING, forever.</b>
 *
 * <p>Observed on the magic-164 producer, 2026-08-29. Under an all-local submission flood the pool
 * filled to its 10 000 cap with nothing but {@code origin=local} transactions. The shed policy
 * evicts only NON-local entries — "a local-origin transaction is never shed to make room" — so no
 * victim existed and every later admission was rejected:
 *
 * <pre>
 *   [n2c-submit] REJECTED: mempool tx-count budget exceeded (10000);
 *                          no non-local transaction available to shed
 * </pre>
 *
 * <p>181 330 rejections and 0 acceptances in one log window, sustained at ~420/s. The damage is not
 * the refused local flood — that is backpressure working. The damage is that the SAME rule refuses
 * RELAYED transactions too, so the node stopped accepting network traffic altogether and stopped
 * pulling over N2N. With {@link Mempool#setMaxAgeSlots(long)} left at its default 0 ("keeps all")
 * nothing aged out either: the pool sat at {@code kept=10000 dropped=0} across four minutes of
 * direct sampling, drainable only by the node forging its own blocks.
 *
 * <p>(&minus;) pins the wedge: at the cap, all-local, a relayed transaction is refused and the age
 * backstop being disabled leaves the pool full no matter how much time passes. (+) pins the escape:
 * with the backstop armed, a revalidate past the age window drains the stale local entries and the
 * pool accepts again — no restart required.
 *
 * <p>This is a BACKSTOP, not a fix for the shed policy. Whether an all-local pool should be able to
 * shed its own oldest entries is a separate question about the policy itself.
 */
final class Regression_all_local_pool_at_cap_wedges_without_an_age_backstop {

  private static final int CAP = 200;

  @Test
  @DisplayName("(-) all-local at the cap: a RELAYED tx is refused and time alone never frees space")
  void allLocalAtTheCapRefusesRelayedTrafficAndNeverAgesOut() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Owner Decision 5B arms the bounded I6+I8 shed by default; these wedge pins need the
    // pre-5B posture (both disarmed).
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(CAP);
    mempool.setCurrentSlot(0);
    fillWithLocal(mempool);

    // A RELAYED submission — network traffic, not the flood — is refused by the same rule. This is
    // the part that takes the node off the network, not just off its own submitter.
    Mempool.Result relayed = mempool.admit(standaloneTx(input(CAP + 1)), false);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class, relayed, "a relayed tx is refused by the all-local cap");
    assertTrue(
        rejected.reason().contains("no non-local transaction available to shed"),
        "refused for want of a shed victim, not for any property of the tx: " + rejected.reason());

    // Time does not help: the age backstop is disabled by default, so a revalidate an epoch later
    // drops nothing and the pool is still full.
    mempool.setCurrentSlot(1_000_000);
    mempool.revalidate();
    assertEquals(CAP, mempool.size(), "TTL disabled ⇒ the pool never drains on its own");
    assertInstanceOf(
        Mempool.Rejected.class,
        mempool.admit(standaloneTx(input(CAP + 2)), false),
        "still wedged after a million slots");
  }

  @Test
  @DisplayName("(+) the age backstop drains a wedged all-local pool and admission recovers")
  void theAgeBackstopUnwedgesAnAllLocalPool() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Pre-5B posture; the default I6 shed would admit at the cap. See above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(CAP);
    mempool.setMaxAgeSlots(100);
    mempool.setCurrentSlot(0);
    fillWithLocal(mempool);
    assertInstanceOf(
        Mempool.Rejected.class,
        mempool.admit(standaloneTx(input(CAP + 1)), false),
        "wedged while every entry is inside the age window");

    // Past the window, the backstop drops the stale local entries on the next revalidate.
    mempool.setCurrentSlot(1_000);
    mempool.revalidate();
    assertEquals(0, mempool.size(), "entries older than the backstop are dropped");

    // And the node accepts network traffic again, without a restart.
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTx(input(CAP + 3)), false),
        "a relayed tx is admitted once the backstop has freed space");
  }

  @Test
  @DisplayName("(+) the backstop keeps fresh entries — it must not empty a healthy pool")
  void theBackstopKeepsEntriesInsideTheWindow() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    // Pre-5B posture; the default I6 shed would admit at the cap. See above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(CAP);
    mempool.setMaxAgeSlots(100);
    mempool.setCurrentSlot(0);
    fillWithLocal(mempool);

    mempool.setCurrentSlot(50); // inside the 100-slot window
    mempool.revalidate();
    assertEquals(CAP, mempool.size(), "a backstop must not drop transactions still in their window");
  }

  private static void fillWithLocal(Mempool mempool) {
    for (int i = 0; i < CAP; i++) {
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool.admit(standaloneTx(input(i)), true),
          "filled to the cap with LOCAL-origin transactions");
    }
    assertEquals(CAP, mempool.size(), "at the cap");
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return id;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
