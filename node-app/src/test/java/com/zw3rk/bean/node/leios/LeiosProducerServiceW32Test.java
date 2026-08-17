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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.LeiosW32;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Tests for the {@code prototype-2026w32} committee construction inside {@link
 * LeiosProducerService} — steps 2 and 3 of the rework: the gated seat order + registered-key table,
 * and the operator BLS signing key that replaces the deleted pool-id derivation.
 *
 * <p>The gate is supplied explicitly through the package-private seam. Production reads the sampled
 * {@code W32_ENFORCED} constant, so nothing here can make a running node vote under w32.
 */
final class LeiosProducerServiceW32Test {

  private static final HexFormat HEX = HexFormat.of();

  /** The respin devnet parameters the other producer tests use (σ_c = 1/1, τ = 3/4). */
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] poolId(int n) {
    byte[] id = new byte[28];
    id[26] = (byte) (n >>> 8);
    id[27] = (byte) n;
    return id;
  }

  private static String hex(int n) {
    return HEX.formatHex(poolId(n));
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 13 + 7);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /** Legacy input: absolute stake + σ. */
  private static PoolStake legacy(int n, long stake, long num, long den) {
    return new PoolStake(poolId(n), stake, num, den);
  }

  /** w32 input with a correctly registered, PoP-verifying key. */
  private static LeiosBlsStake keyed(int n, long num, long den) {
    BigInteger s = sk(n);
    return new LeiosBlsStake(poolId(n), num, den, BlsVote.publicKey(s), BlsVote.possessionProof(s));
  }

  /** w32 input for a pool that registered nothing. */
  private static LeiosBlsStake keyless(int n, long num, long den) {
    return LeiosBlsStake.keyless(poolId(n), num, den);
  }

  private static Optional<LeiosProducerService.CommitteeState> state(
      List<PoolStake> legacyDist,
      List<LeiosBlsStake> w32Dist,
      Map<String, BigInteger> operators,
      List<byte[]> localPoolIds,
      boolean w32) {
    return LeiosProducerService.buildCommitteeState(
        legacyDist, w32Dist, operators, localPoolIds, PARAMS, w32);
  }

  private static List<Integer> seatOrder(LeiosProducerService.CommitteeState s) {
    List<Integer> out = new ArrayList<>();
    for (LeiosCommittee.Member m : s.committee().members()) {
      byte[] p = m.poolId();
      out.add(((p[26] & 0xFF) << 8) | (p[27] & 0xFF));
    }
    return out;
  }

  // ---- step 2: the gated seat order + key table -------------------------------------------------

  /**
   * (+) With the gate ON, seats run in w32 order (descending σ) and each seat carries the pool's
   * REGISTERED on-chain key — not the pool-id-derived one.
   */
  @Test
  void gateOnUsesW32SeatOrderAndRegisteredKeys() {
    List<PoolStake> legacyDist =
        List.of(legacy(1, 20, 20, 100), legacy(2, 50, 50, 100), legacy(3, 30, 30, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 20, 100), keyed(2, 50, 100), keyed(3, 30, 100));

    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, Map.of(), List.of(), true).orElseThrow();

    assertEquals(List.of(2, 3, 1), seatOrder(s), "descending σ: 0.5, 0.3, 0.2");
    for (int seat = 0; seat < 3; seat++) {
      int pool = seatOrder(s).get(seat);
      assertArrayEquals(
          BlsVote.publicKey(sk(pool)),
          s.committeeKeys().get(seat),
          "seat " + seat + " must carry pool " + pool + "'s REGISTERED key");
      assertFalse(
          java.util.Arrays.equals(
              BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(poolId(pool))),
              s.committeeKeys().get(seat)),
          "and must NOT be the deleted pool-id derivation");
    }
  }

  /**
   * (-) With the gate OFF — the default — the same inputs produce the legacy committee: ascending σ
   * and pool-id-derived keys. This is the assertion that keeps the change off a live node.
   */
  @Test
  void gateOffIsUnchangedLegacyBehaviour() {
    List<PoolStake> legacyDist =
        List.of(legacy(1, 20, 20, 100), legacy(2, 50, 50, 100), legacy(3, 30, 30, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 20, 100), keyed(2, 50, 100), keyed(3, 30, 100));

    LeiosProducerService.CommitteeState off =
        state(legacyDist, w32, Map.of(), List.of(), false).orElseThrow();

    assertEquals(List.of(1, 3, 2), seatOrder(off), "ascending σ — the pre-w32 order");
    assertArrayEquals(
        BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(poolId(1))),
        off.committeeKeys().get(0),
        "gate off keeps the pool-id-derived key table");

    LeiosProducerService.CommitteeState on =
        state(legacyDist, w32, Map.of(), List.of(), true).orElseThrow();
    assertNotEquals(seatOrder(off), seatOrder(on), "the gate must actually change something");
  }

  /**
   * (-) With the gate on and no w32 data joined, NO committee is built — the caller must decline to
   * vote.
   *
   * <p>This assertion is inverted from what it was, deliberately. It used to require the legacy
   * committee for this input, on the reasoning that "a w32 committee cannot be invented from a
   * distribution that carries no keys". The premise is true and the conclusion was wrong: that
   * fallback IS BEAN-ADR-20260817-10. The legacy path orders seats by ASCENDING weight and keys them
   * from the deleted pool-id derivation, so on a w32 network every seat moves and every vote resolves
   * to the wrong key — a vote names its seat by index alone. The safe response to "no keys" is not to
   * vote, which is what the boot path and the epoch refresher both now do.
   *
   * <p>Nothing reachable is affected: {@code LeiosBlsStakeLoader.join} emits exactly one entry per
   * distribution pool, so an empty w32 list against a NON-empty distribution is not a real join
   * outcome, and both production callers pre-check with {@code
   * FullNodeMain.leiosW32ProducerInput}. Failing closed here is what stops a future third caller
   * reintroducing the fail-open verbatim.
   */
  @Test
  void gateOnWithoutW32DataBuildsNoCommittee() {
    List<PoolStake> legacyDist = List.of(legacy(1, 20, 20, 100), legacy(2, 50, 50, 100));
    assertTrue(
        state(legacyDist, List.of(), Map.of(), List.of(), true).isEmpty(),
        "an empty w32 join under the gate must yield NO committee, not the legacy one");
  }

  /**
   * (+/-) A keyless seat keeps its index and carries the 96-zero-byte sentinel, which is not a G2
   * point and therefore fails verification cleanly. Pins both halves: the seat is NOT dropped (no
   * index shift), and its placeholder can never verify anything.
   */
  @Test
  void aKeylessSeatKeepsItsIndexAndCanNeverVerify() {
    List<PoolStake> legacyDist =
        List.of(legacy(1, 50, 50, 100), legacy(2, 30, 30, 100), legacy(3, 20, 20, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 50, 100), keyless(2, 30, 100), keyed(3, 20, 100));

    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, Map.of(), List.of(), true).orElseThrow();

    assertEquals(3, s.committee().size(), "the keyless pool keeps its seat");
    assertEquals(List.of(1, 2, 3), seatOrder(s));
    assertArrayEquals(new byte[96], s.committeeKeys().get(1), "keyless sentinel");
    assertArrayEquals(
        BlsVote.publicKey(sk(3)), s.committeeKeys().get(2), "seat 2 did not shift down");

    // The sentinel must fail verification without throwing — the property LeiosVoteTally relies on.
    byte[] rbHash = new byte[32];
    byte[] realSignature = BlsVote.signDemoVote(sk(1), LeiosVoteTally.preimage(rbHash));
    assertFalse(
        BlsVote.verifyDemoVote(
            s.committeeKeys().get(1), LeiosVoteTally.preimage(rbHash), realSignature),
        "the keyless sentinel must verify nothing");
  }

  /**
   * (+) End to end through the real tally: a vote signed with the operator key registered on-chain
   * for a pool verifies at that pool's w32 seat. This is the property the whole rework exists for.
   */
  @Test
  void aVoteSignedWithTheRegisteredOperatorKeyVerifiesAtItsSeat() {
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 60, 100), keyed(2, 40, 100));
    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, Map.of(), List.of(), true).orElseThrow();

    byte[] rbHash = new byte[32];
    java.util.Arrays.fill(rbHash, (byte) 7);
    LeiosVoteTally tally = new LeiosVoteTally(s.committee(), s.committeeKeys(), rbHash, 3, 4);

    // Pool 1 sits at seat 0 (σ 0.6). Sign with its registered operator key.
    byte[] sig = BlsVote.signDemoVote(sk(1), LeiosVoteTally.preimage(rbHash));
    assertTrue(tally.offer(new DemoLeiosNotify.Vote(rbHash, 0, sig)), "vote must be accepted");
    assertEquals(0, tally.invalidCount());
  }

  /**
   * (-) A vote signed with the OLD pool-id-derived key is rejected at that same seat. This is
   * exactly why bean is not seated on the respin today, and it must stay rejected.
   */
  @Test
  void aVoteSignedWithTheDeletedDerivedKeyIsRejected() {
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 60, 100), keyed(2, 40, 100));
    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, Map.of(), List.of(), true).orElseThrow();

    byte[] rbHash = new byte[32];
    LeiosVoteTally tally = new LeiosVoteTally(s.committee(), s.committeeKeys(), rbHash, 3, 4);
    byte[] derivedSig =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(poolId(1)), LeiosVoteTally.preimage(rbHash));
    assertFalse(
        tally.offer(new DemoLeiosNotify.Vote(rbHash, 0, derivedSig)),
        "the deleted derivation must not verify against a registered key");
  }

  // ---- step 3: the operator signing key ---------------------------------------------------------

  /** (+) A local pool votes when it holds a keyed seat AND its operator key matches the chain. */
  @Test
  void aLocalPoolWithAMatchingOperatorKeyCanVote() {
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 60, 100), keyed(2, 40, 100));
    Map<String, BigInteger> operators = Map.of(hex(1), sk(1));

    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, operators, List.of(poolId(1)), true).orElseThrow();
    assertEquals(1, s.localPools().size());
    assertArrayEquals(poolId(1), s.localPools().get(0).poolId());
    assertEquals(
        sk(1), s.localPools().get(0).votingSecretKey(), "the OPERATOR key, not a derived one");
  }

  /**
   * (-) A local pool with NO operator key does not vote — upstream's "a node without
   * --shelley-bls-key is a non-voting relay". It must not silently fall back to the derived key.
   */
  @Test
  void aLocalPoolWithoutAnOperatorKeyDoesNotVote() {
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 60, 100), keyed(2, 40, 100));
    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, Map.of(), List.of(poolId(1)), true).orElseThrow();
    assertTrue(s.localPools().isEmpty(), "no key ⇒ non-voting");
  }

  /**
   * (-) The decisive form of "no operator key ⇒ no vote": a pool that registered the OLD pool-id
   * derived key on-chain still does not vote without an operator key file.
   *
   * <p>Added after teeth-checking found the plain missing-key test could not distinguish a silent
   * fall back to {@code demoVoteSecretKeyFromPoolId} — the derived key normally fails the
   * chain-match guard anyway, masking the mutation. It stops masking exactly when the registered
   * key <em>is</em> the derived one, which is a state an operator can reach by registering what
   * bean used to sign with. Upstream is unambiguous here: without {@code --shelley-bls-key} the
   * node is a non-voting relay whatever the chain says.
   */
  @Test
  void aPoolThatRegisteredTheDerivedKeyStillNeedsAnOperatorKeyFile() {
    BigInteger derived = BlsVote.demoVoteSecretKeyFromPoolId(poolId(1));
    LeiosBlsStake registeredDerived =
        new LeiosBlsStake(
            poolId(1), 60, 100, BlsVote.publicKey(derived), BlsVote.possessionProof(derived));
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(registeredDerived, keyed(2, 40, 100));

    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, Map.of(), List.of(poolId(1)), true).orElseThrow();
    assertTrue(
        s.localPools().isEmpty(),
        "no --shelley-bls-key equivalent ⇒ non-voting, even if the chain carries the derived key");

    // And with the operator key supplied, the same pool DOES vote — so the test above is about the
    // missing key, not about the pool being unseatable.
    LeiosProducerService.CommitteeState withKey =
        state(legacyDist, w32, Map.of(hex(1), derived), List.of(poolId(1)), true).orElseThrow();
    assertEquals(1, withKey.localPools().size());
  }

  /**
   * (-) A local pool whose operator key does NOT match its on-chain registration does not vote.
   * Fail closed: signing anyway would emit votes nobody can verify, which looks identical to being
   * seated and is far harder to diagnose than not voting.
   */
  @Test
  void aLocalPoolWithAMismatchedOperatorKeyDoesNotVote() {
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 60, 100), keyed(2, 40, 100));
    // Pool 1 registered sk(1) on-chain, but the operator file holds sk(99).
    Map<String, BigInteger> operators = Map.of(hex(1), sk(99));
    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, operators, List.of(poolId(1)), true).orElseThrow();
    assertTrue(s.localPools().isEmpty(), "key/chain mismatch ⇒ fail closed");
  }

  /** (-) A local pool seated KEYLESS does not vote even when an operator key is present. */
  @Test
  void aLocalPoolOnAKeylessSeatDoesNotVote() {
    List<PoolStake> legacyDist = List.of(legacy(1, 60, 60, 100), legacy(2, 40, 40, 100));
    List<LeiosBlsStake> w32 = List.of(keyless(1, 60, 100), keyed(2, 40, 100));
    Map<String, BigInteger> operators = Map.of(hex(1), sk(1));
    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, operators, List.of(poolId(1)), true).orElseThrow();
    assertTrue(s.localPools().isEmpty(), "a keyless seat can never vote");
  }

  /**
   * (+) Per-pool independence — the reason the key lives beside each {@code --pool-keys} directory.
   * Two of bean's pools with their own registered keys both vote; a third without one does not.
   */
  @Test
  void perPoolOperatorKeysAreIndependent() {
    List<PoolStake> legacyDist =
        List.of(legacy(1, 50, 50, 100), legacy(2, 30, 30, 100), legacy(3, 20, 20, 100));
    List<LeiosBlsStake> w32 = List.of(keyed(1, 50, 100), keyed(2, 30, 100), keyed(3, 20, 100));
    Map<String, BigInteger> operators = new HashMap<>();
    operators.put(hex(1), sk(1));
    operators.put(hex(3), sk(3));

    LeiosProducerService.CommitteeState s =
        state(legacyDist, w32, operators, List.of(poolId(1), poolId(2), poolId(3)), true)
            .orElseThrow();
    List<Integer> voting = new ArrayList<>();
    for (LeiosProducerService.LocalPool p : s.localPools()) {
      byte[] id = p.poolId();
      voting.add(((id[26] & 0xFF) << 8) | (id[27] & 0xFF));
    }
    assertEquals(List.of(1, 3), voting, "only the pools with a matching operator key vote");
  }

  /** (+/-) The gate property name and its default, pinned at the wiring layer too. */
  @Test
  void theGateIsDefaultOff() {
    assertEquals("cardano.bean.leios.w32.enforce", LeiosW32.ENFORCE_PROPERTY);
    assertFalse(LeiosW32.enforcementConfigured(), "absent ⇒ off");
  }
}
