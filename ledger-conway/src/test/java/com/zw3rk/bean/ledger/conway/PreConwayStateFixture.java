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

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.util.Map;

/**
 * Test fixture: the pre-Conway tally state of a network that names its genesis keys, and the fold
 * of an update those keys' delegates signed.
 *
 * <p>For the tests of the routing, the tally and the codec of {@link PreConwayUpdateState}, which
 * fold synthetic {@link Update}s and are not about who signed them. They say which keys are the
 * genesis keys of their network; this fixture gives genesis key {@code i} the signing key number
 * {@code FIRST_DELEGATE + i} of {@link GenesisKeysFixture} as its delegate, and has all of them
 * sign the transaction of every update it folds.
 */
public final class PreConwayStateFixture {

  /** The key number that signs for the first genesis key; at most {@link #MAX_GENESIS_KEYS}. */
  public static final int FIRST_DELEGATE = 1;

  /** The most genesis keys a network of this fixture names. */
  public static final int MAX_GENESIS_KEYS = 7;

  private PreConwayStateFixture() {}

  /** The genesis delegations of {@code genesisKeys}, the {@code i}th to delegate number i. */
  public static GenesisDelegations delegations(String... genesisKeys) {
    if (genesisKeys.length > MAX_GENESIS_KEYS) {
      throw new IllegalArgumentException("at most " + MAX_GENESIS_KEYS + " genesis keys");
    }
    return GenesisAuthorityFixture.delegations(FIRST_DELEGATE, genesisKeys);
  }

  /** The witnesses of a transaction every delegate of the fixture signed. */
  public static GenesisDelegations.Witnesses signedByEveryDelegate() {
    return GenesisAuthorityFixture.signedByKeys(
        FIRST_DELEGATE, FIRST_DELEGATE + MAX_GENESIS_KEYS - 1);
  }

  /** {@link PreConwayUpdateState#initial} for a network whose genesis keys are these. */
  public static PreConwayUpdateState initial(
      long securityParam, Ratio activeSlotCoeff, long updateQuorum, String... genesisKeys) {
    return PreConwayUpdateState.initial(
        securityParam, activeSlotCoeff, updateQuorum, delegations(genesisKeys));
  }

  /** {@link PreConwayUpdateState#restore} of a state that names no genesis key. */
  public static PreConwayUpdateState restore(
      long stabilityWindow,
      long updateQuorum,
      Map<String, ParamsUpdate> proposals,
      Map<String, ParamsUpdate> futureProposals) {
    return PreConwayUpdateState.restore(
        stabilityWindow, updateQuorum, proposals, futureProposals, GenesisDelegations.NONE);
  }

  /**
   * {@link PreConwayUpdateState#collect} of {@code update}, as the update of a transaction every
   * delegate of the fixture signed.
   */
  public static PreConwayUpdateState collect(
      PreConwayUpdateState state,
      Update update,
      long blockSlot,
      long currentEpoch,
      long firstSlotNextEpoch) {
    return state.collect(
        update, signedByEveryDelegate(), blockSlot, currentEpoch, firstSlotNextEpoch);
  }
}
