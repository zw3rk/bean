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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #202 / K-VRFBIND — the header's VRF verification key must hash to the VRF key the pool
 * <em>registered</em>, not merely verify the proof it carries.
 *
 * <p>Upstream, {@code ouroboros-consensus} {@code Praos.hs} {@code doValidateVRFSignature}:
 *
 * <pre>{@code
 * Just (SL.IndividualPoolStake sigma _totalPoolStake vrfHK) -> do
 *   let vrfHKStake = vrfHK
 *       vrfHKBlock = VRF.hashVerKeyVRF vrfK
 *   vrfHKStake == vrfHKBlock ?! VRFKeyWrongVRFKey hk vrfHKStake vrfHKBlock
 * }</pre>
 *
 * <p><b>The attack this closes.</b> A registered pool holds its own cold key (so the operational
 * certificate verifies) and its own KES key (so the header signature verifies). Nothing in the
 * remaining chain tied the VRF keypair to the one on-chain, so the pool could grind VRF keypairs
 * offline — microseconds each — keep the one whose output wins the slot, and sign a header with it.
 * Every honest node rejects such a header with {@code VRFKeyWrongVRFKey}; bean accepted it, and
 * would have followed a chain built from them.
 *
 * <p><b>Why {@code null} still means "do not bind".</b> The binding is asserted only when the
 * caller actually knows the issuer's registered hash — i.e. when the issuer was found in the stake
 * distribution in force. An absent issuer keeps today's behaviour (verify the σ-independent
 * ocert/KES/VRF chain and admit), because turning "issuer not in the distribution" into a rejection
 * is upstream's <em>other</em> check, {@code VRFKeyUnknown}, and that one is a follow-path rejection
 * policy change gated behind {@code lode/plan/leadership-enforcement-flip.md} — the #156 rollout
 * that already wedged mainnet for 9.5 days once. The last assertion here pins that separation so a
 * later tightening cannot smuggle the wedge in under this fix.
 */
final class Regression_202_vrf_key_binding {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** Forge a header whose VRF certificate is produced by {@code vrf}. */
  private static byte[] forge(
      Sum6Kes.SignKey signingKey, byte[] coldSecret, Vrf.KeyPair vrf, long slot, byte[] nonce) {
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    byte[] certKesVkey = Sum6Kes.verificationKey(signingKey);
    OperationalCert opcert = OperationalCert.issue(coldSecret, certKesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] headerBody =
        BlockForge.headerBody(
            1, slot, null, coldVkey, vrf.verificationKey(), cert, 4, bytes(0, 32), opcert, 10, 0);
    return BlockForge.forgeHeader(headerBody, signingKey, 0);
  }

  @Test
  @DisplayName("a header signed under a ground VRF key is rejected against the registered hash")
  void groundVrfKeyIsRejected() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    long slot = 5000;
    byte[] nonce = bytes(4, 32);

    // The keypair the pool registered on-chain, and a different one it grinds offline.
    Vrf.KeyPair registered = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    Vrf.KeyPair ground = Vrf.keypairFromSeed(bytes(77, Vrf.SEED_SIZE));

    byte[] registeredHash = Blake2b.hash256(registered.verificationKey());
    byte[] groundHash = Blake2b.hash256(ground.verificationKey());

    // The header is internally consistent: cold key authorised the KES key, the KES signature is
    // sound, and the VRF proof verifies under the key the header itself carries.
    byte[] header = forge(kes, coldSecret, ground, slot, nonce);

    // Self-consistent, so every check the node ran BEFORE this fix still passes.
    assertTrue(
        HeaderValidator.verify(header, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "the ground-key header is internally consistent — that is precisely why binding is needed");

    // THE FIX: bound against the pool's registered VRF key hash, the header is rejected.
    assertFalse(
        HeaderValidator.verify(
            header,
            nonce,
            Ratio.of(1, 1),
            Ratio.ONE,
            SLOTS_PER_KES_PERIOD,
            Sum6Kes.PERIODS,
            true,
            registeredHash),
        "a VRF key that does not hash to the pool's registered key must be rejected"
            + " (VRFKeyWrongVRFKey)");

    // The honest case: the pool signs with the key it registered.
    byte[] honest = forge(kes, coldSecret, registered, slot, nonce);
    assertTrue(
        HeaderValidator.verify(
            honest,
            nonce,
            Ratio.of(1, 1),
            Ratio.ONE,
            SLOTS_PER_KES_PERIOD,
            Sum6Kes.PERIODS,
            true,
            registeredHash),
        "a header signed with the registered VRF key still verifies");

    // Binding is independent of the leadership gate: a forged VRF key is a forgery whether or not
    // σ is being asserted, so it is refused even with checkLeadership=false.
    assertFalse(
        HeaderValidator.verify(
            header,
            nonce,
            Ratio.of(1, 1),
            Ratio.ONE,
            SLOTS_PER_KES_PERIOD,
            Sum6Kes.PERIODS,
            false,
            registeredHash),
        "the binding holds on the σ-independent path too");

    // Sanity: the ground header does bind to its OWN hash — the check compares, it does not simply
    // reject every non-null hash.
    assertTrue(
        HeaderValidator.verify(
            header,
            nonce,
            Ratio.of(1, 1),
            Ratio.ONE,
            SLOTS_PER_KES_PERIOD,
            Sum6Kes.PERIODS,
            true,
            groundHash),
        "the check is an equality against the registered hash, not a blanket refusal");
  }

  @Test
  @DisplayName("a null registered hash preserves today's behaviour — VRFKeyUnknown stays gated")
  void nullRegisteredHashDoesNotBind() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    long slot = 5000;
    byte[] nonce = bytes(4, 32);

    byte[] header = forge(kes, coldSecret, vrf, slot, nonce);

    // An issuer absent from the distribution in force has no registered hash to bind against. That
    // is upstream's VRFKeyUnknown case, deliberately NOT closed here (see the class javadoc).
    assertTrue(
        HeaderValidator.verify(
            header,
            nonce,
            Ratio.of(1, 1),
            Ratio.ONE,
            SLOTS_PER_KES_PERIOD,
            Sum6Kes.PERIODS,
            true,
            null),
        "no registered hash ⇒ no binding assertion, exactly as before this fix");
  }
}
