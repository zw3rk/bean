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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PoolRegistrationCert;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The Leios key a pool <b>registers</b>, end to end with the real BLS primitives: build a {@code
 * pool_registration} with {@link PoolRegistrationCert}, decode it with the production certificate
 * decoder, join it into a {@link LeiosBlsStake}, and seat it with {@link LeiosSeatCommittee}.
 *
 * <p><b>Why this test is in consensus.</b> The encoder lives in {@code ledger-conway}, which has no
 * BLS on its classpath, so it can only enforce the {@code bytes .size 48} shape. Whether those 48
 * bytes are the <em>right</em> 48 bytes is a crypto fact, and it is the fact that decides whether a
 * registered pool can vote at all: {@code mkLeiosCommittee} keys a seat only if {@code
 * verifyPossessionProofDSIGN} accepts the registered proof, and drops it to <b>keyless</b>
 * otherwise — seated, counted in the committee, and permanently unable to cast a verifiable vote,
 * with no error on any side.
 *
 * <p>There are two incompatible proof forms in this codebase and only one of them belongs on-chain:
 *
 * <ul>
 *   <li>{@link BlsVote#possessionProof} — cardano-base {@code createPossessionProofDSIGN}, a single
 *       48-byte compressed G1 point. <b>This is the registered form.</b>
 *   <li>{@link BlsVote#makeLeiosPop} — the CIP-0164 reference {@code make_pop}, 96 bytes of {@code
 *       mu1 ‖ mu2} under the {@code "Leios"} DST. Not what upstream verifies.
 * </ul>
 */
final class LeiosKeyRegistrationTest {

  private static final byte[] POOL_ID = filled(28, 0x5A);
  private static final byte[] VRF = filled(32, 0x6B);
  private static final byte[] OWNER = filled(28, 0x7C);
  private static final byte[] REWARD = filled(28, 0x8D);

  /** {@code [* relay]} — empty; relays are irrelevant here and keep the fixture minimal. */
  private static final byte[] NO_RELAYS = new CborWriter().writeArrayHeader(0).toByteArray();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BigInteger operatorSecret() {
    return BlsVote.secretKeyFromSeed("bean-leios-registration".getBytes());
  }

  private static PoolRegistrationCert baseRegistration() {
    return new PoolRegistrationCert(
        POOL_ID,
        VRF,
        1_000_000_000L,
        170_000_000L,
        Ratio.of(5, 100),
        Credential.keyHash(REWARD),
        0,
        List.of(Credential.keyHash(OWNER)),
        NO_RELAYS,
        Optional.empty());
  }

  /** Drive the encoded certificate back through the production decoder and the w32 join. */
  private static LeiosBlsStake seatInput(PoolRegistrationCert cert) {
    byte[] certificates =
        new CborWriter().writeArrayHeader(1).writeEncoded(cert.encode()).toByteArray();
    StakeDelegationCerts.PoolRegistration decoded =
        StakeDelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(certificates)))
            .poolRegistrations()
            .get(0);
    return LeiosBlsStake.fromRegistration(decoded.poolId(), 1, 1, 1, decoded.params().rawLeiosKey());
  }

  @Test
  @DisplayName(
      "(+) the registered proof is the 48-byte form and verifies against the registered key")
  void registeredPossessionProofVerifies() {
    BigInteger sk = operatorSecret();
    byte[] vkey = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.possessionProof(sk, BlsVote.PopDst.SIGNING_SUITE);
    assertEquals(96, vkey.length, "leios_pubkey is a compressed G2 point");
    assertEquals(48, pop.length, "createPossessionProofDSIGN is a single compressed G1 point");

    LeiosBlsStake registered = seatInput(baseRegistration().withLeiosKey(vkey, pop));

    assertArrayEquals(vkey, registered.blsPublicKey(), "the key must survive encode → decode");
    assertArrayEquals(pop, registered.blsPossessionProof(), "so must the proof");
    assertTrue(
        BlsVote.verifyPossessionProof(registered.blsPublicKey(), registered.blsPossessionProof(), BlsVote.PopDst.SIGNING_SUITE),
        "what bean wrote on-chain must be the proof upstream's mkLeiosCommittee accepts");
  }

  @Test
  @DisplayName("(+) a pool registered this way is seated KEYED and can vote")
  void registeredPoolIsSeatedKeyed() {
    BigInteger sk = operatorSecret();
    PoolRegistrationCert cert =
        baseRegistration().withLeiosKey(BlsVote.publicKey(sk), BlsVote.possessionProof(sk, BlsVote.PopDst.SIGNING_SUITE));

    LeiosSeatCommittee committee = LeiosSeatCommittee.select(List.of(seatInput(cert)));

    assertEquals(1, committee.size());
    assertTrue(committee.seats().get(0).keyed(), "the seat must be KEYED, not keyless");
    assertArrayEquals(BlsVote.publicKey(sk), committee.seats().get(0).verificationKey());
  }

  @Test
  @DisplayName("(-) the CIP-0164 96-byte mu1||mu2 proof cannot be registered")
  void cip164ProofCannotBeRegistered() {
    BigInteger sk = operatorSecret();
    byte[] vkey = BlsVote.publicKey(sk);
    byte[] cipPop = BlsVote.makeLeiosPop(sk, vkey);
    assertEquals(96, cipPop.length, "the CIP-0164 proof is mu1 ‖ mu2");
    assertFalse(
        BlsVote.verifyPossessionProof(vkey, cipPop, BlsVote.PopDst.SIGNING_SUITE),
        "upstream would never accept it — which is exactly why it must not reach the wire");

    assertThrows(
        IllegalArgumentException.class,
        () -> baseRegistration().withLeiosKey(vkey, cipPop),
        "the encode boundary must refuse the CIP-0164 proof form");
    assertThrows(
        IllegalArgumentException.class,
        () -> PoolParameters.encodeLeiosKey(vkey, cipPop),
        "and so must the shared leios_key encoder");
  }

  @Test
  @DisplayName("(-) a well-sized but wrong-scheme proof registers silently and seats KEYLESS")
  void wrongSchemeProofOfTheRightLengthSeatsKeyless() {
    // mu1 alone is 48 bytes — the right LENGTH, the wrong SCHEME. Nothing structural can catch it,
    // which is why the (+) test above pins verification and not just the size: this is what a
    // silently non-voting pool looks like.
    BigInteger sk = operatorSecret();
    byte[] vkey = BlsVote.publicKey(sk);
    byte[] mu1 = Arrays.copyOf(BlsVote.makeLeiosPop(sk, vkey), 48);

    LeiosBlsStake registered = seatInput(baseRegistration().withLeiosKey(vkey, mu1));

    assertTrue(registered.hasRegisteredKey(), "the registration itself is well-formed");
    assertFalse(
        LeiosSeatCommittee.select(List.of(registered)).seats().get(0).keyed(),
        "but the seat is keyless — registered, seated, and unable to vote");
  }

  @Test
  @DisplayName("(+) the operator key's own registration slot is the 48-byte form")
  void operatorKeyProducesTheRegisteredForm() {
    BigInteger sk = operatorSecret();
    byte[] slot = PoolParameters.encodeLeiosKey(BlsVote.publicKey(sk), BlsVote.possessionProof(sk, BlsVote.PopDst.SIGNING_SUITE));
    LeiosBlsStake registered = seatInput(baseRegistration().withRawLeiosKey(Optional.of(slot)));
    assertTrue(
        BlsVote.verifyPossessionProof(registered.blsPublicKey(), registered.blsPossessionProof(), BlsVote.PopDst.SIGNING_SUITE));
  }
}
