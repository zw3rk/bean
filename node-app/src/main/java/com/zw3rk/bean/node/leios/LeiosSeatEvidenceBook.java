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

import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * WS93 — the network evidence about this node's Leios committees: every certificate on the followed
 * chain that verified under this node's committee for its epoch (recorded by {@link
 * LeiosLedgerCertVerifier}), with the slot of the block that carries it.
 *
 * <p>Only a certificate in an <b>immutable</b> block counts ({@link #evidenceFor}'s {@code
 * immutableSlot}): honest nodes reject a block whose certificate fails under the network's
 * committee (upstream {@code verifyLeiosCert} on block application), so under the common-prefix
 * property a block k deep on this node's chain carries a network-valid certificate. A certificate
 * in a block the chain rolls back is forgotten ({@link #rollbackTo}). See {@link LeiosSeatEvidence}
 * for what the evidence proves.
 *
 * <p>Thread-safe: the follow thread records and rolls back, the producer reads.
 */
public final class LeiosSeatEvidenceBook {

  /** Epochs kept behind the newest recorded one (a CertRB may certify the previous epoch). */
  private static final long KEEP_EPOCHS = 2;

  private record Entry(
      long epoch, byte[] fingerprint, long certifyingSlot, List<Integer> signers) {}

  /** Keyed by announcing parent hash: a block re-delivered by the follow is one certificate. */
  private final Map<String, Entry> entries = new LinkedHashMap<>();

  private long newestEpoch = Long.MIN_VALUE;

  // PERF-ALLOC-S2-04: a 1-entry cache over the last evidenceFor answer. The producer polls
  // evidenceFor every forge tick while record/rollbackTo run only when the follow adopts or rolls
  // back, so the cache turns the per-tick O(entries) scan into an O(1) fingerprint comparison.
  // LeiosSeatEvidence is immutable, so handing out the cached instance is safe. The winning
  // committee's key list object is stable across ticks, so the identity check below rescues even
  // the fingerprint hash on the steady-state path.
  private boolean hasCache;
  private long cachedEpoch;
  private byte[] cachedFingerprint;
  private long cachedImmutableSlot;
  private List<byte[]> cachedCommitteeKeys;
  private LeiosSeatEvidence cachedEvidence;

  /** Whether two key lists hold the same key bytes in the same order. */
  private static boolean sameKeys(List<byte[]> a, List<byte[]> b) {
    if (a == b) {
      return true;
    }
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Record a certificate that verified under this node's committee for {@code epoch}.
   *
   * @param fingerprint {@link LeiosSeatEvidence#fingerprint} of that committee's seat keys
   * @param certifyingSlot the slot of the block that carries the certificate
   * @param parentHash the announcing parent's hash (the certificate's identity)
   * @param signers the certificate's signer seats
   */
  public synchronized void record(
      long epoch,
      byte[] fingerprint,
      long certifyingSlot,
      byte[] parentHash,
      List<Integer> signers) {
    entries.put(
        HexFormat.of().formatHex(parentHash),
        new Entry(epoch, fingerprint.clone(), certifyingSlot, List.copyOf(signers)));
    if (epoch > newestEpoch) {
      newestEpoch = epoch;
      entries.values().removeIf(e -> e.epoch() < newestEpoch - KEEP_EPOCHS);
    }
    if (hasCache
        && cachedEpoch == epoch
        && epoch >= newestEpoch - KEEP_EPOCHS
        && certifyingSlot <= cachedImmutableSlot
        && Arrays.equals(cachedFingerprint, fingerprint)) {
      // The new certificate joins the cached answer (same committee, immutable by the cached
      // bound, surviving the epoch prune above): extend it instead of rescanning. with() is a
      // set union, so re-recording is idempotent, exactly as a rescan would be.
      cachedEvidence = cachedEvidence.with(signers);
    } else {
      hasCache = false;
    }
  }

  /** The chain rolled back to {@code slot}: forget every certificate in a block after it. */
  public synchronized void rollbackTo(long slot) {
    entries.values().removeIf(e -> e.certifyingSlot() > slot);
    // Selective invalidation: every certificate the cached answer cites sits at or below the
    // cached immutable bound, so a rollback at or above it removes nothing cited.
    if (slot < cachedImmutableSlot) {
      hasCache = false;
    }
  }

  /**
   * The evidence about the committee for {@code epoch} whose seat keys are {@code committeeKeys}:
   * the certificates recorded against exactly that committee, in blocks at or below {@code
   * immutableSlot}.
   */
  public synchronized LeiosSeatEvidence evidenceFor(
      long epoch, List<byte[]> committeeKeys, long immutableSlot) {
    // Steady-state fast path: the producer passes the same key list object every tick, so the
    // identity match skips even the fingerprint hash.
    if (hasCache
        && cachedEpoch == epoch
        && cachedImmutableSlot == immutableSlot
        && committeeKeys == cachedCommitteeKeys) {
      return cachedEvidence;
    }
    // Same committee, new context (epoch/slot moved on, or a new list object): identical keys
    // hash identically, so skip the re-hash and rescan the certificates into a fresh evidence.
    byte[] fingerprint;
    if (hasCache && sameKeys(committeeKeys, cachedCommitteeKeys)) {
      fingerprint = cachedFingerprint;
    } else {
      fingerprint = LeiosSeatEvidence.fingerprint(committeeKeys);
    }
    if (hasCache
        && cachedEpoch == epoch
        && cachedImmutableSlot == immutableSlot
        && Arrays.equals(cachedFingerprint, fingerprint)) {
      // Same committee under a new list object: adopt it for the identity path above.
      cachedCommitteeKeys = committeeKeys;
      return cachedEvidence;
    }
    LeiosSeatEvidence evidence = LeiosSeatEvidence.none(committeeKeys, fingerprint);
    List<Entry> usable = new ArrayList<>();
    for (Entry e : entries.values()) {
      if (e.epoch() == epoch
          && e.certifyingSlot() <= immutableSlot
          && Arrays.equals(e.fingerprint(), fingerprint)) {
        usable.add(e);
      }
    }
    for (Entry e : usable) {
      evidence = evidence.with(e.signers());
    }
    hasCache = true;
    cachedEpoch = epoch;
    cachedFingerprint = fingerprint;
    cachedImmutableSlot = immutableSlot;
    cachedCommitteeKeys = committeeKeys;
    cachedEvidence = evidence;
    return evidence;
  }

  /** The number of certificates held (all epochs, immutable or not). */
  public synchronized int size() {
    return entries.size();
  }
}
