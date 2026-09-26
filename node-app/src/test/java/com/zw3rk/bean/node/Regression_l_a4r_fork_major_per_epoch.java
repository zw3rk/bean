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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression (L-A4r, 09-18 register): an isolated candidate validator was always armed with the
 * protocol major enacted on the live tip <em>now</em>, not the one in force for the epoch of the
 * block it judges. {@link AnchoredBranchLedger} documented the gap as its "known limit": a branch
 * that forks from before a hard-fork boundary the live tip has already crossed had its pre-boundary
 * blocks judged under the new major. That major gates builtin and language availability and the
 * phase-2 cost model, so the candidate's verdict could differ from the network's.
 *
 * <p>The protocol major is a protocol parameter and enacts at an epoch boundary, exactly like the
 * parameter changes {@link BlockValidator#protocolParamsForEpoch} already keeps per epoch. The fix
 * keeps the major in the same per-epoch history and arms each per-block fork from it.
 *
 * <p>Residual (documented, not fixed here): a candidate that crosses a boundary the live tip has
 * NOT yet crossed gets the latest known major for the new epoch, the same approximation {@link
 * BlockValidator#protocolParamsForEpoch} makes for the parameters.
 */
final class Regression_l_a4r_fork_major_per_epoch {

  private static final int OLD_MAJOR = 10;
  private static final int NEW_MAJOR = 11;
  private static final long HARD_FORK_EPOCH = 1_234;
  private static final ProtocolParams PARAMS = new ProtocolParams(44, 155_381);

  /** A live validator booted under OLD_MAJOR whose live tip then crossed a hard fork to NEW. */
  private static BlockValidator liveAfterHardFork() {
    AtomicInteger liveMajor = new AtomicInteger(OLD_MAJOR);
    BlockValidator v = new BlockValidator(new HashMap<>(), PARAMS, -1, true);
    v.setEnactedProtocolMajor(liveMajor::get);
    // The enact sink records the parameters and the major they carry, then the served pparams
    // (the live source) move to the new major.
    v.refreshProtocolParams(HARD_FORK_EPOCH, PARAMS, NEW_MAJOR);
    liveMajor.set(NEW_MAJOR);
    return v;
  }

  /** (−) A pre-boundary block of the candidate is judged under the major of ITS epoch. */
  @Test
  void aBlockBeforeTheHardForkIsJudgedUnderTheOldMajor() {
    BlockValidator v = liveAfterHardFork();
    assertEquals(NEW_MAJOR, v.enactedProtocolMajorOrDefault(), "precondition: the live tip moved");

    BlockValidator fork =
        v.forkForEpoch(HARD_FORK_EPOCH - 1, new HashMap<>(), null, null, null).orElseThrow();

    assertEquals(OLD_MAJOR, fork.enactedProtocolMajorOrDefault());
  }

  /** (+) A block at or after the boundary gets the new major. */
  @Test
  void aBlockAtOrAfterTheHardForkIsJudgedUnderTheNewMajor() {
    BlockValidator v = liveAfterHardFork();
    assertEquals(
        NEW_MAJOR,
        v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
    assertEquals(
        NEW_MAJOR,
        v.forkForEpoch(HARD_FORK_EPOCH + 1, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
  }

  /**
   * (+) With no enactment recorded after an epoch, the live major applies (unchanged behaviour).
   */
  @Test
  void withoutALaterEnactmentTheLiveMajorApplies() {
    AtomicInteger liveMajor = new AtomicInteger(OLD_MAJOR);
    BlockValidator v = new BlockValidator(new HashMap<>(), PARAMS, -1, true);
    v.setEnactedProtocolMajor(liveMajor::get);
    assertEquals(
        OLD_MAJOR,
        v.forkForEpoch(7, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
  }

  /** (+) The fork carries the parameters of its epoch too, as before. */
  @Test
  void theForkUsesTheParametersOfItsEpoch() {
    BlockValidator v = new BlockValidator(new HashMap<>(), PARAMS, -1, true);
    ProtocolParams later = new ProtocolParams(45, 155_381);
    v.refreshProtocolParams(HARD_FORK_EPOCH, later, NEW_MAJOR);
    assertEquals(PARAMS, v.protocolParamsForEpoch(HARD_FORK_EPOCH - 1).orElseThrow());
    assertEquals(later, v.protocolParamsForEpoch(HARD_FORK_EPOCH).orElseThrow());
  }
}
