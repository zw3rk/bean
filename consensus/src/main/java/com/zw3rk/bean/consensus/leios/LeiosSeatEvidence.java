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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the network has proven about this node's Leios committee: the signer sets of network-adopted
 * certificates that verified under it (WS93, the own-bit design).
 *
 * <p><b>Why.</b> A node cannot learn the network's seat order; it only holds its own. A certificate
 * it assembles is network-valid only if, at every bit, the network seats the pool whose vote the
 * aggregate holds. Under the fail-closed vote rule (L-VOTEID) every peer bit holds a signature that
 * verified under THIS committee's key at that seat, and this node's own bit holds its own signature
 * at its local seat. So the certificate is network-valid iff the network's committee holds the same
 * keys as this one on the bits — which this node cannot see directly.
 *
 * <p><b>The evidence.</b> A certificate the network adopted verified under the network's committee
 * (upstream {@code verifyLeiosCert}). If it also verifies under this committee, the network's keys
 * and this committee's keys at its signer seats have the same sum, hence — for distinct,
 * independent, proof-of-possession-checked keys — the same SET. Over many such certificates, a seat
 * can only hold, in the network's committee, a key this committee holds at a seat with exactly the
 * same signing pattern: the seats split into <em>atoms</em> (equal membership in every evidence
 * signer set), and on each atom covered by some certificate the two committees hold the same set of
 * keys. A seat no evidence certificate names is uncovered and proves nothing.
 *
 * <p><b>The rule.</b> A bit is {@linkplain #provable provable} iff its seat is covered, its key is
 * unique in this committee, and the bits contain its whole atom. If every bit of a certificate is
 * provable, the key sum at the bits is the same in both committees, so the aggregate verifies under
 * the network's committee. The bitfield length agrees because an evidence certificate passed both
 * length checks, and every provable seat is a seat the network names, so it is in range. Quorum is
 * the remaining condition; it holds under the network's stake when this node's per-pool stake
 * equals the network's (the property the oracle comparison of WS92 and the replay of WS93 measure).
 *
 * <p>Immutable: {@link #with} returns a refined copy.
 */
public final class LeiosSeatEvidence {

  private final byte[] fingerprint;
  private final int size;
  private final int[] atom;
  private final boolean[] covered;
  private final boolean[] uniqueKey;
  private final int certificates;

  private LeiosSeatEvidence(
      byte[] fingerprint,
      int size,
      int[] atom,
      boolean[] covered,
      boolean[] uniqueKey,
      int certificates) {
    this.fingerprint = fingerprint;
    this.size = size;
    this.atom = atom;
    this.covered = covered;
    this.uniqueKey = uniqueKey;
    this.certificates = certificates;
  }

  /** No evidence yet about the committee whose seat keys are {@code committeeKeys}. */
  public static LeiosSeatEvidence none(List<byte[]> committeeKeys) {
    return none(committeeKeys, fingerprint(committeeKeys));
  }

  /**
   * No evidence yet about the committee with the precomputed {@code precomputedFingerprint} (see
   * {@link #fingerprint(List)}): skips the re-hash when the caller already holds it for its cache
   * check.
   */
  public static LeiosSeatEvidence none(List<byte[]> committeeKeys, byte[] precomputedFingerprint) {
    int n = committeeKeys.size();
    Map<BytesKey, Integer> counts = HashMap.newHashMap(n);
    // One BytesKey per seat, reused by both loops instead of wrapping twice.
    BytesKey[] keys = new BytesKey[n];
    for (int i = 0; i < n; i++) {
      keys[i] = BytesKey.of(committeeKeys.get(i));
      counts.merge(keys[i], 1, Integer::sum);
    }
    boolean[] unique = new boolean[n];
    for (int i = 0; i < n; i++) {
      unique[i] = counts.get(keys[i]) == 1;
    }
    return new LeiosSeatEvidence(
        precomputedFingerprint.clone(), n, new int[n], new boolean[n], unique, 0);
  }

  /** The seat-ordered key fingerprint the evidence is about: Blake2b-256 over the keys in order. */
  public static byte[] fingerprint(List<byte[]> committeeKeys) {
    byte[] sizePrefix = Integer.toString(committeeKeys.size()).getBytes();
    int total = sizePrefix.length + committeeKeys.size();
    for (byte[] k : committeeKeys) {
      total += k.length;
    }
    byte[] buf = new byte[total];
    int pos = 0;
    System.arraycopy(sizePrefix, 0, buf, pos, sizePrefix.length);
    pos += sizePrefix.length;
    for (byte[] k : committeeKeys) {
      buf[pos++] = (byte) k.length;
      System.arraycopy(k, 0, buf, pos, k.length);
      pos += k.length;
    }
    return Blake2b.hash256(buf);
  }

  /** Whether this evidence is about exactly the committee whose seat keys are {@code keys}. */
  public boolean describes(List<byte[]> committeeKeys) {
    return describes(committeeKeys, fingerprint(committeeKeys));
  }

  /**
   * As {@link #describes(List)}, taking the caller's fingerprint of {@code keys} so a caller that
   * already holds it (its own cache check) skips the re-hash.
   */
  public boolean describes(List<byte[]> committeeKeys, byte[] keysFingerprint) {
    return committeeKeys.size() == size && Arrays.equals(keysFingerprint, fingerprint);
  }

  /** The fingerprint of the committee this evidence is about. */
  public byte[] fingerprint() {
    return fingerprint.clone();
  }

  /**
   * This evidence refined by one more network-adopted certificate that verified under the committee
   * — its signer seats. Seats outside the committee are ignored.
   */
  public LeiosSeatEvidence with(Collection<Integer> signers) {
    boolean[] member = new boolean[size];
    for (int s : signers) {
      if (s >= 0 && s < size) {
        member[s] = true;
      }
    }
    int[] next = new int[size];
    boolean[] cov = covered.clone();
    int[] remap = new int[size * 2];
    Arrays.fill(remap, -1);
    int ids = 0;
    for (int k = 0; k < size; k++) {
      int key = atom[k] * 2 + (member[k] ? 1 : 0);
      int id = remap[key];
      if (id < 0) {
        id = ids++;
        remap[key] = id;
      }
      next[k] = id;
      cov[k] |= member[k];
    }
    return new LeiosSeatEvidence(fingerprint, size, next, cov, uniqueKey, certificates + 1);
  }

  /** The number of evidence certificates. */
  public int certificateCount() {
    return certificates;
  }

  /**
   * The bits of {@code bits} that are provable: in range, covered, keyed uniquely, and whose whole
   * atom is in {@code bits}.
   */
  public Set<Integer> provable(Collection<Integer> bits) {
    boolean[] in = new boolean[size];
    for (int b : bits) {
      if (b >= 0 && b < size) {
        in[b] = true;
      }
    }
    int[] atomSize = new int[size];
    int[] atomIn = new int[size];
    for (int k = 0; k < size; k++) {
      atomSize[atom[k]]++;
      if (in[k]) {
        atomIn[atom[k]]++;
      }
    }
    Set<Integer> out = new HashSet<>();
    for (int k = 0; k < size; k++) {
      if (in[k] && covered[k] && uniqueKey[k] && atomIn[atom[k]] == atomSize[atom[k]]) {
        out.add(k);
      }
    }
    return out;
  }
}
