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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.CastVote;
import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W49 integration (wire + ledger + n2c): one key, end to end, through every seam the three branches
 * meet at.
 *
 * <ol>
 *   <li><b>Registration (B4).</b> The operator tool builds the W49 {@code bls_key = [bstr192,
 *       bstr96]} slot (cardano-ledger #6290, dijkstra.cddl {@code bls_key}); the ledger POOL rule
 *       {@code requirePoolBlsKeyPossession} (#6226, {@code Rules/Pool.hs:244-249}) accepts it with
 *       the production verifier ({@link LeiosPopVerifier#asVerifier()}) and refuses a corrupted
 *       proof with {@code BlsKeyInvalidProofOfPossession}.
 *   <li><b>Seating.</b> {@link LeiosBlsStake#fromRegistration} carries the 192-byte key and {@link
 *       LeiosSeatCommittee#selectTopByCount(List, long, LeiosPrototype)} seats its 96-byte
 *       compressed form (upstream {@code mkLeiosCommittee}: no PoP at seating).
 *   <li><b>Vote bridge.</b> A vote cast by {@link LeiosVoteCaster} under W49 (raw 32-byte
 *       announcing-RB hash, {@code Voting.hs:661-667}) verifies against the seated committee key in
 *       {@link LeiosVoteTally}, reaches quorum and yields a certificate that verifies — the
 *       "compress-then-pairing" bridge between the ledger's seat keying and the wire's vote scheme.
 * </ol>
 *
 * <p>The key is upstream's {@code GoldenSpec} key from 32 zero bytes (cardano-ledger {@code
 * libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/GoldenSpec.hs:39-41}), whose
 * compressed form is pinned by {@code golden/LeiosSeatPV12.cbor} at {@code 505fa722}.
 */
final class Regression_w49_registered_key_votes_end_to_end {

  /** {@code seatVKey} of {@code golden/LeiosSeatPV12.cbor} at cardano-ledger {@code 505fa722}. */
  private static final byte[] GOLDEN_VK =
      HexFormat.of()
          .parseHex(
              "af4c2167b8ac0c6f1857543df352634c835fabed918f075dcd94681d9967bbce70dffcc6662926f4"
                  + "e4df6610d898e7fa076f5a62c2f465fb45820bd129d28569d9b3be01069b8702a8f9fd293b5708"
                  + "31e7c68e1eba2caf11c63fd2b0edab0b7f");

  /**
   * A W49 genesis {@code blsKey} produced by the rc-2026w49 release tooling (cardano-cli {@code
   * 0ebce25d}, cardano-base {@code 3446787a}) for the bean W49 devnet harness ({@code
   * staking.pools["169ff24f…"].blsKey} of its shelley-genesis): an upstream-generated uncompressed
   * key and proof of possession, public on-chain data — the cross-implementation vector the unit
   * goldens lack.
   */
  private static final byte[] UPSTREAM_VK192 =
      HexFormat.of()
          .parseHex(
              "19786f625a1c9973d15990047f23120c0c1f9fa801b31ce241440935d224a79f39be5ce7fa915896"
                  + "4b99d66d8d2376cc0825294de6eca720541716ca8794e5498e916c97a50bcab26708a4024a640e"
                  + "64718b6098b159498288b72512555ba38c03a97d4b5c27500d9a3702d62af08a86973e2e2cd66a"
                  + "85fb5553c0c5411a1c99025fa4fd482d0be9307a036259d32bf00fe8785cf62b3556638f17fe43"
                  + "1fd70a7df30a7b1ecc882cdb3b98f81275fe5544b69a61a9757764c42987119c1ab737");

  private static final byte[] UPSTREAM_POP96 =
      HexFormat.of()
          .parseHex(
              "0cc0f8032d6b3b62decd3e4b320c79daf80b0f5fad84da8f624577d14a4f1a5fc6bb1ef8fbc434ee"
                  + "1b89fe78ebfee3fe07d3f8b88cbd14cb761c4153534d02ee3aa3499810f3a2acf80d9f23d1cbfc"
                  + "778b90e5b59620967e6ac82a2657cb3c11");

  private static final byte[] POOL_ID = filled(28, 0xA7);
  private static final byte[] VRF = filled(32, 0x44);
  private static final BigInteger SK = BlsVote.secretKeyFromIetfKeygen(new byte[32]);

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** The operator's registration slot, built by the ledger-branch W49 encoder. */
  private static byte[] registeredSlot() {
    return new LeiosOperatorBlsKey(SK).blsKeyRegistrationSlotW49();
  }

  /** (+) Both W49 slot encoders (wire's and ledger's) produce the same [bstr192, bstr96] bytes. */
  @Test
  void bothRegistrationEncodersAgreeOnTheW49Slot() {
    byte[] ledgerSlot = registeredSlot();
    byte[] wireSlot =
        LeiosOperatorBlsKey.verifiedRegistrationSlot(
            BlsVote.publicKey(SK), BlsVote.possessionProof(SK, LeiosPopVerifier.activePopDst()));
    assertArrayEquals(ledgerSlot, wireSlot, "one W49 encoding story");
    byte[][] halves = halves(ledgerSlot);
    assertEquals(192, halves[0].length);
    assertEquals(96, halves[1].length);
    assertArrayEquals(GOLDEN_VK, BlsVote.compressedPublicKeyW49(halves[0]), "compresses back");
  }

  /** (+) B4: the ledger POOL rule accepts a valid W49 registration with the production verifier. */
  @Test
  void theLedgerRuleAcceptsAValidW49Registration() {
    byte[][] halves = halves(registeredSlot());
    LeiosKeyRegistrationRule.PossessionProofVerifier verifier = LeiosPopVerifier.asVerifier();
    assertTrue(verifier.verifiesW49(halves[0], halves[1]));
    assertTrue(LeiosPopVerifier.verifies(halves[0], halves[1]), "the installed W49 predicate");
    assertDoesNotThrow(
        () ->
            LedgerValidator.requirePoolBlsKeyPossession(
                LeiosPrototype.W49, registration(), body(registeredSlot()), verifier));
  }

  /** (-) B4: a corrupted or foreign-tag proof is refused as BlsKeyInvalidProofOfPossession. */
  @Test
  void theLedgerRuleRefusesACorruptedW49Proof() {
    byte[][] halves = halves(registeredSlot());
    byte[] flipped = halves[1].clone();
    flipped[flipped.length - 1] ^= 0x01;
    // A valid G1 point over the same key under the SIGNING tag: right shape, wrong domain.
    byte[] wrongTag = BlsVote.possessionProofW49(SK, BlsVote.PopDst.SIGNING_SUITE);
    // The proof of a different key.
    byte[] foreign =
        BlsVote.possessionProofW49(
            BlsVote.secretKeyFromIetfKeygen(filled(32, 0x01)), LeiosPopVerifier.activePopDst());
    for (byte[] bad : List.of(flipped, wrongTag, foreign)) {
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  LedgerValidator.requirePoolBlsKeyPossession(
                      LeiosPrototype.W49,
                      registration(),
                      body(slot(halves[0], bad)),
                      LeiosPopVerifier.asVerifier()));
      assertTrue(
          refused.getMessage().contains("BlsKeyInvalidProofOfPossession"), refused.getMessage());
    }
  }

  /**
   * (+) An upstream-generated W49 genesis key: encodes through the genesis path, passes the ledger
   * rule with the production verifier, and seats keyed — and a flipped proof bit is refused.
   */
  @Test
  void anUpstreamGeneratedW49KeyVerifiesAndSeats() {
    assertEquals(192, UPSTREAM_VK192.length);
    assertEquals(96, UPSTREAM_POP96.length);
    byte[] slot =
        com.zw3rk.bean.ledger.conway.PoolParameters.encodeGenesisBlsKey(
            UPSTREAM_VK192, UPSTREAM_POP96);
    assertArrayEquals(slot(UPSTREAM_VK192, UPSTREAM_POP96), slot);
    assertTrue(LeiosPopVerifier.verifiesW49(UPSTREAM_VK192, UPSTREAM_POP96), "upstream PoP");
    assertDoesNotThrow(
        () ->
            LedgerValidator.requirePoolBlsKeyPossession(
                LeiosPrototype.W49, registration(), body(slot), LeiosPopVerifier.asVerifier()));
    byte[] flipped = UPSTREAM_POP96.clone();
    flipped[flipped.length - 1] ^= 0x01;
    assertFalse(LeiosPopVerifier.verifiesW49(UPSTREAM_VK192, flipped));
    LeiosSeatCommittee.Seat seat = committeeOf(slot).seats().get(0);
    assertTrue(seat.keyed());
    assertArrayEquals(BlsVote.compressedPublicKeyW49(UPSTREAM_VK192), seat.verificationKey());
  }

  /** (+) The 192-byte registered key is carried into the stake entry and seated compressed. */
  @Test
  void theRegisteredKeySeatsCompressed() {
    LeiosSeatCommittee committee = committeeOf(registeredSlot());
    assertEquals(1, committee.size());
    LeiosSeatCommittee.Seat seat = committee.seats().get(0);
    assertTrue(seat.keyed(), "a W49-registered key keys its seat");
    assertArrayEquals(GOLDEN_VK, seat.verificationKey(), "the 96-byte compressed vote form");
  }

  /** (-) An undecodable 192-byte key seats keyless (upstream mkLeiosCommittee), never shifting. */
  @Test
  void anUndecodableKeySeatsKeyless() {
    byte[][] halves = halves(registeredSlot());
    LeiosSeatCommittee committee = committeeOf(slot(filled(192, 0x07), halves[1]));
    assertEquals(1, committee.size(), "a bad key never removes a seat");
    assertFalse(committee.seats().get(0).keyed());
  }

  /** (+) The vote bridge: a W49 vote by the registered key verifies against the seated key. */
  @Test
  void aW49VoteByTheRegisteredKeyVerifiesAgainstTheSeat() {
    LeiosSeatCommittee seats = committeeOf(registeredSlot());
    LeiosCommittee committee = asVoteCommittee(seats);
    List<byte[]> keys = List.of(seats.seats().get(0).verificationKey());
    byte[] rb = filled(32, 0x3C);

    LeiosVoteCaster caster = new LeiosVoteCaster(SK, 0);
    assertArrayEquals(keys.get(0), caster.publicKey(), "the caster's key is the seated key");
    assertArrayEquals(rb, LeiosVoteCaster.signableMessage(rb), "W49 signs the raw RB hash");
    DemoLeiosNotify.Vote vote = caster.castFor(rb).orElseThrow();

    LeiosVoteTally tally = new LeiosVoteTally(committee, keys, rb, 1, 1);
    assertTrue(tally.offer(new CastVote(rb, vote.voterId(), vote.signature())), "vote accepted");
    assertTrue(tally.hasQuorum());
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent());
    assertTrue(LeiosVoteTally.verify(committee, keys, rb, cert.get(), 1, 1), "cert verifies");
  }

  /** (-) A vote by another key, or over the pre-W49 preimage, does not verify against the seat. */
  @Test
  void foreignAndPreimageVotesDoNotVerifyAgainstTheSeat() {
    LeiosSeatCommittee seats = committeeOf(registeredSlot());
    LeiosCommittee committee = asVoteCommittee(seats);
    List<byte[]> keys = List.of(seats.seats().get(0).verificationKey());
    byte[] rb = filled(32, 0x3D);
    BigInteger other = BlsVote.secretKeyFromIetfKeygen(filled(32, 0x02));

    LeiosVoteTally tally = new LeiosVoteTally(committee, keys, rb, 1, 1);
    assertFalse(tally.offer(new CastVote(rb, 0, BlsVote.signDemoVote(other, rb))), "foreign key");
    assertFalse(
        tally.offer(new CastVote(rb, 0, BlsVote.signDemoVote(SK, LeiosVoteTally.preimage(rb)))),
        "pre-W49 preimage");
    assertFalse(tally.hasQuorum());
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static LeiosSeatCommittee committeeOf(byte[] slot) {
    LeiosBlsStake entry =
        LeiosBlsStake.fromRegistration(POOL_ID, 1_000_000L, 1, 1, Optional.of(slot));
    assertEquals(192, entry.blsPublicKey().length, "the stake entry carries the registered key");
    return LeiosSeatCommittee.selectTopByCount(List.of(entry), 1, LeiosPrototype.W49);
  }

  /** The producer's view of the seats (LeiosProducerService: one member per seat, its stake). */
  private static LeiosCommittee asVoteCommittee(LeiosSeatCommittee seats) {
    return LeiosCommittee.ofSeats(
        List.of(new LeiosCommittee.Member(seats.seats().get(0).poolId(), 1_000_000L, 0)),
        1_000_000L,
        1_000_000L);
  }

  private static byte[][] halves(byte[] slot) {
    CborReader r = new CborReader(MemorySegment.ofArray(slot));
    assertEquals(2, r.readArrayHeader());
    byte[] vk = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] pop = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new byte[][] {vk, pop};
  }

  private static byte[] slot(byte[] vk, byte[] pop) {
    return new CborWriter().writeArrayHeader(2).writeBytes(vk).writeBytes(pop).toByteArray();
  }

  private static Transaction registration() {
    return new Transaction(
        filled(32, 0x5A),
        List.of(),
        List.of(),
        0,
        0,
        0,
        new Certificates(
            0,
            0,
            true,
            0,
            0,
            List.of(
                new Cert.PoolRegister(POOL_ID, VRF, null, 0, 0, 0.0, null, List.of(), List.of()))),
        Transaction.Collateral.NONE);
  }

  /** {@code {4: [pool_registration with bls_key = slot]}} (dijkstra.cddl pool_params). */
  private static byte[] body(byte[] blsKeySlot) {
    byte[] rewardAccount = filled(29, 0x11);
    rewardAccount[0] = (byte) 0xE1;
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(11)
        .writeUInt(3)
        .writeBytes(POOL_ID)
        .writeBytes(VRF)
        .writeEncoded(blsKeySlot)
        .writeUInt(0) // pledge
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin 0/1
        .writeBytes(rewardAccount)
        .writeTag(258)
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
        .toByteArray();
  }

  private static byte[] filled(int length, int value) {
    byte[] out = new byte[length];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
