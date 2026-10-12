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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import java.lang.management.ManagementFactory;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for the cold-boot replay ({@code reports/FS-P1.md}): folding one block's certificates
 * must not copy the vote-delegation state. Mainnet holds about 280,000 vote delegations; the fold
 * copied the forward map, the registered set and the reverse index for every block that carried a
 * certificate, which was nine tenths of the replay.
 *
 * <p>The test measures bytes allocated, not time: the number does not depend on the load of the
 * machine. A fold that copies 200,000 delegations allocates tens of megabytes; one that shares
 * structure allocates a few kilobytes per certificate. The bound sits between the two with a wide
 * margin on both sides.
 */
final class VoteDelegationStateFoldCostTest {

  private static final int DELEGATIONS = 200_000;
  private static final int DREPS = 500;

  /** Far above a structure-sharing fold of three certificates, far below one copy of the state. */
  private static final long BOUND_BYTES = 512 * 1024;

  @Test
  void foldingOneBlockAllocatesInProportionToItsCertificatesNotToTheState() {
    com.sun.management.ThreadMXBean threads =
        ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean t ? t : null;
    assumeTrue(
        threads != null
            && threads.isThreadAllocatedMemorySupported()
            && threads.isThreadAllocatedMemoryEnabled(),
        "this JVM does not report the bytes a thread allocates");

    Map<Credential, DRep> delegations = new HashMap<>();
    Set<Credential> registered = new HashSet<>();
    for (int d = 0; d < DREPS; d++) {
      registered.add(credential(1_000_000 + d));
    }
    for (int s = 0; s < DELEGATIONS; s++) {
      delegations.put(credential(s), new DRep.Credentialed(credential(1_000_000 + s % DREPS)));
    }
    VoteDelegationState state = VoteDelegationState.restore(delegations, registered);
    assertEquals(DELEGATIONS, state.delegations().size());
    assertEquals(DELEGATIONS / DREPS, state.delegatorsOf(credential(1_000_000)).size());

    // One block: a new delegation, a move from one DRep to another, a DRep registration.
    List<TxDelegations> block =
        List.of(
            new TxDelegations(
                List.of(
                    new VoteDelegation(
                        credential(DELEGATIONS + 7), new DRep.Credentialed(credential(1_000_003))),
                    new VoteDelegation(
                        credential(42), new DRep.Credentialed(credential(1_000_004)))),
                List.of(credential(2_000_000)),
                List.of()));

    // Warm the path once (class loading, the first resolution of the switch) before measuring.
    state.applyAll(block, VoteDelegationState.POST_BOOTSTRAP_MAJOR);

    long before = threads.getCurrentThreadAllocatedBytes();
    VoteDelegationState folded = state.applyAll(block, VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    long allocated = threads.getCurrentThreadAllocatedBytes() - before;

    assertTrue(
        allocated < BOUND_BYTES,
        "one block with three certificates allocated "
            + allocated
            + " bytes on a state of "
            + DELEGATIONS
            + " delegations: the fold copies the state");

    // And it did the work: the new state has the block's effects, the old state does not.
    assertEquals(DELEGATIONS + 1, folded.delegations().size());
    assertEquals(
        new DRep.Credentialed(credential(1_000_004)),
        folded.delegationOf(credential(42)).orElseThrow());
    assertTrue(folded.delegatorsOf(credential(1_000_004)).contains(credential(42)));
    assertTrue(!folded.delegatorsOf(credential(1_000_000 + 42 % DREPS)).contains(credential(42)));
    assertTrue(folded.isRegistered(credential(2_000_000)));
    assertEquals(DELEGATIONS, state.delegations().size());
    assertEquals(
        new DRep.Credentialed(credential(1_000_000 + 42 % DREPS)),
        state.delegationOf(credential(42)).orElseThrow());
    assertTrue(!state.isRegistered(credential(2_000_000)));
  }

  private static Credential credential(int n) {
    byte[] hash = new byte[28];
    // A cheap scramble so the bytes, and with them the hash codes, are well spread.
    long x = n * 0x9E3779B97F4A7C15L + 0x2545F4914F6CDD1DL;
    for (int i = 0; i < 28; i++) {
      x ^= x >>> 29;
      x *= 0xBF58476D1CE4E5B9L;
      hash[i] = (byte) (x >>> 56);
    }
    return Credential.keyHash(hash);
  }
}
