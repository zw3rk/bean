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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CON3-3: {@code PeerHeaderValidator.verifyAndApply} computed {@code distributionInForce} as {@code
 * !livePd.get().pools().isEmpty()}, conflating an <em>unavailable</em> distribution (the live
 * source not answering this epoch) with a <em>settled empty</em> one (zero active pools). In an
 * epoch whose settled stake snapshot has no active pools, both the absent-issuer ({@code
 * VRFKeyUnknown}) and leadership checks were skipped, so headers forged by unregistered pools were
 * admitted on their crypto chain alone.
 *
 * <p>The adversarial case below fails pre-fix (the header is admitted, leadership skipped) and
 * passes post-fix (refused as issuer-absent); the controls pass both pre- and post-fix.
 */
final class Regression_con3_3_settled_empty_distribution_is_in_force {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A stub crypto chain that accepts and records whether leadership was judged. */
  private static final class StubCrypto implements PeerHeaderValidator.HeaderCrypto {
    final List<Boolean> leadershipSeen = new ArrayList<>();

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      leadershipSeen.add(checkLeadership);
      return true;
    }
  }

  private static BlockHeader header(long slot, byte[] issuer, long opcert, int vrf, int rawSeed) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) rawSeed, (byte) slot});
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static PeerHeaderValidator validator(
      StubCrypto crypto, Map<String, PoolDistribution.PoolStake> snapshotStake) {
    return new PeerHeaderValidator(
        seed(),
        0L,
        new HashMap<>(),
        0L,
        snapshotStake,
        TEN_SLOT_EPOCHS,
        2L,
        crypto,
        100,
        PeerHeaderValidator.LeadershipMode.ENFORCE,
        Ratio.ONE);
  }

  @Test
  void anAnsweredButEmptyLiveDistributionRefusesTheAbsentIssuer() {
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, Map.of());
    // The live source ANSWERS epoch 0 with a settled distribution that holds no pools; the
    // default settled frontier (Long.MAX_VALUE) covers epoch 0.
    v.setLiveDistribution(
        epoch -> epoch == 0L ? Optional.of(new PoolDistribution(List.of(), 0L)) : Optional.empty());
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    v.setViolationLog(ProtocolViolationLog.counting(seen::set));

    assertFalse(
        v.verify(header(5, ISSUER_A, 0, 0x20, 1)),
        "a header from a pool absent from the settled empty distribution is refused");
    assertEquals(
        List.of(true), crypto.leadershipSeen, "leadership is judged, not skipped, when in force");
    assertTrue(
        seen.get() != null && seen.get().detail().contains("VRFKeyUnknown"),
        "the refusal names the absent issuer, not a failed proof: " + seen.get());
  }

  @Test
  void anUnansweredLiveEpochStillSkips() {
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, Map.of());
    v.setLiveDistribution(epoch -> Optional.empty());

    assertTrue(
        v.verify(header(15, ISSUER_A, 0, 0x20, 1)),
        "no distribution in force past the snapshot epoch: not judged");
    assertEquals(List.of(false), crypto.leadershipSeen);
  }

  @Test
  void aPresentIssuerInANonEmptyDistributionIsStillAdmitted() {
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, Map.of());
    PoolDistribution live =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)), 100);
    v.setLiveDistribution(epoch -> epoch == 0L ? Optional.of(live) : Optional.empty());

    assertTrue(
        v.verify(header(5, ISSUER_A, 0, 0x20, 1)),
        "a member of the distribution is judged, not refused");
    assertEquals(List.of(true), crypto.leadershipSeen);
  }
}
