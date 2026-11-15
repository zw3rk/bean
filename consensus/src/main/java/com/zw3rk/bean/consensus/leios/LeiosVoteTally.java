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

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The testnet-respin per-announcing-RB <b>vote tally</b> — collects {@code [rbHash, voterId,
 * sig48]} committee votes for ONE announcing RB and assembles the real on-chain {@link LeiosCert}
 * {@code [signers_bitfield, 48B aggregate]} once the signers' cumulative normalized weight reaches
 * the certification threshold (τ = 3/4 on the respin net). Mirrors the upstream {@code
 * LeiosVoteState.hs} per-{@code RbHash} {@code PointState} (validate each vote → tally weight →
 * memoize the cert at the threshold) with {@code Cardano.Crypto.Leios}'s {@code
 * aggregateLeiosCert}.
 *
 * <ul>
 *   <li><b>Vote admission</b> ({@link #offer}): the vote must target this tally's {@code rbHash};
 *       its {@code voter_id} must resolve on the committee; its signature must verify under that
 *       seat's key over the 34-byte {@link #preimage} ({@code validateLeiosVote}); one vote per
 *       seat (a duplicate is dropped).
 *   <li><b>Aggregation</b>: the certificate's signature is the plain G1 point-sum of the accepted
 *       48-byte vote signatures (all over the same preimage, so the sum verifies under the summed
 *       keys); the bitfield names the contributing seats MSB-first.
 *   <li><b>Verification</b> ({@link #verify}): exact-length bitfield ({@code MalformedSigners}
 *       reject otherwise), Σ(set-bit voters' stake) ≥ τ·total, then ONE pairing of the aggregate
 *       signature against the set-bit voters' aggregated G2 keys over the same preimage ({@code
 *       verifyLeiosCert}).
 * </ul>
 *
 * <p><b>Mutable, confined.</b> One tally per in-flight announcing RB; not thread-safe — the owner
 * (e.g. {@code LeiosProducerService}'s per-RB context) serializes {@link #offer}. The committee +
 * key list are immutable snapshots taken at construction (an RB is tallied under the committee it
 * was announced under). See {@code lode/research/leios/respin-wire-2026-07.md} §"Certificate".
 */
public final class LeiosVoteTally {

  private static final System.Logger LOG = System.getLogger(LeiosVoteTally.class.getName());

  private final LeiosCommittee committee;
  private final List<byte[]> committeeKeys;

  /**
   * This tally's committee fingerprint, hashed once at construction: every {@code
   * certificate(evidence)} committee check reuses it instead of re-hashing the seat keys.
   */
  private final byte[] committeeFingerprint;

  private final byte[] rbHash;
  private final byte[] preimage;
  private final long tauNum;
  private final long tauDen;

  /**
   * Accepted votes: <b>network</b> seat (the {@code voter_id} the vote asserts, used for the cert
   * bitfield) → the accepted vote, kept sorted so the aggregate is deterministic.
   */
  private final TreeMap<Integer, Accepted> signatures = new TreeMap<>();

  /**
   * PERF-DS-R3-01 — cached cumulative signer-seat stake over {@link #signatures},
   * self-synchronizing with the map size. The normal {@link #offer} path extends it in O(1) when
   * the cache was valid before the insert; any out-of-band mutation (e.g. a test injecting entries
   * into {@code signatures} via reflection) desynchronizes the count and the next read recomputes
   * from {@link LeiosCommittee#signedStake}. {@code -1} means "uncached".
   */
  private long cachedSignedWeight = -1L;

  private int cachedSignedCount = -1;

  /**
   * The <b>local</b> committee seats already credited (WP16 dedup by signer identity): a pool that
   * signs cannot be counted twice even if it (maliciously) claims two different network seats.
   */
  /**
   * The signer seats counted so far — a bit per seat instead of a boxed set. Seats are non-negative
   * committee indices (invalid resolutions return before this is touched).
   */
  private final java.util.BitSet countedSigners = new java.util.BitSet();

  /** WP16-instr: votes counted only because identity-recovery placed them at a permuted seat. */
  private int recoveredVotes;

  /**
   * WP16-instr: votes whose signature verified against a committee key but at a weight too distant
   * to be a plausible σ-drift permutation — dropped, uncounted. A rising count means the tolerance
   * is too tight for the live drift (or the votes are genuinely inconsistent).
   */
  private int unrecoverableVotes;

  /** WP16-instr: votes no committee key verified at all (forged / wrong message / foreign RB). */
  private int invalidVotes;

  /**
   * CON-3: fingerprints of signatures that resolved INVALID on this tally — no committee key
   * verifies them, so re-checking is pure waste. A junk replay (the same forged vote offered again,
   * for any {@code voterId}) is dropped on lookup without spending a pairing. The verdict is stable
   * within a tally (fixed preimage + fixed committee) and the map is bounded ({@link
   * #REJECTED_CACHE_SIZE}, eldest evicted), so a random-signature flood cannot grow it: distinct
   * junk still pays the keyring-amortized check once each, replays pay nothing further. Confined
   * like the rest of the tally (the owner serializes {@link #offer}).
   */
  private final java.util.LinkedHashMap<RejectedSignature, Boolean> rejectedSignatures =
      new java.util.LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(
            java.util.Map.Entry<RejectedSignature, Boolean> eldest) {
          return size() > REJECTED_CACHE_SIZE;
        }
      };

  /** Bound on {@link #rejectedSignatures}: ~25 KiB of fingerprints per tally, worst case. */
  static final int REJECTED_CACHE_SIZE = 512;

  /** A rejected signature's fingerprint (defensive copy — the wire buffer is not retained). */
  private record RejectedSignature(byte[] signature) {
    @Override
    public boolean equals(Object o) {
      return o instanceof RejectedSignature that && Arrays.equals(signature, that.signature);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(signature);
    }
  }

  /** Defensive copy of a vote's wire signature bytes for the rejected set (never retained). */
  private static byte[] copySignature(byte[] signature) {
    return signature == null ? null : signature.clone();
  }

  /**
   * WP16-instr: votes that reached signer-identity resolution at all — the DENOMINATOR for {@link
   * #recoveredCount}, {@link #unrecoverableCount} and {@link #invalidCount}. Without it the three
   * are bare counts on the 🌿 status line and a reader cannot tell "3 invalid out of 4" from "3 out
   * of 4000". Incremented before the resolution, so it counts every vote that got as far as a
   * signature check (a wrong-RB / out-of-range / duplicate-seat vote never does).
   */
  private int resolvedVotes;

  /**
   * L-VFLOOD-instr: BLS pairings spent resolving signer identity on this tally — the cost the
   * vote-flood finding is about, as a machine-independent count: one per fast-path verification,
   * one per recovery-scanned signature ({@code e(sig, g2)}), and one per seat the tally's keyring
   * has had to pair ({@code e(H(m), pk)}, once per tally). {@code signatureCheckCount() /
   * resolvedCount()} is the mean pairing cost per vote.
   */
  private long signatureChecks;

  /**
   * The seat this node stamped on its OWN vote, or {@code -1} if it has not voted here.
   *
   * <p>Every peer vote arrives keyed by the wire {@code voter_id} — the NETWORK's seat — so its
   * bitfield bit resolves correctly against any verifier's committee. This node's own vote is the
   * one exception: it is stamped with {@code committee.voterId(poolId)}, this node's LOCAL seat,
   * because a node has no way to learn its own seat in the network's ordering. While the two
   * orderings agree that is the same number; when they differ, that single bit names whichever pool
   * the network seats there — a pool that did not sign — and the aggregate then verifies under no
   * committee. See {@link #certificate()}.
   */
  private int ownSeat = -1;

  /** WP16-instr: whether to emit the per-hit recovery lines (loud by default; off in tests). */
  private static final boolean LOG_RECOVERY =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.leios.recovery.log", "true"));

  /**
   * WP16 — one accepted vote: the 48-byte signature, plus the <b>local</b> committee seat of the
   * pool that actually signed it ({@code signerSeat}), recovered by which committee key verified
   * the signature. This is separate from the map key (the network {@code voter_id}): when bean's
   * committee ordering differs from the network's — a small per-pool σ drift permutes adjacent
   * near-equal-weight seats — the pool that signed at network seat {@code voter_id} sits at a
   * DIFFERENT local seat. The weight is charged to {@code signerSeat} (the true signer), while the
   * cert bitfield bit is the network {@code voter_id} the verifier will resolve against ITS
   * committee. See {@link #offer}.
   */
  private record Accepted(int signerSeat, byte[] signature) {}

  /**
   * @param committee the epoch committee the announcing RB was observed under
   * @param committeeKeys each member's 96-byte G2 voting key, indexed by {@code voter_id} (the
   *     pool-id-derived demo scheme: {@code BlsVote.publicKey(demoVoteSecretKeyFromPoolId(id))})
   * @param rbHash the announcing RB header hash (32 bytes) this tally collects votes for
   * @param tauNum τ numerator (3 on the respin net)
   * @param tauDen τ denominator (4 on the respin net)
   */
  public LeiosVoteTally(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      byte[] rbHash,
      long tauNum,
      long tauDen) {
    this(committee, committeeKeys, rbHash, tauNum, tauDen, null);
  }

  /**
   * As {@link #LeiosVoteTally(LeiosCommittee, List, byte[], long, long)}, with the committee
   * fingerprint supplied by a caller that already holds it (its seat-evidence cache check) —
   * skipping the re-hash. A {@code null} fingerprint is computed as before.
   */
  public LeiosVoteTally(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      byte[] rbHash,
      long tauNum,
      long tauDen,
      byte[] precomputedFingerprint) {
    if (committeeKeys.size() != committee.size()) {
      throw new IllegalArgumentException(
          "committee keys must be voter-indexed: "
              + committeeKeys.size()
              + " keys for "
              + committee.size()
              + " seats");
    }
    this.committee = committee;
    this.committeeKeys = List.copyOf(committeeKeys);
    this.committeeFingerprint =
        precomputedFingerprint == null
            ? LeiosSeatEvidence.fingerprint(this.committeeKeys)
            : precomputedFingerprint.clone();
    this.rbHash = rbHash.clone();
    this.preimage = preimage(rbHash);
    this.tauNum = tauNum;
    this.tauDen = tauDen;
  }

  /**
   * The respin vote/cert BLS preimage: exactly 34 bytes {@code 0x58 0x20 ‖ rb_header_hash(32)} —
   * the CBOR byte-string encoding of the announcing RB header hash ({@code SignableRepresentation
   * RbHash}).
   */
  public static byte[] preimage(byte[] rbHash) {
    if (rbHash.length != 32) {
      throw new IllegalArgumentException(
          "announcing_rb_hash must be 32 bytes, got " + rbHash.length);
    }
    // 0x58 0x20 is the CBOR head CborWriter.writeBytes emits for a 32-byte string.
    byte[] out = new byte[34];
    out[0] = (byte) 0x58;
    out[1] = (byte) 0x20;
    System.arraycopy(rbHash, 0, out, 2, 32);
    return out;
  }

  /**
   * Offer THIS node's own vote — identical to {@link #offer} except that the seat it claims is
   * recorded as {@link #ownSeat}, because it alone is stamped from this node's LOCAL committee
   * ordering rather than read off the wire. {@link #certificate()} needs to know which bit that is
   * so it can drop it when the orderings are shown to differ.
   */
  public boolean offerOwn(CastVote vote) {
    return offerOwn(vote.rbHash(), vote.voterId(), vote.signature());
  }

  /**
   * {@link #offerOwn(CastVote)} over borrowed wire arrays: {@code voteRbHash} and {@code signature}
   * are only read during validation; the stored {@code Accepted} carries its own copy of the
   * signature. The caller must not mutate them for the duration of the call (no retention past
   * return).
   */
  public boolean offerOwn(byte[] voteRbHash, int voterId, byte[] signature) {
    boolean accepted = offer(voteRbHash, voterId, signature);
    if (accepted) {
      ownSeat = voterId;
    }
    return accepted;
  }

  /**
   * Offer a received vote: accepted iff it targets this RB, its {@code voter_id} is in committee
   * range, its signature verifies under the <b>claimed seat's</b> committee key, and neither its
   * network seat nor the pool that signed it has been counted yet. Invalid votes are dropped
   * (returning {@code false}), never fatal — the upstream receipt rule.
   *
   * <p><b>WP16 — signer-identity recovery.</b> The wire vote is {@code [rbHash, voter_id, sig]}
   * where {@code voter_id} is the signer's seat in the <b>network's</b> committee. Bean derives its
   * committee from the same {@code nesPd} but its per-pool active stake (the frozen {@code set}
   * snapshot) drifts slightly from the network's — enough to permute a handful of adjacent
   * near-equal-weight seats (live magic-164: 9 of 42 seats mis-ordered, so ~12% of signer weight
   * was dropped and the tally plateaued at ~64% &lt; τ=75% even when bean tracked the exact
   * certified RB). The committee MEMBERSHIP is identical, only the order differs, so the signer is
   *
   * <p><b>L-VOTEID — fail closed on the claim.</b> The {@code voter_id} is not signed (upstream
   * {@code signLeiosVote} signs the RB hash only), so a signature that verifies only under ANOTHER
   * seat is never accepted for the claimed one — {@link #resolveSignerSeat} returns {@link
   * #RESOLVE_UNRECOVERABLE} on {@code voterId != seat} and the vote is dropped, whether the weights
   * are near or far (CON-23: no stake comparison is applied). Only the claimed seat's key accepting
   * the signature counts the vote.
   */
  public boolean offer(CastVote vote) {
    return offer(vote.rbHash(), vote.voterId(), vote.signature());
  }

  /**
   * {@link #offer(CastVote)} over borrowed wire arrays: {@code voteRbHash} and {@code signature}
   * are only read during validation; the stored {@code Accepted} carries its own copy of the
   * signature. The caller must not mutate them for the duration of the call (no retention past
   * return).
   */
  public boolean offer(byte[] voteRbHash, int voterId, byte[] signature) {
    if (!Arrays.equals(voteRbHash, rbHash)) {
      return false; // a vote for a different announcing RB
    }
    if (voterId < 0 || voterId >= committee.size()) {
      return false; // SignerNotInCommittee (voter_id past the committee bound)
    }
    if (signatures.containsKey(voterId)) {
      return false; // AlreadyKnown — one vote per network seat
    }
    if (!rejectedSignatures.isEmpty()
        && rejectedSignatures.containsKey(new RejectedSignature(signature))) {
      // CON-3: this exact signature already resolved INVALID on this tally (fixed preimage +
      // fixed committee, so the verdict cannot change) — drop the replay without spending a
      // pairing. Counted exactly like a fresh INVALID so the status-line rate stays truthful.
      resolvedVotes++;
      logInvalid(voterId, ++invalidVotes);
      return false;
    }
    resolvedVotes++;
    Resolution resolution = resolveSignerSeat(voterId, signature);
    int signerSeat = resolution.seat();
    if (signerSeat == RESOLVE_INVALID) {
      // WP16-instr: NOT a σ-drift permutation — no committee key at all verifies this signature,
      // so the pool the NETWORK seats at voterId is one bean's committee does not hold. That is
      // the set difference the drift analysis can only bound from below, and it used to be
      // counted and thrown away. Naming the claimed seat here is what turns "bean is short some
      // pools" into "bean is short THESE pools" (throttled — see logInvalid).
      rejectedSignatures.put(new RejectedSignature(copySignature(signature)), Boolean.TRUE);
      logInvalid(voterId, ++invalidVotes);
      return false; // no committee key verifies it (forged, wrong message, or a foreign RB's vote)
    }
    if (signerSeat == RESOLVE_UNRECOVERABLE) {
      // WP16-instr: a real committee member signed, but at a seat whose weight is too far from
      // seat[voterId] to be a plausible σ-drift permutation. This is the counter to watch — a
      // rising unrecoverable count means the drift permutes seats by MORE than the tolerance
      // (widen it) or the vote is genuinely inconsistent.
      unrecoverableVotes++;
      logUnrecoverable(voterId, resolution.verifiedSeat());
      return false;
    }
    if (countedSigners.get(signerSeat)) {
      return false; // this pool already signed (under another claimed seat) — count it once
    }
    countedSigners.set(signerSeat);
    if (signerSeat != voterId) {
      recoveredVotes++; // WP16-instr: counted only because identity-recovery placed it
      logRecovery("recovered", voterId, signerSeat);
    }
    // The stored signature is an owned copy: the caller's array is only borrowed.
    signatures.put(voterId, new Accepted(signerSeat, signature.clone()));
    if (cachedSignedCount == signatures.size() - 1 && cachedSignedWeight >= 0L) {
      cachedSignedWeight += committee.members().get(signerSeat).stake();
      cachedSignedCount = signatures.size();
    }
    return true;
  }

  /** {@link #resolveSignerSeat} sentinels: no key verifies, or verified-but-not-at-the-claim. */
  private static final int RESOLVE_INVALID = -1;

  private static final int RESOLVE_UNRECOVERABLE = -2;

  /**
   * L-VOTEID — the outcome of signer-identity resolution: {@code seat} is the local committee seat
   * to charge the weight to, or one of the {@link #RESOLVE_INVALID} / {@link
   * #RESOLVE_UNRECOVERABLE} sentinels; {@code verifiedSeat} is the local seat whose key actually
   * verified the signature ({@code -1} when none did).
   *
   * <p>The two differ only on the UNRECOVERABLE path, and carrying the identity out is the whole
   * point of the record: there the signer <em>is</em> known — the vote is dropped because it
   * verified at another seat than claimed ({@code voterId != seat}), not because it is
   * unattributable — but the seat used to be discarded at the {@code return}, so the drop line
   * could only describe what bean EXPECTED at the claimed seat and left the pool that actually
   * signed to be inferred. Re-deriving it after the fact would cost a second pass of pairings, so
   * it rides out of the resolution instead.
   */
  private record Resolution(int seat, int verifiedSeat) {}

  /**
   * L-VOTEID — the local committee seat of the pool that signed {@code signature}: {@code voterId}
   * on the fast path (bean's order agrees with the network here); {@link #RESOLVE_UNRECOVERABLE}
   * when a committee key DOES verify but at any other seat than claimed ({@code voterId != seat} —
   * an inconsistent / replayed vote, never folded into a cert); {@link #RESOLVE_INVALID} when no
   * committee key verifies at all. BLS makes the verifying key unique.
   *
   * <p><b>No tolerance check.</b> A σ-drift permutation only ever reorders pools of <em>near-equal
   * weight</em> (the reward drift that permutes them is a fraction of a percent; live magic-164
   * gaps were &lt; 0.15%), but L-VOTEID fails closed on the CLAIM regardless: the voter_id is not
   * signed, so a vote that verifies only under another seat is dropped whether the weights are near
   * or far. There is deliberately no stake comparison here (CON-23).
   */
  private Resolution resolveSignerSeat(int voterId, byte[] signature) {
    signatureChecks++;
    if (BlsVote.verifyDemoVote(committeeKeys.get(voterId), preimage, signature)) {
      return new Resolution(voterId, voterId); // fast path: bean's order agrees with the network
    }
    // L-VFLOOD: the scan asks the SAME question of every seat — "does this key verify this
    // signature?" — so it goes through the tally's keyring: e(sig, g2) once for this vote, each
    // seat's e(H(m), pk) once for the whole tally. Seat order, the predicate and therefore every
    // verdict are unchanged; a junk vote now costs O(1) pairings instead of O(committee).
    signatureChecks++; // e(sig, g2)
    java.util.Optional<BlsVote.DemoVoteKeyring.PreparedSignature> prepared =
        keyring().prepare(signature);
    if (prepared.isEmpty()) {
      return new Resolution(RESOLVE_INVALID, -1); // not a signature point: no key verifies it
    }
    for (int seat = 0; seat < committeeKeys.size(); seat++) {
      if (seat != voterId && verifiesUnder(prepared.get(), seat)) {
        // L-VOTEID: fail closed on the CLAIM. The voter_id is not signed (upstream signLeiosVote
        // signs the RB hash only), so a signature that verifies only under ANOTHER seat is never
        // accepted for the claimed one — upstream validateLeiosVote checks the claimed seat's key
        // alone (ouroboros-consensus 27fa649f LeiosDemoTypes.hs:1206-1226). The verifying seat
        // still rides out, so the drop line names the pool that signed.
        int verdict = RESOLVE_UNRECOVERABLE;
        return new Resolution(verdict, seat);
      }
    }
    return new Resolution(RESOLVE_INVALID, -1);
  }

  /**
   * L-VFLOOD: the per-tally keyring over this RB's preimage and the committee keys, built on the
   * first recovery scan (most tallies never need one). Confined like the rest of the tally.
   */
  private BlsVote.DemoVoteKeyring keyring;

  /** L-VFLOOD-instr: seats whose {@code e(H(m), pk)} the keyring has computed (counted once). */
  private boolean[] keyPaired;

  private BlsVote.DemoVoteKeyring keyring() {
    if (keyring == null) {
      keyring = BlsVote.demoVoteKeyring(committeeKeys, preimage);
      keyPaired = new boolean[committeeKeys.size()];
    }
    return keyring;
  }

  /** {@code seat}'s key verifies the prepared signature; counts the seat's one-time pairing. */
  private boolean verifiesUnder(BlsVote.DemoVoteKeyring.PreparedSignature prepared, int seat) {
    if (!keyPaired[seat]) {
      keyPaired[seat] = true;
      signatureChecks++;
    }
    return prepared.verifiesUnder(seat);
  }

  /**
   * WP16-instr: one line per recovery decision — {@code voterId=N seat[N]=poolX → verified as poolY
   * (seat M, weight w)} — so a live log discriminates "recovery is firing" from "recovery isn't
   * lifting the tally".
   */
  private void logRecovery(String kind, int voterId, int signerSeat) {
    if (!LOG_RECOVERY) {
      return;
    }
    LeiosCommittee.Member signer = committee.member(signerSeat).orElseThrow();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🔎 vote %s: rb=%s voterId=%d seat[%d]=%s → verified as %s (seat %d, weight %d)",
            kind,
            shortHex(rbHash),
            voterId,
            voterId,
            seatPool(voterId),
            shortHex(signer.poolId()),
            signerSeat,
            signer.stake()));
  }

  /**
   * WP16-instr: the distant-weight drop, now naming <b>both</b> ends. The claimed seat says what
   * bean expected; the resolved signer says which pool actually signed and at what weight. The
   * earlier line printed only the claimed end, so the signer had to be inferred from the
   * surrounding seat table (see {@link Resolution}). CON-23: no tolerance is applied — any
   * cross-seat verification fails closed (L-VOTEID) — so the line no longer names one.
   */
  private void logUnrecoverable(int voterId, int signerSeat) {
    if (!LOG_RECOVERY) {
      return;
    }
    LeiosCommittee.Member signer = committee.member(signerSeat).orElseThrow();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🔎 vote UNRECOVERABLE: rb=%s voterId=%d seat[%d]=%s (weight %d) → signed by %s"
                + " (seat %d, weight %d) — a committee member signed but at another seat;"
                + " dropped (fail closed: the voter_id is not signed)",
            shortHex(rbHash),
            voterId,
            voterId,
            seatPool(voterId),
            committee.member(voterId).map(LeiosCommittee.Member::stake).orElse(0L),
            shortHex(signer.poolId()),
            signerSeat,
            signer.stake()));
  }

  /**
   * How many INVALID votes to name per announcing RB before the line is sampled. A vote no
   * committee key verifies is one the network seats at a pool bean does not hold, and the pools in
   * that set difference are what we are after — the first few per RB catch them all when the
   * deficit is the handful the drift analysis measured, while a systemic mismatch (bean's whole
   * committee wrong) collapses to the {@link #INVALID_LOG_EVERY} sample instead of one line per
   * received vote. Bounded worst case: {@code INVALID_LOG_FIRST} lines per RB, i.e. a few hundred
   * lines an hour at respin RB cadence, against a log that has to stay greppable at 4+ GB.
   */
  private static final int INVALID_LOG_FIRST = 4;

  /**
   * Sample rate for invalid votes past the first few on ONE RB (mirrors {@code
   * EbFoldingBlockSink.FRONTIER_SKIP_LOG_EVERY} / {@code
   * LedgerStateTracker.FOLD_FAILURE_LOG_EVERY}: log the first, then sample). The COUNT is never
   * suppressed — it rides the 🌿 periodic status line as {@code invalid=}, with {@code resolved=}
   * beside it as the denominator.
   */
  private static final int INVALID_LOG_EVERY = 100;

  /**
   * Process-wide ceiling on INVALID lines, on top of the per-RB clock above. The per-RB throttle
   * bounds one tally; it does not bound the producer, because each new announcing RB starts a fresh
   * allowance. This caps the total so a systemic mismatch — the very case this instrumentation is
   * for — cannot flood the 4 GB log it is meant to make readable, nor slow the offer path it runs
   * inside. The COUNT still rides the status line unthrottled, so exhausting the budget loses
   * detail, never the magnitude.
   */
  private static final java.util.concurrent.atomic.AtomicLong INVALID_LOG_BUDGET =
      new java.util.concurrent.atomic.AtomicLong(
          Long.getLong("cardano.bean.leios.invalidLogBudget", 2_000L));

  /** Test seam: the remaining process-wide INVALID-line allowance. */
  static long remainingInvalidLogBudgetForTest() {
    return INVALID_LOG_BUDGET.get();
  }

  /**
   * Test seam for {@link #INVALID_LOG_BUDGET}: set the remaining allowance. Package-private, no
   * production caller — the budget must be pinned by a regression, because a ceiling nothing tests
   * is a ceiling a later edit deletes silently, and its absence is invisible until a live producer
   * floods its own diagnostic log.
   */
  static void setInvalidLogBudgetForTest(long remaining) {
    INVALID_LOG_BUDGET.set(remaining);
  }

  /**
   * WP16-instr: an unverifiable vote, named. {@code n} is this tally's running invalid count, used
   * as the throttle clock, so the throttle is per announcing RB — every RB names its first few
   * rather than one RB's flood starving the rest.
   */
  private void logInvalid(int voterId, int n) {
    if (!LOG_RECOVERY || (n > INVALID_LOG_FIRST && n % INVALID_LOG_EVERY != 0)) {
      return;
    }
    // GLOBAL bound on top of the per-RB clock. Per-RB alone is not a rate limit: every new RB
    // refreshes the first-N allowance, so ~1 announcing RB/s makes a floor of 14,400 lines/hour,
    // and
    // the 600-slot retention lets thousands of live contexts each spend their allowance at once.
    // This printf runs INSIDE the offer path, so unbounded logging would delay vote processing —
    // perturbing the very producer this instrumentation exists to measure.
    if (INVALID_LOG_BUDGET.decrementAndGet() < 0) {
      return;
    }
    // Say ONLY what verification established: no key in BEAN's committee verifies this signature.
    // It does NOT establish who the network seats, and it does not establish that the vote is
    // honest — a malformed or forged signature reaches this same branch. seat[N] is BEAN's own
    // occupant of that index, printed as the local reference point, not as an identification of the
    // signer. Over-claiming here would hand an operator a committee-set conclusion that hostile
    // input can manufacture.
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🔎 vote INVALID: rb=%s voterId=%d — no key in bean's committee verifies it (bean"
                + " seats %s at %d; the signer is NOT identified, and malformed/forged input lands"
                + " here too) (invalid #%d on this rb)",
            shortHex(rbHash), voterId, seatPool(voterId), voterId, n));
  }

  /** Short hex of the pool bean seats at {@code seat}, or {@code ?} when it seats none. */
  private String seatPool(int seat) {
    return committee.member(seat).map(m -> shortHex(m.poolId())).orElse("?");
  }

  private static String shortHex(byte[] b) {
    String h = java.util.HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }

  /** WP16-instr: votes counted only via identity-recovery (a σ-drift-permuted seat). */
  public int recoveredCount() {
    return recoveredVotes;
  }

  /** WP16-instr: votes a committee member signed but too weight-distant to place (dropped). */
  public int unrecoverableCount() {
    return unrecoverableVotes;
  }

  /** WP16-instr: votes no committee key verified (forged / wrong message / a foreign RB's vote). */
  public int invalidCount() {
    return invalidVotes;
  }

  /**
   * CON-3: distinct signatures currently remembered as INVALID on this tally — never above {@link
   * #REJECTED_CACHE_SIZE}.
   */
  int rejectedCacheSize() {
    return rejectedSignatures.size();
  }

  /**
   * WP16-instr: votes that reached a signature check on this tally — the denominator the recovered
   * / unrecoverable / invalid counts are rates OF.
   */
  public int resolvedCount() {
    return resolvedVotes;
  }

  /** L-VFLOOD-instr: pairing checks spent on signer resolution so far (see the field). */
  public long signatureCheckCount() {
    return signatureChecks;
  }

  /** Number of accepted votes so far. */
  public int collectedCount() {
    return signatures.size();
  }

  /**
   * w44 adaptive endorsements ({@code LeiosVoteState.queryVoters}): each accepted signer's pool id
   * (lower-case hex) to its weight, the seat's stake as a share of total active stake. Keyed by the
   * SIGNER's pool (the recovered local seat), the identity its weight is charged to. Empty with no
   * votes or no stake. Read under the same monitor that guards {@link #offer}.
   */
  public java.util.Map<String, Double> signerWeights() {
    java.util.Map<String, Double> out = new java.util.HashMap<>();
    long total = committee.totalActiveStake();
    if (total <= 0) {
      return out;
    }
    for (Accepted a : signatures.values()) {
      committee
          .member(a.signerSeat())
          .ifPresent(
              m ->
                  out.putIfAbsent(
                      java.util.HexFormat.of().formatHex(m.poolId()),
                      (double) m.stake() / (double) total));
    }
    return out;
  }

  /**
   * WP15 introspection: the accepted seats' cumulative stake as a fraction of total active stake
   * ({@code 0.0 – 1.0}) — how close this tally is to the τ quorum. Not synchronized here; callers
   * must read it under the same monitor that guards {@link #offer} (the producer's per-RB context).
   */
  public double signedWeightFraction() {
    if (signatures.isEmpty() || committee.totalActiveStake() == 0) {
      return 0.0;
    }
    return (double) cachedSignedStake() / committee.totalActiveStake();
  }

  /** Whether the accepted seats' cumulative stake weight has reached τ ({@code ≥ τ·total}). */
  public boolean hasQuorum() {
    if (signatures.isEmpty()) {
      return false;
    }
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    return LeiosCommittee.atLeastRatio(
        cachedSignedStake(), committee.totalActiveStake(), tauNum, tauDen);
  }

  /**
   * PERF-DS-R3-01 — the cumulative signer-seat stake without allocating the seat list on the hot
   * path. When the cache is synchronized with {@link #signatures} (the normal {@link #offer} path
   * keeps it so), it is returned directly; otherwise it is recomputed exactly as before via {@link
   * LeiosCommittee#signedStake} over {@link #signerSeats()} and re-cached.
   */
  private long cachedSignedStake() {
    if (cachedSignedCount == signatures.size() && cachedSignedWeight >= 0L) {
      return cachedSignedWeight;
    }
    long weight = committee.signedStake(signerSeats());
    cachedSignedWeight = weight;
    cachedSignedCount = signatures.size();
    return weight;
  }

  /**
   * WP16 — the <b>local</b> seats of the pools that actually signed (the recovered signer seats),
   * for the weight/quorum sum. Distinct from the network {@code voter_id}s the cert bitfield uses:
   * a σ-drift-permuted signer contributes its true pool's weight (its local seat), while the cert
   * still names the network seat the vote asserted. Equal to the keys on the correctly-ordered
   * majority.
   */
  private java.util.List<Integer> signerSeats() {
    java.util.List<Integer> seats = new java.util.ArrayList<>(signatures.size());
    for (Accepted a : signatures.values()) {
      seats.add(a.signerSeat());
    }
    return seats;
  }

  /**
   * The assembled {@code [signers_bitfield, aggregate]} certificate once {@link #hasQuorum}; empty
   * before, and empty whenever this tally cannot stand behind what the bitfield asserts.
   *
   * <p>The aggregate is the plain G1 point-sum of the accepted vote signatures, and the bitfield
   * names the NETWORK seats (the {@code voter_id}s the votes asserted) so a verifier resolves each
   * bit against ITS committee back to the signing pool (WP16).
   *
   * <p><b>This node's own seat.</b> bean emitted an invalid certificate onto the testnet respin net
   * (block 98458, slot 2802185) and every honest node rejected it. Every PEER vote is keyed by its
   * wire {@code voter_id} — the network's seat — so its bit resolves correctly against any
   * verifier's committee. This node's own vote ({@link #offerOwn}) is the one exception: it is
   * stamped with this node's LOCAL seat, because a node cannot learn its own seat in the network's
   * ordering. When recovery has fired (recovered or unrecoverable votes present), the two orderings
   * demonstrably differ, so that one bit may name a pool that did not sign. The own seat is then
   * dropped and quorum re-checked on the peer votes alone; if they miss τ, no certificate is
   * produced. Peer votes are kept either way — they were never in the wrong space, and a blanket
   * refusal would throw away exactly the certificates WP16 recovers.
   *
   * <p><b>No self-verify.</b> The assembled certificate is NOT re-verified here, and callers must
   * not assume it was. {@code c7954b21f} added a self-verify against this node's own committee and
   * {@code 221f5019a} removed it on purpose: under σ-drift — WP16's premise — a certificate that is
   * valid against the network's committee can fail against this node's, so the check would decline
   * good certificates, and it would still pass a uniformly-wrong committee view, so it would not
   * have caught block 98458 either. What stands in for it: each accepted signature was verified
   * individually under the key of the seat it is charged to ({@link #offer}), and the aggregate is
   * their plain point-sum.
   *
   * <p><b>Bean-local.</b> With L-VOTEID (fail-closed) every bit is in THIS committee's seat space —
   * a vote verifying at any other seat resolves {@link #RESOLVE_UNRECOVERABLE} and never reaches
   * the bitfield — the own bit included, so this certificate is network-valid only while this
   * committee's seat order equals the network's. A producer must embed {@link
   * #certificate(LeiosSeatEvidence)}.
   */
  public Optional<LeiosCert> certificate() {
    // ONE source of the quorum test and the own-seat drop: the snapshot. This method adds only the
    // logging and the aggregation.
    FullSnapshot snap = fullSnapshot();
    if (!snap.quorum()) {
      return Optional.empty();
    }
    // L-VOTEID: the unrecoverable count no longer drops the own bit — any peer can raise it with
    // one re-stamped vote and so suppress this node's certification. With recovery retired,
    // recoveredVotes stays 0 and the drop never fires: the own bit is safe only while this
    // node's seat order equals the network's (exact σ; WS60 §5, WS72).
    if (snap.declined()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🚫 [leios] declining to certify RB %s: %d recovered + %d unrecoverable vote(s)"
                  + " show this node's committee ordering differs from the network's, so its OWN"
                  + " seat %d is not a network seat; without that vote the remaining %d peer"
                  + " vote(s) miss τ",
              java.util.HexFormat.of().formatHex(rbHash).substring(0, 8),
              recoveredVotes,
              unrecoverableVotes,
              ownSeat,
              snap.peerVotes()));
      return Optional.empty();
    }
    if (snap.ownDropped()) {
      // This node's own seat is the ONE bit not in network space, and recovery firing is direct
      // evidence that the two spaces differ here.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚠ [leios] RB %s: dropping this node's OWN vote (local seat %d) from the"
                  + " certificate — %d recovered vote(s) show the orderings differ, so that bit"
                  + " would name a seat whose key did not sign; the %d peer vote(s) still reach τ",
              java.util.HexFormat.of().formatHex(rbHash).substring(0, 8),
              ownSeat,
              recoveredVotes,
              snap.peerVotes()));
    }
    return assemble(snap);
  }

  /**
   * What {@link #fullSnapshot()} copies out of the tally: enough to assemble the full certificate
   * LATER and elsewhere, so the expensive BLS aggregation need not run under the owner's monitor.
   *
   * @param bits bit (voter id) to accepted signature, the bits {@link #certificate()} would use;
   *     empty when there is no quorum or the own-seat drop leaves none
   */
  public record FullSnapshot(
      int collected,
      boolean quorum,
      int committeeSize,
      java.util.TreeMap<Integer, byte[]> bits,
      boolean declined,
      boolean ownDropped,
      int peerVotes) {}

  /**
   * The accessor behind {@link #certificate()} and the shadow: copy the accepted entries the
   * certificate aggregates, applying the quorum test and the own-seat drop after recovery.
   * Aggregates nothing and logs nothing. {@code declined}: quorum was reached but the own-seat
   * drop leaves the peers below tau (no bits). {@code ownDropped}: the own bit was dropped and the
   * peers still reach tau. Call under the monitor that guards {@link #offer}; assemble with {@link
   * #assemble} outside it.
   */
  public FullSnapshot fullSnapshot() {
    java.util.TreeMap<Integer, byte[]> out = new java.util.TreeMap<>();
    boolean quorum = hasQuorum();
    boolean declined = false;
    boolean dropped = false;
    int peers = signatures.size();
    if (quorum) {
      java.util.NavigableMap<Integer, Accepted> bits = signatures;
      if (ownSeat >= 0 && recoveredVotes > 0) {
        bits = new TreeMap<>(signatures);
        bits.remove(ownSeat);
        peers = bits.size();
        java.util.List<Integer> remaining = new ArrayList<>(bits.size());
        for (Accepted a : bits.values()) {
          remaining.add(a.signerSeat());
        }
        declined = bits.isEmpty() || !committee.reachesQuorum(remaining, tauNum, tauDen);
        dropped = !declined;
      }
      if (!declined) {
        for (java.util.Map.Entry<Integer, Accepted> e : bits.entrySet()) {
          out.put(e.getKey(), e.getValue().signature());
        }
      }
    }
    return new FullSnapshot(
        signatures.size(), quorum, committee.size(), out, declined, dropped, peers);
  }

  /** Assemble the certificate of a {@link FullSnapshot}; empty when it holds no bits (CRY33-1). */
  public static Optional<LeiosCert> assemble(FullSnapshot snapshot) {
    if (snapshot.bits().isEmpty()) {
      return Optional.empty();
    }
    byte[] aggSig = BlsVote.aggregateSignatures(new ArrayList<>(snapshot.bits().values()));
    if (aggSig == null) {
      return Optional.empty();
    }
    return Optional.of(
        new LeiosCert(
            LeiosCert.bitfield(snapshot.committeeSize(), snapshot.bits().keySet()), aggSig));
  }

  /**
   * DRY-D-1: the shared assembly tail — the bitfield over {@code bits}' keys plus the plain G1
   * point-sum of their signatures. Empty when the votes cancelled to the identity (CRY33-1).
   */
  private Optional<LeiosCert> assembleCertificate(java.util.NavigableMap<Integer, Accepted> bits) {
    List<byte[]> sigs = new ArrayList<>(bits.size());
    for (Accepted a : bits.values()) {
      sigs.add(a.signature());
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    if (aggSig == null) {
      return Optional.empty(); // CRY33-1: the votes cancelled to the identity — no certificate
    }
    return Optional.of(new LeiosCert(LeiosCert.bitfield(committee.size(), bits.keySet()), aggSig));
  }

  /**
   * WS93 — the certificate a PRODUCER may embed: {@link #certificate()} restricted to the bits that
   * network-adopted certificates prove ({@link LeiosSeatEvidence#provable}), with quorum re-checked
   * on what remains. Empty when the evidence is about a different committee, or when the provable
   * bits miss τ.
   *
   * <p>Why this is enough: under fail-closed every bit holds a signature that verified under THIS
   * committee's key at that seat (peers at the seat they claim, this node at its local seat). On
   * provable bits the network's committee holds the same set of keys, so the aggregate verifies
   * under the network's committee, whatever this node's own seat order is (proof: {@link
   * LeiosSeatEvidence}). Quorum is checked under this node's stake.
   */
  public Optional<LeiosCert> certificate(LeiosSeatEvidence evidence) {
    java.util.Objects.requireNonNull(evidence, "evidence");
    if (!hasQuorum()) {
      return Optional.empty();
    }
    if (!evidence.describes(committeeKeys, committeeFingerprint)) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🚫 [leios] declining to certify RB %s: the network evidence is about a different"
                  + " committee than this tally's",
              java.util.HexFormat.of().formatHex(rbHash).substring(0, 8)));
      return Optional.empty();
    }
    java.util.Set<Integer> provable = evidence.provable(signatures.keySet());
    TreeMap<Integer, Accepted> bits = new TreeMap<>();
    java.util.List<Integer> weighed = new ArrayList<>();
    for (java.util.Map.Entry<Integer, Accepted> e : signatures.entrySet()) {
      if (provable.contains(e.getKey())) {
        bits.put(e.getKey(), e.getValue());
        weighed.add(e.getValue().signerSeat());
      }
    }
    if (bits.isEmpty() || !committee.reachesQuorum(weighed, tauNum, tauDen)) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🚫 [leios] declining to certify RB %s: %d of %d bit(s) are proven by %d network"
                  + " certificate(s)%s; the proven bits miss τ",
              java.util.HexFormat.of().formatHex(rbHash).substring(0, 8),
              bits.size(),
              signatures.size(),
              evidence.certificateCount(),
              ownSeat >= 0 && !bits.containsKey(ownSeat)
                  ? " (this node's own seat " + ownSeat + " is not proven)"
                  : ""));
      return Optional.empty();
    }
    if (bits.size() < signatures.size()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚠ [leios] RB %s: certifying with %d of %d bit(s) — the rest are not proven by the"
                  + " %d network certificate(s)%s",
              java.util.HexFormat.of().formatHex(rbHash).substring(0, 8),
              bits.size(),
              signatures.size(),
              evidence.certificateCount(),
              ownSeat >= 0 && !bits.containsKey(ownSeat)
                  ? " (this node's own seat " + ownSeat + " is dropped)"
                  : ""));
    }
    return assembleCertificate(bits);
  }

  /**
   * The verification key a <b>keyless</b> seat carries in a committee key list: 96 zero bytes, not
   * a valid compressed G2 point, so it can never match a registered key. A seat whose registration
   * is absent or whose proof of possession failed keeps its index with this placeholder (see {@code
   * LeiosProducerService.buildW32CommitteeState}). A fresh copy.
   */
  public static byte[] keylessSeatKey() {
    return new byte[BlsVote.PUBLIC_KEY_SIZE];
  }

  /**
   * Certificates refused because a set bit names a seat bean holds keyless (process-wide). Upstream
   * refuses those too (SignerWithoutKey), so on an agreeing committee this stays at zero: a network
   * certificate only sets the bits of seats that voted, and a keyless seat cannot vote. A rising
   * count therefore means bean's committee lacks a key the network's committee holds (a seat bean
   * failed to key), which an enforcing node turns into a refused, valid CertRB. Count first.
   */
  private static final java.util.concurrent.atomic.AtomicLong KEYLESS_SIGNER_REFUSALS =
      new java.util.concurrent.atomic.AtomicLong();

  /** {@link #KEYLESS_SIGNER_REFUSALS}. */
  public static long keylessSignerRefusals() {
    return KEYLESS_SIGNER_REFUSALS.get();
  }

  private static void countKeylessSigner(int seat) {
    long n = KEYLESS_SIGNER_REFUSALS.incrementAndGet();
    if (Long.bitCount(n) == 1) { // the 1st, 2nd, 4th, 8th … : visible, never a flood
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[leios] certificate refused: its bit for seat %d names a seat this node holds"
                  + " keyless (SignerWithoutKey, refusal #%d). The network's committee keys that"
                  + " seat if its certificates verify elsewhere: check the seat's registered"
                  + " leios_key, its proof of possession and its key age",
              seat, n));
    }
  }

  /** Whether {@code key} is the {@link #keylessSeatKey} placeholder. */
  public static boolean isKeylessSeatKey(byte[] key) {
    if (key == null || key.length != BlsVote.PUBLIC_KEY_SIZE) {
      return false;
    }
    for (byte b : key) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }

  /**
   * Verify a respin certificate against a committee (the upstream {@code verifyLeiosCert}): the
   * bitfield must be exactly {@code ⌈N/8⌉} bytes; no set bit may name a keyless seat ({@link
   * #isKeylessSeatKey}); the set-bit seats' cumulative stake must reach {@code τ·total}; and the
   * aggregate signature must verify — ONE pairing — under the set-bit seats' aggregated G2 keys
   * over the 34-byte preimage of {@code rbHash}. Returns {@code false} (never throws) on any
   * malformed input.
   *
   * <p>HC65: keyless bits are refused before any weight is counted, as upstream's {@code
   * SignerWithoutKey} (cardano-base fbfb3f05 cardano-crypto-leios Cardano/Crypto/Leios.hs:309-314),
   * so a keyless seat's stake can never pad the total towards τ. The verdict was already {@code
   * false} for such a certificate — the placeholder fails point validation in the aggregate — but
   * only after the weight predicate had counted it.
   */
  public static boolean verify(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      byte[] rbHash,
      LeiosCert cert,
      long tauNum,
      long tauDen) {
    return verify(committee, committeeKeys, rbHash, cert, null, tauNum, tauDen);
  }

  /**
   * As {@link #verify(LeiosCommittee, List, byte[], LeiosCert, long, long)} over an
   * already-expanded signer list: a caller that decoded the certificate once passes its {@code
   * voterIds} expansion (or {@code null} to expand here) instead of expanding the bitfield twice.
   */
  public static boolean verify(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      byte[] rbHash,
      LeiosCert cert,
      List<Integer> signerIds,
      long tauNum,
      long tauDen) {
    try {
      if (committeeKeys.size() != committee.size() || !cert.bitfieldSizedFor(committee.size())) {
        return false; // MalformedSigners
      }
      List<Integer> ids = signerIds != null ? signerIds : cert.voterIds(committee.size());
      List<byte[]> signerKeys = new ArrayList<>(ids.size());
      for (int id : ids) {
        byte[] key = committeeKeys.get(id);
        if (isKeylessSeatKey(key)) {
          countKeylessSigner(id);
          return false; // SignerWithoutKey — before any weight is counted (HC65)
        }
        signerKeys.add(key);
      }
      if (ids.isEmpty() || !committee.reachesQuorum(ids, tauNum, tauDen)) {
        return false; // InsufficientWeight
      }
      return BlsVote.verifyDemoVote(
          BlsVote.aggregatePublicKeys(signerKeys), preimage(rbHash), cert.aggregatedSignature());
    } catch (RuntimeException malformed) {
      return false; // InvalidSignature / malformed points — reject, never throw
    }
  }
}
