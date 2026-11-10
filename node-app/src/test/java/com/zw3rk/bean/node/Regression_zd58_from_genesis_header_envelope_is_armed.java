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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD58: a snapshot-less (from-genesis) boot never armed K-OBSOLETE (the enacted protocol major) or
 * HDR27-1 (the max header size) on its header validators, because both were read only from a
 * snapshot's served pparams. The from-genesis parameter follower is now their source: {@link
 * LedgerStage#armHeaderEnvelope} binds it into the chain query state, and the per-peer validator
 * factory arms both from there. Both checks are upstream's unconditional envelope checks.
 */
final class Regression_zd58_from_genesis_header_envelope_is_armed {

  private static PraosNonces seed() {
    byte[] n = new byte[32];
    Arrays.fill(n, (byte) 1);
    return new PraosNonces(
        new Nonce(n), new Nonce(n), new Nonce(n), new Nonce(n), new Nonce(n));
  }

  private static PeerHeaderValidator validator(ChainNodeQueryState chain) {
    return MultiPeerFollowBoot.validatorFactory(
            seed(),
            0L,
            new HashMap<>(),
            0L,
            new PoolDistribution(List.of(), 0L),
            EpochSchedule.forNetwork("preview"),
            new PraosParams(10, Ratio.of(3, 10), 129_600L, 62),
            null,
            null,
            chain,
            null,
            null)
        .get();
  }

  private static FromGenesisParamFollower follower() throws Exception {
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    return FromGenesisParamFollower.armForTesting(B4Rig.b1State(), mempool);
  }

  /** (+) with a follower both sources are bound and the validators are armed from them. */
  @Test
  void aFromGenesisBootArmsBothEnvelopeChecks() throws Exception {
    ChainNodeQueryState chain = new ChainNodeQueryState(null);
    LedgerStage.armHeaderEnvelope(follower(), chain, null);

    assertTrue(chain.enactedProtocolMajorSource().getAsLong() > 0, "the enacted major is read");
    assertTrue(chain.maxBlockHeaderSizeSource().getAsLong() > 0, "the header bound is read");
    assertTrue(validator(chain).headerEnvelopeArmed(), "the per-peer validators are armed");
  }

  /** (-) with no follower nothing is bound (a WARNING says so) and the validators stay unarmed. */
  @Test
  void withoutAFollowerTheChecksStayUnarmed() {
    ChainNodeQueryState chain = new ChainNodeQueryState(null);
    LedgerStage.armHeaderEnvelope(null, chain, null);

    assertNull(chain.enactedProtocolMajorSource());
    assertNull(chain.maxBlockHeaderSizeSource());
    assertFalse(validator(chain).headerEnvelopeArmed());
    assertFalse(validator(null).headerEnvelopeArmed());
  }

  /** The single-peer header monitor takes the same enacted-major source. */
  @Test
  void theEnactedMajorIsTheFolderMajorAtTheFollowersEpoch() throws Exception {
    FromGenesisParamFollower f = follower();
    assertEquals(
        com.zw3rk.bean.ledger.conway.Enact.protocolVersionOf(
                f.state().enactedArrayFor(f.currentEpoch()))
            .major(),
        f.enactedProtocolMajor().getAsLong());
  }
}
