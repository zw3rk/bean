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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (PLAN 6.16): {@link CertState#applyAllCertificates} is the batch form of {@link
 * CertState#applyCertificates} — one copy of each touched map for a whole held set instead of one
 * per certificate — and the two must agree on every certificate kind, in every order, from every
 * base. The per-certificate semantics are pinned by {@code CertStateTest} and the WS53 VRF tests;
 * this file pins that batching changes the cost and nothing else, and that the base is never
 * written through.
 */
final class CertStateBatchFoldTest {

  static final long KEY_DEPOSIT = 2_000_000L;
  static final long POOL_DEPOSIT = 500_000_000L;
  private static final HexFormat HEX = HexFormat.of();

  /**
   * Random certificate sequences, folded by the Builder (batch, per-transaction, and
   * per-certificate forms) and by an INDEPENDENT reference, agree; 200 sequences from a fixed seed.
   * The reference is the test-local {@link #reference} switch over the public immutable folds
   * ({@code registerStakeKey}, {@code delegate}, ...), not {@code applyCertificates}, which routes
   * through the Builder: comparing the Builder with itself could not catch a per-certificate slip
   * such as an UnRegStaking that forgets the vote delegation.
   */
  @Test
  void aBatchFoldEqualsTheIndependentReferenceOnRandomSequences() {
    Random random = new Random(0x5EEDL);
    for (int round = 0; round < 200; round++) {
      CertState base = randomBase(random);
      List<Certificates> batch = new ArrayList<>();
      int txs = 1 + random.nextInt(12);
      for (int i = 0; i < txs; i++) {
        batch.add(randomCertificates(random));
      }
      CertState expected = reference(base, batch);
      assertEquals(
          expected,
          base.applyAllCertificates(batch, KEY_DEPOSIT, POOL_DEPOSIT, 0L),
          "batch, round " + round);
      CertState perTx = base;
      CertState perCert = base;
      for (Certificates certs : batch) {
        perTx = perTx.applyCertificates(certs, KEY_DEPOSIT, POOL_DEPOSIT, 0L);
        for (Cert c : certs.certs()) {
          perCert = perCert.applyCert(c, KEY_DEPOSIT, POOL_DEPOSIT, 0L);
        }
      }
      assertEquals(expected, perTx, "per transaction, round " + round);
      assertEquals(expected, perCert, "per certificate, round " + round);
    }
  }

  /**
   * Negative control for the reference itself: it is not vacuous, i.e. a fold that drops the vote
   * delegation on UnRegStaking, or stages a re-registered pool's VRF as active, would differ.
   */
  @Test
  void theReferenceDistinguishesAPerCertificateSlip() {
    Credential stake = cred(0x44);
    byte[] pool = bytes(28, 0x79);
    CertState base =
        CertState.EMPTY
            .registerStakeKey(stake, KEY_DEPOSIT)
            .delegateVote(stake, new Cert.DRep.AlwaysAbstain());
    List<Certificates> unreg =
        List.of(certs(new Cert.UnRegStaking(stake, OptionalLong.of(KEY_DEPOSIT))));
    CertState folded = reference(base, unreg);
    assertTrue(folded.voteDelegations().isEmpty(), "unregistering drops the vote delegation");
    CertState slip =
        new CertState(
            folded.stakeDeposits(),
            folded.delegations(),
            folded.poolDeposits(),
            folded.drepDeposits(),
            base.voteDelegations());
    assertFalse(folded.equals(slip), "a forgotten vote delegation is visible to the reference");
    List<Certificates> twice =
        List.of(certs(poolRegister(pool, VRFS[0])), certs(poolRegister(pool, VRFS[1])));
    CertState pools = reference(CertState.EMPTY, twice);
    assertEquals(Map.of(HEX.formatHex(pool), HEX.formatHex(VRFS[0])), pools.poolVrfKeyHashes());
    assertEquals(
        Map.of(HEX.formatHex(pool), HEX.formatHex(VRFS[1])), pools.poolFutureVrfKeyHashes());
  }

  /**
   * The independent reference fold: one switch over the certificate kinds, written against the
   * public immutable folds and a test-local pair of VRF maps. It deliberately shares no code with
   * {@code CertState.Builder}.
   */
  static CertState reference(CertState base, List<Certificates> batch) {
    CertState s = base;
    Map<String, String> vrf = new java.util.HashMap<>(base.poolVrfKeyHashes());
    Map<String, String> future = new java.util.HashMap<>(base.poolFutureVrfKeyHashes());
    // The Dijkstra pool-owner witness rule's parameter fingerprints: a new pool's registration is
    // its active parameters, a re-registration is the pending one (psFutureStakePoolParams).
    Map<String, String> params = new java.util.HashMap<>(base.poolParamsFingerprints());
    Map<String, String> futureParams = new java.util.HashMap<>(base.poolFutureParamsFingerprints());
    for (Certificates certs : batch) {
      for (Cert c : certs.certs()) {
        switch (c) {
          case Cert.RegStaking r ->
              s = s.registerStakeKey(r.stake(), r.deposit().orElse(KEY_DEPOSIT));
          case Cert.UnRegStaking u -> s = s.unregisterStakeKey(u.stake());
          case Cert.DelegStaking d -> s = referenceDelegate(s, d.stake(), d.delegatee());
          case Cert.RegDeleg r ->
              s =
                  referenceDelegate(
                      s.registerStakeKey(r.stake(), r.deposit()), r.stake(), r.delegatee());
          case Cert.RegDRep r -> s = s.registerDRep(r.drep(), r.deposit());
          case Cert.UnRegDRep u -> s = s.unregisterDRep(u.drep());
          case Cert.PoolRegister p -> {
            String id = HEX.formatHex(p.poolId());
            boolean isNew = !s.poolDeposits().containsKey(id);
            s = s.registerPool(id, POOL_DEPOSIT);
            (isNew ? vrf : future).put(id, HEX.formatHex(p.vrfKeyHash()));
            String fingerprint = PoolParamsFingerprint.of(p);
            (isNew ? params : futureParams)
                .put(id, fingerprint == null ? PoolParamsFingerprint.UNKNOWN : fingerprint);
          }
          case Cert.UpdateDRep ignored -> {}
          case Cert.PoolRetire ignored -> {}
          case Cert.AuthHotCommittee ignored -> {}
          case Cert.ResignColdCommittee ignored -> {}
          case Cert.LeiosKeyRegister ignored -> {}
          case Cert.GenesisDelegCert ignored -> {}
          case Cert.MirCert ignored -> {}
        }
      }
    }
    return new CertState(
        s.stakeDeposits(),
        s.delegations(),
        s.poolDeposits(),
        s.drepDeposits(),
        s.voteDelegations(),
        vrf,
        future,
        Map.of(),
        Map.of(),
        params,
        futureParams,
        ConstitutionalCommitteeState.UNKNOWN);
  }

  private static CertState referenceDelegate(CertState s, Credential stake, Cert.Delegatee d) {
    return switch (d) {
      case Cert.Delegatee.Stake x -> s.delegate(stake, HEX.formatHex(x.poolId()));
      case Cert.Delegatee.Vote x -> s.delegateVote(stake, x.drep());
      case Cert.Delegatee.StakeVote x ->
          s.delegate(stake, HEX.formatHex(x.poolId())).delegateVote(stake, x.drep());
    };
  }

  /** The base's maps are never written through: folding leaves the base equal to a copy of it. */
  @Test
  void theBaseIsLeftUntouched() {
    Credential stake = cred(0x11);
    CertState base =
        CertState.EMPTY
            .registerStakeKey(stake, KEY_DEPOSIT)
            .delegate(stake, HEX.formatHex(bytes(28, 0x77)))
            .registerPool(HEX.formatHex(bytes(28, 0x77)), POOL_DEPOSIT)
            .registerDRep(cred(0x22), 500_000_000L);
    CertState snapshot =
        new CertState(
            base.stakeDeposits(),
            base.delegations(),
            base.poolDeposits(),
            base.drepDeposits(),
            base.voteDelegations());
    List<Certificates> batch =
        List.of(
            certs(new Cert.UnRegStaking(stake, OptionalLong.of(KEY_DEPOSIT))),
            certs(new Cert.PoolRetire(bytes(28, 0x77), 3)),
            certs(new Cert.UnRegDRep(cred(0x22), 500_000_000L)),
            certs(
                new Cert.PoolRegister(
                    bytes(28, 0x77),
                    bytes(32, 0x01),
                    null,
                    0,
                    0,
                    0.0,
                    null,
                    List.of(),
                    List.of())));
    CertState folded = base.applyAllCertificates(batch, KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    assertEquals(snapshot, base, "the base changed under the fold");
    assertFalse(folded.isStakeRegistered(stake));
    assertFalse(folded.isDRepRegistered(cred(0x22)));
    assertTrue(folded.isPoolRegistered(HEX.formatHex(bytes(28, 0x77))), "re-registered");
    assertEquals(
        Map.of(HEX.formatHex(bytes(28, 0x77)), HEX.formatHex(bytes(32, 0x01))),
        folded.poolFutureVrfKeyHashes(),
        "a re-registration stages the future VRF key");
  }

  /** Nothing to fold returns the same instance, in both forms. */
  @Test
  void anEmptyBatchReturnsTheSameInstance() {
    CertState base = CertState.EMPTY.registerStakeKey(cred(0x11), KEY_DEPOSIT);
    assertSame(base, base.applyAllCertificates(List.of(), KEY_DEPOSIT, POOL_DEPOSIT, 0L));
    assertSame(
        base,
        base.applyAllCertificates(
            List.of(new Certificates(0, 0, false, 0, 0)), KEY_DEPOSIT, POOL_DEPOSIT, 0L));
    assertSame(
        base,
        base.applyCertificates(new Certificates(0, 0, false, 0, 0), KEY_DEPOSIT, POOL_DEPOSIT, 0L));
  }

  /**
   * The ordering case the batch must keep: a stake key registered, delegated and deregistered
   * across three held transactions ends unregistered with no delegation, while the same three in
   * the opposite order end registered and delegated.
   */
  @Test
  void orderWithinTheBatchIsTheArrivalOrder() {
    Credential stake = cred(0x33);
    String pool = HEX.formatHex(bytes(28, 0x78));
    Certificates reg = certs(new Cert.RegStaking(stake, OptionalLong.of(KEY_DEPOSIT)));
    Certificates deleg =
        certs(new Cert.DelegStaking(stake, new Cert.Delegatee.Stake(bytes(28, 0x78))));
    Certificates unreg = certs(new Cert.UnRegStaking(stake, OptionalLong.of(KEY_DEPOSIT)));
    CertState forward =
        CertState.EMPTY.applyAllCertificates(
            List.of(reg, deleg, unreg), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    assertFalse(forward.isStakeRegistered(stake));
    assertEquals(Optional.empty(), forward.delegationOf(stake));
    CertState backward =
        CertState.EMPTY.applyAllCertificates(
            List.of(unreg, reg, deleg), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    assertTrue(backward.isStakeRegistered(stake));
    assertEquals(Optional.of(pool), backward.delegationOf(stake));
  }

  // ---- generators -----------------------------------------------------------------------------

  private static final Credential[] STAKES = {cred(0xA1), cred(0xA2), cred(0xA3), cred(0xA4)};
  private static final Credential[] DREPS = {cred(0xB1), cred(0xB2)};
  private static final byte[][] POOLS = {bytes(28, 0xC1), bytes(28, 0xC2), bytes(28, 0xC3)};
  static final byte[][] VRFS = {bytes(32, 0xD1), bytes(32, 0xD2)};

  static CertState randomBase(Random random) {
    CertState state = CertState.EMPTY;
    for (Credential stake : STAKES) {
      if (random.nextBoolean()) {
        state = state.registerStakeKey(stake, KEY_DEPOSIT);
        if (random.nextBoolean()) {
          state = state.delegate(stake, HEX.formatHex(POOLS[random.nextInt(POOLS.length)]));
        }
        if (random.nextBoolean()) {
          state = state.delegateVote(stake, randomDRep(random));
        }
      }
    }
    for (Credential drep : DREPS) {
      if (random.nextBoolean()) {
        state = state.registerDRep(drep, 500_000_000L);
      }
    }
    for (byte[] pool : POOLS) {
      if (random.nextBoolean()) {
        // Through the certificate fold, so the VRF bookkeeping is populated as on chain.
        state =
            state.applyCertificates(
                certs(poolRegister(pool, VRFS[random.nextInt(VRFS.length)])),
                KEY_DEPOSIT,
                POOL_DEPOSIT,
                0L);
      }
    }
    return state;
  }

  static Certificates randomCertificates(Random random) {
    int n = random.nextInt(4); // 0..3 certificates, so empty transactions are in the mix
    List<Cert> certs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      certs.add(randomCert(random));
    }
    return new Certificates(0, 0, false, 0, 0, certs);
  }

  private static Cert randomCert(Random random) {
    Credential stake = STAKES[random.nextInt(STAKES.length)];
    Credential drep = DREPS[random.nextInt(DREPS.length)];
    byte[] pool = POOLS[random.nextInt(POOLS.length)];
    return switch (random.nextInt(12)) {
      case 0 ->
          new Cert.RegStaking(
              stake, random.nextBoolean() ? OptionalLong.of(KEY_DEPOSIT) : OptionalLong.empty());
      case 1 -> new Cert.UnRegStaking(stake, OptionalLong.of(KEY_DEPOSIT));
      case 2 -> new Cert.DelegStaking(stake, randomDelegatee(random, pool));
      case 3 -> new Cert.RegDeleg(stake, randomDelegatee(random, pool), KEY_DEPOSIT);
      case 4 -> new Cert.RegDRep(drep, 500_000_000L, Optional.empty());
      case 5 -> new Cert.UnRegDRep(drep, 500_000_000L);
      case 6 -> poolRegister(pool, VRFS[random.nextInt(VRFS.length)]);
      case 7 -> new Cert.PoolRetire(pool, 5);
      case 8 -> new Cert.UpdateDRep(drep);
      case 9 -> new Cert.AuthHotCommittee(cred(0xE1), cred(0xE2));
      case 10 -> new Cert.ResignColdCommittee(cred(0xE1));
      default -> new Cert.LeiosKeyRegister(pool, bytes(96, 0xF1), bytes(48, 0xF2));
    };
  }

  private static Cert.Delegatee randomDelegatee(Random random, byte[] pool) {
    return switch (random.nextInt(3)) {
      case 0 -> new Cert.Delegatee.Stake(pool);
      case 1 -> new Cert.Delegatee.Vote(randomDRep(random));
      default -> new Cert.Delegatee.StakeVote(pool, randomDRep(random));
    };
  }

  private static Cert.DRep randomDRep(Random random) {
    return switch (random.nextInt(3)) {
      case 0 -> new Cert.DRep.Cred(DREPS[random.nextInt(DREPS.length)]);
      case 1 -> new Cert.DRep.AlwaysAbstain();
      default -> new Cert.DRep.AlwaysNoConfidence();
    };
  }

  static Cert poolRegister(byte[] pool, byte[] vrf) {
    return new Cert.PoolRegister(pool, vrf, null, 0, 0, 0.0, null, List.of(), List.of());
  }

  static Certificates certs(Cert... certs) {
    return new Certificates(0, 0, false, 0, 0, List.of(certs));
  }

  static Credential cred(int fill) {
    return Credential.keyHash(bytes(28, fill));
  }

  static byte[] bytes(int n, int fill) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) fill);
    return out;
  }
}
