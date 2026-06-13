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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * Praos block-header validation wired into the follow loop in <b>monitor mode</b> (CONS-1, first
 * increment). For each followed header it runs {@link HeaderValidator#verify} — the full chain of
 * trust (operational cert, KES signature, VRF certificate, and the leader-VRF stake threshold) —
 * against the maintained Praos state, and <em>logs</em> any divergence. It never rejects: like the
 * {@link BlockValidator} CONS-2 monitor, this lets a soak confirm bean's header validation agrees
 * with the network on real headers before enforce mode is ever enabled (enforcing before that risks
 * halting on a valid header — a self-inflicted chain split).
 *
 * <p><b>Scope of this increment.</b> The epoch nonce is the one loaded from the snapshot's {@code
 * PraosState} ({@link com.zw3rk.bean.ledger.conway.SnapshotLoader#loadNonces}); it is correct
 * for every header in the snapshot's epoch (the epoch nonce is fixed at the prior boundary). The
 * relative stake {@code σ} for a header's issuer comes from the snapshot's pool distribution
 * ({@code loadPoolDistr}). We therefore validate headers <em>within the snapshot's epoch</em> and
 * <em>pause</em> (logging once) at the first epoch boundary the follower crosses: extending past it
 * needs the per-block nonce evolution ({@link com.zw3rk.bean.ledger.conway.PraosNonces},
 * whose machinery exists) plus the per-epoch pool-distribution refresh — the next increment, to be
 * exercised against the live cardano-node oracle soak (lode/runbooks/m6-soak-crosscheck.md).
 * Pausing is deliberate: a stale-nonce "validation" past the boundary would log false divergences.
 *
 * <p>A header whose issuer is not in the snapshot pool distribution (e.g. a pool that registered
 * after the snapshot) is skipped — σ is unknown, so leadership cannot be checked. This is logged
 * once, not per header.
 */
public final class HeaderMonitor {

  private final byte[] epochNonce;
  private final long snapshotEpoch;
  private final EpochSchedule epochs;
  private final Map<String, PoolDistribution.PoolStake> stakeByPoolId;
  private final Ratio activeSlotCoeff;
  private final long slotsPerKesPeriod;
  private final int maxKesEvolutions;

  // One-shot log latches (avoid flooding once the follower leaves the snapshot epoch / meets an
  // unknown issuer); divergences themselves are logged every time (they should be zero on a healthy
  // chain, and each is worth seeing).
  private boolean loggedPaused;
  private boolean loggedUnknownIssuer;
  private long checked;
  private long divergences;

  /** Slots-per-KES-period and the genesis maxKESEvolutions Cardano networks enforce. */
  public static final long SLOTS_PER_KES_PERIOD = 129_600;

  public static final int MAX_KES_EVOLUTIONS = 62;

  /** The active-slot coefficient f for the public networks (0.05 = 1/20). */
  public static final Ratio MAINNET_ACTIVE_SLOT_COEFF = Ratio.of(1, 20);

  public HeaderMonitor(
      byte[] epochNonce,
      long snapshotEpoch,
      EpochSchedule epochs,
      PoolDistribution poolDistribution,
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions) {
    this.epochNonce = epochNonce.clone();
    this.snapshotEpoch = snapshotEpoch;
    this.epochs = epochs;
    this.activeSlotCoeff = activeSlotCoeff;
    this.slotsPerKesPeriod = slotsPerKesPeriod;
    this.maxKesEvolutions = maxKesEvolutions;
    this.stakeByPoolId = new HashMap<>();
    for (PoolDistribution.PoolStake p : poolDistribution.pools()) {
      stakeByPoolId.put(HexFormat.of().formatHex(p.poolId()), p);
    }
  }

  /**
   * Validate one followed header (the verbatim {@code [header_body, kes_signature]} CBOR) and log a
   * divergence if it fails. Never throws and never rejects — monitor mode. Returns {@code true}
   * when the header was validated (in-epoch, known issuer) and passed, {@code false} when it
   * failed, was skipped (out-of-epoch / unknown issuer), or could not be decoded — callers ignore
   * the result in monitor mode; it is returned for tests.
   */
  public boolean check(byte[] header) {
    long slot;
    byte[] issuerVkey;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(header));
      r.readArrayHeader(); // [header_body, kes_signature]
      byte[] headerBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      CborReader h = new CborReader(MemorySegment.ofArray(headerBody));
      h.readArrayHeader(); // 10-field header_body
      h.readUInt(); // 0 block_number
      slot = h.readUInt(); // 1 slot
      if (h.peekMajorType() == 7) {
        h.readNull(); // 2 prev_hash = null (genesis)
      } else {
        h.readByteString(); // 2 prev_hash
      }
      issuerVkey = h.readByteString().toArray(ValueLayout.JAVA_BYTE); // 3 issuer cold vkey
    } catch (RuntimeException malformed) {
      // The follower already validated the header's hash/structure before calling us; a decode
      // failure here is unexpected, but the monitor must never disrupt the follow loop.
      System.err.println("[hdrmon] could not decode header for monitoring: " + malformed);
      return false;
    }

    if (epochs.epochOf(slot) != snapshotEpoch) {
      if (!loggedPaused) {
        loggedPaused = true;
        System.out.printf(
            "[hdrmon] paused beyond the snapshot epoch %d (slot %d → epoch %d): nonce evolution is"
                + " the next increment; %d headers checked in-epoch, %d divergences%n",
            snapshotEpoch, slot, epochs.epochOf(slot), checked, divergences);
      }
      return false;
    }

    // poolId = Blake2b-224(issuer cold vkey); σ is its relative active stake from the snapshot.
    PoolDistribution.PoolStake stake =
        stakeByPoolId.get(HexFormat.of().formatHex(Blake2b.hash224(issuerVkey)));
    if (stake == null) {
      if (!loggedUnknownIssuer) {
        loggedUnknownIssuer = true;
        System.out.println(
            "[hdrmon] some header issuers are not in the snapshot pool distribution"
                + " (registered after the snapshot); their leadership is not monitored");
      }
      return false;
    }
    Ratio sigma = Ratio.of(stake.stakeNumerator(), stake.stakeDenominator());

    checked++;
    boolean ok =
        HeaderValidator.verify(
            header, epochNonce, sigma, activeSlotCoeff, slotsPerKesPeriod, maxKesEvolutions);
    if (!ok) {
      divergences++;
      System.err.printf(
          "[hdrmon] DIVERGENCE: header at slot %d (issuer pool %s, σ=%d/%d) failed Praos header"
              + " validation that the network accepted — investigate before enforce mode%n",
          slot,
          HexFormat.of().formatHex(stake.poolId()),
          stake.stakeNumerator(),
          stake.stakeDenominator());
    }
    return ok;
  }

  /** Headers validated in-epoch so far (for tests / soak reporting). */
  public long checkedCount() {
    return checked;
  }

  /** Header-validation divergences logged so far (should be zero on a healthy chain). */
  public long divergenceCount() {
    return divergences;
  }
}
