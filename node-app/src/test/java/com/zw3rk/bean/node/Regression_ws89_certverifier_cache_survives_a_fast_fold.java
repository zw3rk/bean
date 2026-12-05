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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * WS89(a) — the live cert verifier's committee cache must survive a fold that races far ahead of
 * real time.
 *
 * <p>{@code LedgerState#leiosCommitteeDistributionForEpoch(E)} answers only while the ledger is IN
 * {@code E-1} (preview, the {@code mark}) or {@code E} itself (the {@code set}) — once the fold
 * moves past {@code E} that epoch's committee data is gone for good, not merely stale ({@link
 * LeiosLedgerCertVerifier#fromLedger}, pinned by {@code
 * com.zw3rk.bean.node.leios.Regression_lcertfollow_ledger_committee_verifies_certificates
 * #fromLedgerBuildsOnlyTheCurrentEpoch}). In live, wall-clock-paced operation the committee is
 * cached well before the fold ever leaves {@code E} — either by an ordinary certificate check made
 * while the ledger is still in {@code E}, or by the 30-second periodic warmer ({@code
 * BootServices#startMemoryReportLoop} → {@code FoldSinkStage}'s {@code certCommitteeWarmer}).
 *
 * <p>A from-genesis refold reading its own chain store instead of a network peer can cross dozens
 * of epochs in under two minutes (reports/WS86.md §6, measured directly: every certificate of
 * epochs 17-26 came back UNVERIFIABLE, and a committee was built from the ledger only ONCE, for the
 * epoch at the tip where the fold idled long enough for the 30s loop to catch up). Nothing before
 * the WS89 fix ever warms the cache synchronously, in step with the fold itself — so a certificate
 * whose announcing parent sits in an epoch the fold has already raced past comes back UNVERIFIABLE
 * even though bean's own ledger state, at the instant that epoch was current, could have verified
 * it.
 *
 * <p>This test reproduces that race directly against the production composition ({@link
 * LeiosBootWiring#ledgerCertVerifier}) and a real {@link LedgerStateTracker}: one pool is
 * registered and delegated to before any epoch boundary, the tracker is then driven across 4 epoch
 * boundaries in a <em>single</em> {@code applyBlock} call — zero wall-clock gap between every
 * boundary it crosses, exactly as a from-genesis refold reading its own chain store crosses them —
 * and only then is a certificate for the pool's own epoch-2 committee (the first epoch the
 * registration is actually seated — the standard 2-epoch {@code mark}/{@code set} rotation delay)
 * presented, two epochs after the fold last had any reason to look at epoch 2. Two epochs, not
 * fifty: a real CertRB's announcing parent is never far behind it in slot terms (Leios bounds the
 * announce→certify gap), so the realistic failure is "nothing ever warmed epoch 2 while the fold
 * was there", not a cache too small to hold a committee it actually tried to keep — this test stays
 * inside {@link LeiosLedgerCertVerifier}'s own 4-epoch cache depth throughout.
 */
final class Regression_ws89_certverifier_cache_survives_a_fast_fold {

  private static final long EPOCH_LENGTH = 1_000L;
  private static final byte[] POOL = filled(28, 0xA9);
  private static final BigInteger SK = sk(0x17);

  /** τ = 1/1 over the one pool's own stake: a lone signer at seat 0 is always quorum. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 1, 1, 0, 10);

  @AfterEach
  void resetPrototype() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 13 + 7);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(
            Optional.of(
                PoolParameters.encodeLeiosKey(BlsVote.publicKey(SK), BlsVote.possessionProof(SK, BlsVote.PopDst.SIGNING_SUITE))));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  /** One pool, registered and delegated to, BEFORE any epoch boundary — epoch 0. */
  private static LedgerState seeded() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.NONE);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 0);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0xEA), poolParams())),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(Credential.keyHash(filled(28, 0xD1))),
            List.of(),
            List.of(),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(Credential.keyHash(filled(28, 0xD1)), POOL)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x31, 0xD1, 1_000L));
    return s;
  }

  /**
   * A real, decodable Dijkstra (Leios) ranking block with no transactions — copied from {@code
   * LedgerStateTrackerTest#dijkstraBlock}: only {@link LedgerStateTracker#applyBlock}'s epoch-
   * boundary crossing is exercised here, not its per-transaction fold.
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(issuerVkey)
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(0)
            .writeBytes(filled(32, 0x00))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(emptyArray) // 0 transaction_bodies
        .writeEncoded(emptyArray) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  private static Optional<ShelleyGenesis> genesis() {
    Ratio zero = new Ratio(BigInteger.ZERO, BigInteger.ONE);
    return Optional.of(
        new ShelleyGenesis(
            164L,
            "ws89-unit-test",
            EPOCH_LENGTH,
            1L,
            0.05,
            2_160L,
            129_600L,
            62L,
            5L,
            45_000_000_000_000_000L,
            "2026-08-07T00:00:00Z",
            10,
            0,
            0.0,
            zero,
            zero,
            zero,
            500L,
            Map.of(),
            Map.of()));
  }

  private static byte[] certSignedByThePool(byte[] parentHash) {
    byte[] preimage = LeiosVoteTally.preimage(parentHash);
    byte[] sig = BlsVote.signDemoVote(SK, preimage);
    return new LeiosCert(
            LeiosCert.bitfield(1, List.of(0)), BlsVote.aggregateSignatures(List.of(sig)))
        .encode();
  }

  /**
   * (-/+) A certificate for epoch 2's committee — the first epoch the pre-boundary registration is
   * actually seated (the standard mark/set rotation delay) — must still verify once the fold has
   * raced 2 further epochs ahead of it in a single call, with no certificate ever checked and no
   * warm-up ever run while epoch 2 was current. Before the WS89 fix this is UNVERIFIABLE: nothing
   * warms the committee cache except an actual check made while the ledger is still in the epoch,
   * or the wall-clock periodic loop — neither of which this fast, single-call jump ever gives a
   * chance to fire for epoch 2.
   */
  @Test
  void aCertificateForAnEpochTheFoldHasAlreadyRacedPastStillVerifies() {
    LedgerState state = seeded();
    LedgerStateTracker tracker =
        new LedgerStateTracker(state, EpochSchedule.fromGenesis(EPOCH_LENGTH));
    LeiosLedgerCertVerifier verifier =
        LeiosBootWiring.ledgerCertVerifier(
            tracker, true, genesis(), "ws89-unit-test", epoch -> PARAMS, null);
    assertNotNull(verifier, "the real production composition must build a verifier here");

    byte[] parentHash = filled(32, 0x42);
    long parentSlotInEpoch2 = 2 * EPOCH_LENGTH + 10;
    byte[] cert = certSignedByThePool(parentHash);

    // The fold races from epoch 0 straight to epoch 4 in ONE call — zero wall-clock time between
    // every boundary it crosses, including epoch 2's — exactly as a from-genesis refold crosses
    // them (reports/WS86.md §6).
    long farSlot = 4 * EPOCH_LENGTH + 5;
    tracker.applyBlock(
        new LedgerPoint(farSlot, filled(32, 0xD0)), dijkstraBlock(farSlot, filled(32, 0xC0)));
    assertEquals(4, tracker.currentEpoch(), "the fold has raced 2 epochs past epoch 2");

    assertEquals(
        CertVerdict.VALID,
        verifier.verify(cert, parentHash, parentSlotInEpoch2),
        "epoch 2's committee must have been cached before the fold raced past it — losing it is a"
            + " cache-starvation defect, not a legitimate UNVERIFIABLE");
  }
}
