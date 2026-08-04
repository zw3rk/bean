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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #202 — <b>characterisation, not a fix.</b> Two checks upstream's Praos header validation performs
 * and bean's does not. Filed while re-reading the leadership path for #156's Gate 3, because
 * flipping {@code peer.leadership=enforce} without them would buy less safety than it appears to.
 *
 * <p>Pinned upstream, {@code ouroboros-consensus}
 * {@code ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs},
 * {@code doValidateVRFSignature} (lines 579-595):
 *
 * <pre>{@code
 * doValidateVRFSignature eta0 pd f b = do
 *   case Map.lookup hk pd of
 *     Nothing -> throwError $ VRFKeyUnknown hk                        -- (1)
 *     Just (SL.IndividualPoolStake sigma _totalPoolStake vrfHK) -> do
 *       let vrfHKStake = vrfHK
 *           vrfHKBlock = VRF.hashVerKeyVRF vrfK
 *       vrfHKStake == vrfHKBlock ?! VRFKeyWrongVRFKey hk vrfHKStake vrfHKBlock   -- (2)
 *       ...
 *       checkLeaderNatValue vrfLeaderVal sigma f ?! VRFLeaderValueTooBig ...
 * }</pre>
 *
 * <p>The same two appear in cardano-ledger's TPraos rule
 * ({@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:209-218},
 * {@code praosVrfChecks}), so this is not a Praos-vs-TPraos difference.
 *
 * <p><b>(1) Unknown issuer.</b> Upstream <em>rejects</em> a header whose issuer is absent from the
 * stake distribution. bean's {@code PeerHeaderValidator.verify} leaves {@code stake == null},
 * computes {@code leadershipApplicable = stake != null && …} and therefore passes {@code
 * checkLeadership=false} into the crypto chain — so <b>even in ENFORCE the header is admitted on
 * op-cert/KES/VRF alone</b>, with no stake assertion whatsoever. This is deliberate as far as it
 * goes (the same carve-out lets the follow validate headers past the snapshot epoch before the σ
 * pipeline is exact) but it is strictly weaker than upstream, and it means "ENFORCE is on" does not
 * imply "every header was stake-checked".
 *
 * <p><b>(2) VRF key binding.</b> {@code HeaderValidator.verify} verifies the VRF certificate with
 * the verification key <em>carried in the header itself</em> and never checks that it hashes to the
 * VRF key the pool registered. {@link PoolDistribution.PoolStake} carries that hash — it is decoded
 * from the snapshot and simply never consumed. Without the binding, a pool holding its own cold key
 * may sign headers under a VRF key of its choosing, which is exactly the key-grinding upstream's
 * {@code VRFKeyWrongVRFKey} exists to prevent.
 *
 * <p>Both are recorded here as the behaviour that exists today, so the gap is visible and cannot
 * close or widen silently. Closing (2) needs a VRF verification-key accessor on the header path;
 * closing (1) is a follow-path rejection policy change and carries the exact wedge risk #156 is
 * about, so lode/plan/leadership-enforcement-flip.md gates it behind its own rollout.
 */
final class Regression_202_peer_header_vrf_key_binding_gap {

  @Test
  @DisplayName("PoolStake carries the registered VRF key hash — nothing in the header path reads it")
  void theRegisteredVrfKeyHashIsCarriedButUnused() {
    // The field exists on the distribution bean already builds for every epoch...
    PoolDistribution.PoolStake stake =
        new PoolDistribution.PoolStake(new byte[28], new byte[32], 1, 100, 1_000);
    assertTrue(stake.vrfKeyHash().length == 32, "the registered VRF key hash is decoded and carried");

    // ...and HeaderValidator.verify has no parameter it could arrive through: its widest overload
    // takes (header, epochNonce, sigma, activeSlotCoeff, slotsPerKesPeriod, maxKesEvolutions,
    // checkLeadership) — σ, but never the pool's registered VRF key hash. That absence IS the gap.
    boolean anyOverloadTakesTheVrfHash =
        Arrays.stream(HeaderValidator.class.getMethods())
            .filter(m -> m.getName().equals("verify"))
            .anyMatch(Regression_202_peer_header_vrf_key_binding_gap::mentionsTwoByteArrays);
    assertFalse(
        anyOverloadTakesTheVrfHash,
        "no verify overload can bind the header's VRF key to the registered one (upstream"
            + " doValidateVRFSignature does: vrfHKStake == hashVerKeyVRF vrfK)");
  }

  /**
   * Whether a {@code verify} overload takes a second {@code byte[]} beyond the header and the epoch
   * nonce — the shape a registered-VRF-key-hash parameter would have to take.
   */
  private static boolean mentionsTwoByteArrays(Method verify) {
    long byteArrays =
        Arrays.stream(verify.getParameterTypes()).filter(t -> t == byte[].class).count();
    return byteArrays > 2;
  }
}
