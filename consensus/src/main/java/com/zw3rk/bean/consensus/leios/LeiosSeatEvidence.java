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
import java.io.ByteArrayOutputStream;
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
    int n = committeeKeys.size();
    Map<String, Integer> counts = new HashMap<>();
    for (byte[] k : committeeKeys) {
      counts.merge(Arrays.toString(k), 1, Integer::sum);
    }
    boolean[] unique = new boolean[n];
    for (int i = 0; i < n; i++) {
      unique[i] = counts.get(Arrays.toString(committeeKeys.get(i))) == 1;
    }
    return new LeiosSeatEvidence(
        fingerprint(committeeKeys), n, new int[n], new boolean[n], unique, 0);
  }

  /** The seat-ordered key fingerprint the evidence is about: Blake2b-256 over the keys in order. */
  public static byte[] fingerprint(List<byte[]> committeeKeys) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(Integer.toString(committeeKeys.size()).getBytes());
    for (byte[] k : committeeKeys) {
      out.write(k.length);
      out.writeBytes(k);
    }
    return Blake2b.hash256(out.toByteArray());
  }

  /** Whether this evidence is about exactly the committee whose seat keys are {@code keys}. */
  public boolean describes(List<byte[]> committeeKeys) {
    return committeeKeys.size() == size && Arrays.equals(fingerprint(committeeKeys), fingerprint);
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
    Set<Integer> in = new HashSet<>(signers);
    int[] next = new int[size];
    boolean[] cov = covered.clone();
    Map<Long, Integer> remap = new HashMap<>();
    for (int k = 0; k < size; k++) {
      boolean member = in.contains(k);
      long key = ((long) atom[k] << 1) | (member ? 1L : 0L);
      Integer id = remap.get(key);
      if (id == null) {
        id = remap.size();
        remap.put(key, id);
      }
      next[k] = id;
      cov[k] |= member;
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
    Set<Integer> in = new HashSet<>(bits);
    Map<Integer, Integer> atomSize = new HashMap<>();
    Map<Integer, Integer> atomIn = new HashMap<>();
    for (int k = 0; k < size; k++) {
      atomSize.merge(atom[k], 1, Integer::sum);
      if (in.contains(k)) {
        atomIn.merge(atom[k], 1, Integer::sum);
      }
    }
    Set<Integer> out = new HashSet<>();
    for (int k : in) {
      if (k >= 0
          && k < size
          && covered[k]
          && uniqueKey[k]
          && atomIn.get(atom[k]).intValue() == atomSize.get(atom[k]).intValue()) {
        out.add(k);
      }
    }
    return out;
  }
}
