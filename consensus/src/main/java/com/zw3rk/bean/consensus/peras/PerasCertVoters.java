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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The voters of a Peras certificate: upstream {@code PerasCertVoters} ({@code Peras/Cert/V1.hs}), a
 * non-empty map from seat index to eligibility proof. Its compact CBOR form is the 2-element array
 * {@code [bitmap, [vrfSig48...]]}: the {@link PerasBitmap} marks every voter seat, and the
 * trailing list carries the non-persistent VRF outputs in ascending-seat order — by construction
 * (persistent seats sort before non-persistent ones in the descending-stake committee) the
 * <b>last {@code len(vrfSigs)} set bits</b> are the non-persistent voters and every earlier set bit
 * is persistent. More proofs than voters, or an empty voters bitmap, is refused (upstream
 * {@code fromCompactRepr}).
 */
public final class PerasCertVoters {

  private final TreeMap<Integer, PerasVoteEligibilityProof> voters;

  /**
   * @param voters seat index ({@code Word16}) to eligibility proof; non-empty, and every
   *     persistent proof must precede every non-persistent proof in ascending seat order (the
   *     invariant the compact encoding relies on — a persistent seat after a non-persistent one
   *     could not round-trip, so it is refused rather than silently reassigned)
   */
  public PerasCertVoters(Map<Integer, PerasVoteEligibilityProof> voters) {
    Objects.requireNonNull(voters, "voters");
    if (voters.isEmpty()) {
      throw new IllegalArgumentException("Peras certificate voters must be non-empty");
    }
    TreeMap<Integer, PerasVoteEligibilityProof> sorted = new TreeMap<>();
    for (Map.Entry<Integer, PerasVoteEligibilityProof> entry : voters.entrySet()) {
      Integer seat = Objects.requireNonNull(entry.getKey(), "voter seat index");
      PerasVoteEligibilityProof proof =
          Objects.requireNonNull(entry.getValue(), "voter eligibility proof");
      if (seat < 0 || seat > 0xFFFF) {
        throw new IllegalArgumentException("Peras seat index out of Word16 range: " + seat);
      }
      sorted.put(seat, proof);
    }
    boolean seenNonPersistent = false;
    for (PerasVoteEligibilityProof proof : sorted.values()) {
      if (proof instanceof PerasVoteEligibilityProof.NonPersistent) {
        seenNonPersistent = true;
      } else if (seenNonPersistent) {
        throw new IllegalArgumentException(
            "Peras certificate voters: a persistent proof follows a non-persistent proof; the"
                + " compact encoding requires persistent seats first");
      }
    }
    this.voters = sorted;
  }

  /** The voters by ascending seat index (unmodifiable, order-preserving). */
  public NavigableMap<Integer, PerasVoteEligibilityProof> voters() {
    return Collections.unmodifiableNavigableMap(voters);
  }

  /** The voter seat indices in ascending order. */
  public List<Integer> seatIndices() {
    return List.copyOf(voters.keySet());
  }

  /** The number of voters. */
  public int size() {
    return voters.size();
  }

  /** The non-persistent VRF outputs in ascending-seat order (each exactly 48 bytes). */
  public List<byte[]> nonPersistentSigs() {
    List<byte[]> sigs = new ArrayList<>();
    for (PerasVoteEligibilityProof proof : voters.values()) {
      if (proof instanceof PerasVoteEligibilityProof.NonPersistent nonPersistent) {
        sigs.add(nonPersistent.vrfOutput());
      }
    }
    return sigs;
  }

  /** Whether {@code seat} voted, and if so its proof is in {@link #voters()}. */
  public boolean containsSeat(int seat) {
    return voters.containsKey(seat);
  }

  /** The compact bitmap: {@code maxIx} = the largest seat, one bit per voter seat. */
  public PerasBitmap bitmap() {
    return PerasBitmap.fromIndices(voters.lastKey(), voters.keySet());
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(2);
    bitmap().writeTo(w);
    // Cardano.Binary ToCBOR [a] always emits an indefinite-length array (0x9F ... 0xFF),
    // even for the empty list (0x9F 0xFF).
    List<byte[]> sigs = nonPersistentSigs();
    w.beginIndefiniteArray();
    for (byte[] sig : sigs) {
      w.writeBytes(sig);
    }
    w.writeBreak();
    return w;
  }

  public static PerasCertVoters readFrom(CborReader r) {
    PerasCbor.requireArray(r, 2, "PerasCertVoters");
    PerasBitmap bitmap = PerasBitmap.readFrom(r);
    List<Integer> seats = bitmap.toIndices();
    if (seats.isEmpty()) {
      throw new CborException("Invalid Peras certificate: empty voters bitmap");
    }
    // Canonical compact form (L-1): upstream toCompactRepr always sets maxIx to the highest
    // voter seat, so a wire maxIx above the highest set bit is zero-padded bloat (up to 8 KB)
    // that re-encodes non-identically. Reject it at decode rather than discarding wire maxIx.
    if (bitmap.maxIx() != seats.get(seats.size() - 1)) {
      throw new CborException(
          "Invalid Peras certificate: bitmap maxIx " + bitmap.maxIx()
              + " exceeds highest voter seat " + seats.get(seats.size() - 1)
              + " (non-canonical zero padding)");
    }
    long sigHeader = r.readArrayHeader();
    if (sigHeader >= 0) {
      throw new CborException(
          "PerasCertVoters: non-persistent sigs must be an indefinite-length array");
    }
    // FromCBOR [a] = decodeListLenIndef: read until break, bounding count by seats.size()
    // while reading so an attacker cannot OOM the list with a huge indefinite array.
    List<byte[]> sigs = new ArrayList<>();
    while (!r.tryReadBreak()) {
      if (sigs.size() >= seats.size()) {
        throw new CborException(
            "Invalid Peras certificate: more non-persistent voter eligibility proofs than"
                + " voters in the certificate ("
                + seats.size()
                + ")");
      }
      sigs.add(PerasCbor.readFixedBytes(r, PerasCbor.BLS_SIG_LEN, "Peras VRF output"));
    }
    int persistentCount = seats.size() - sigs.size();
    TreeMap<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    for (int i = 0; i < seats.size(); i++) {
      PerasVoteEligibilityProof proof =
          i < persistentCount
              ? PerasVoteEligibilityProof.persistent()
              : PerasVoteEligibilityProof.nonPersistent(sigs.get(i - persistentCount));
      voters.put(seats.get(i), proof);
    }
    return new PerasCertVoters(voters);
  }

  public byte[] encode() {
    return writeTo(new CborWriter(128)).toByteArray();
  }

  public static PerasCertVoters decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasCertVoters voters = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasCertVoters");
    return voters;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasCertVoters that && voters.equals(that.voters);
  }

  @Override
  public int hashCode() {
    return voters.hashCode();
  }

  @Override
  public String toString() {
    return "PerasCertVoters" + voters.keySet();
  }
}
