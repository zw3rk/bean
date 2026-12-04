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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.BlsVote;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * One {@code PoolDistr} entry as {@code prototype-2026w32} reads it: a pool's <b>relative</b> stake
 * σ together with the BLS Leios key it registered on-chain, if any.
 *
 * <p>This is the exact input upstream's {@code getLeiosCommittee} folds over ({@code
 * ouroboros-consensus@6dc84b8fe}, {@code Shelley/Ledger/Ledger.hs:1010-1035}):
 *
 * <pre>{@code
 * [ (seatKey ips, ips.individualPoolStake) | ips <- Map.elems stakeDistribution ]
 *
 * seatKey ips = case ips.individualPoolStakeBls of
 *   SJust lk -> SJust (unLeiosPubKey lk.leiosPubKey, unLeiosPossessionProof lk.leiosPossessionProof)
 *   SNothing -> SNothing
 * }</pre>
 *
 * <p>Two things follow that this record has to preserve.
 *
 * <p><b>The weight is σ, raw.</b> {@code individualPoolStake} is the ledger's relative stake out of
 * {@code nesPd}, and upstream comments that it is "deliberately NOT normalised as we have fractions
 * of active stake already". So the weights are compared and summed as exact rationals, never as
 * lovelace totals and never renormalised.
 *
 * <p><b>{@code poolId} is ordering metadata, not an identity upstream uses.</b> Upstream feeds
 * {@code Map.elems}, i.e. pool-key-hash ascending, into a <em>stable</em> sort; the pool id is what
 * makes bean's list reproduce that tie order (see {@link LeiosSeatCommittee#select}). It is
 * deliberately not part of a seat: after selection, a seat is a weight and a key, and a vote names
 * a seat by index alone.
 *
 * <p><b>{@code stake} is quorum metadata, not a second σ.</b> Selection and truncation use σ and
 * only σ, exactly as above. {@code stake} is the pool's absolute active stake, carried alongside
 * purely so committee construction can weight {@link LeiosCommittee.Member} the way the downstream
 * tally already does (Σstake ≥ τ·total, which is the same predicate as Σσ ≥ τ since σ =
 * stake/total). It never participates in selection and never renormalises σ.
 *
 * @param poolId the pool's key hash — the {@code Map} key whose ascending order breaks weight ties
 * @param stake the pool's absolute active stake, for quorum weights only (never for selection)
 * @param sigmaNumerator numerator of σ (exact; {@code individualPoolStake})
 * @param sigmaDenominator denominator of σ (exact, positive)
 * @param blsPublicKey the registered {@code leios_pubkey} (96-byte compressed G2), or {@code null}
 *     when the pool registered no {@code leios_key} — a keyless seat
 * @param blsPossessionProof the registered {@code leios_possessionproof} (48-byte compressed G1),
 *     or {@code null} together with {@code blsPublicKey}
 */
public record LeiosBlsStake(
    byte[] poolId,
    long stake,
    long sigmaNumerator,
    long sigmaDenominator,
    byte[] blsPublicKey,
    byte[] blsPossessionProof) {

  public LeiosBlsStake {
    Objects.requireNonNull(poolId, "poolId");
    if (stake < 0) {
      throw new IllegalArgumentException("stake must be non-negative: " + stake);
    }
    if (sigmaNumerator < 0) {
      throw new IllegalArgumentException("σ numerator must be non-negative: " + sigmaNumerator);
    }
    if (sigmaDenominator <= 0) {
      throw new IllegalArgumentException("σ denominator must be positive: " + sigmaDenominator);
    }
    if ((blsPublicKey == null) != (blsPossessionProof == null)) {
      throw new IllegalArgumentException(
          "leios_key is a 2-field group: supply both leios_pubkey and leios_possessionproof, or"
              + " neither");
    }
    // Length is the ONLY structural check here. A wrong-but-well-formed proof must survive into
    // committee construction so it can be dropped to a keyless seat there, exactly as upstream's
    // mkLeiosCommittee does — rejecting it at the input would seat a different set than the
    // network. From W49 the wire shapes are uncompressed (cardano-ledger #6290): 192-byte G2 keys
    // and 96-byte G1 proofs. Vote verification still takes the compressed forms (the w49wire
    // work owns that bridge); this record only carries the registration's bytes into the seats.
    boolean w49 =
        com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49);
    int keySize = w49 ? BlsVote.PUBLIC_KEY_SIZE_W49 : BlsVote.PUBLIC_KEY_SIZE;
    int proofSize = w49 ? BlsVote.POSSESSION_PROOF_SIZE_W49 : BlsVote.POSSESSION_PROOF_SIZE;
    if (blsPublicKey != null && blsPublicKey.length != keySize) {
      throw new IllegalArgumentException(
          "leios_pubkey must be " + keySize + " bytes, got " + blsPublicKey.length);
    }
    if (blsPossessionProof != null && blsPossessionProof.length != proofSize) {
      throw new IllegalArgumentException(
          "leios_possessionproof must be "
              + proofSize
              + " bytes, got "
              + blsPossessionProof.length);
    }
    poolId = poolId.clone();
    blsPublicKey = blsPublicKey == null ? null : blsPublicKey.clone();
    blsPossessionProof = blsPossessionProof == null ? null : blsPossessionProof.clone();
  }

  /** A pool that registered no {@code leios_key} — it is seated, but keyless, and cannot vote. */
  public static LeiosBlsStake keyless(
      byte[] poolId, long stake, long sigmaNumerator, long sigmaDenominator) {
    return new LeiosBlsStake(poolId, stake, sigmaNumerator, sigmaDenominator, null, null);
  }

  /**
   * Build an entry by joining a pool's σ with the verbatim {@code leios_key} slot bean captured at
   * registration ({@code PoolParameters.rawLeiosKey()} — the CBOR {@code [bstr96, bstr48]}).
   *
   * <p>This is the bridge between the two halves of the w32 input. bean already decodes and
   * validates the on-chain {@code leios_key} into {@code pool_params}, and already computes σ per
   * pool, but the two live in different structures: upstream's breaking change was to carry the
   * keys <em>inside</em> {@code PoolDistr} ({@code individualPoolStakeBls}) so the committee can be
   * built from one traversal. bean joins them instead, and this is where the join lands.
   *
   * <p>An empty slot is upstream's {@code SNothing} — a keyless seat, not an error. Both the
   * definite and indefinite array forms are accepted, matching what bean's registration decoder
   * lets through.
   *
   * <p><b>Why the indefinite form stays accepted</b> (2026-08-17 review, A-LOW). cardano-ledger's
   * encoder emits a definite 2-element array, so it is tempting to demand exactly that here. The
   * indefinite form is nevertheless reachable on chain: upstream decodes records through {@code
   * decodeRecordNamed}, which reads {@code decodeListLenOrIndef} and accepts the indefinite
   * encoding as long as it is terminated by a break (cardano-ledger {@code
   * Cardano/Ledger/Binary/Decoding/Decoder.hs}), so a submitter may register one and the network
   * will take it. bean's own registration decoder ({@code
   * PoolParameters.requireWellFormedLeiosKey}) takes it too, and this method reads the <em>verbatim
   * bytes that decoder already stored</em> — so tightening only this side would let bean accept the
   * registration into its ledger and then throw here while building the committee, which is
   * strictly worse than accepting. If this is ever tightened it must be tightened at the ledger
   * decode boundary, in lockstep, and only after upstream is shown to reject the form.
   *
   * @param rawLeiosKey the captured slot, or empty for a pool that registered no key
   * @throws com.zw3rk.bean.cbor.CborException if the captured slot is not the armed generation's
   *     {@code leios_key}: {@code [bstr96, bstr48]} before W49, {@code [bstr192, bstr96]} on a W49
   *     boot (dijkstra.cddl {@code bls_key}, cardano-ledger #6290)
   */
  public static LeiosBlsStake fromRegistration(
      byte[] poolId,
      long stake,
      long sigmaNumerator,
      long sigmaDenominator,
      Optional<byte[]> rawLeiosKey) {
    Objects.requireNonNull(rawLeiosKey, "rawLeiosKey");
    if (rawLeiosKey.isEmpty()) {
      return keyless(poolId, stake, sigmaNumerator, sigmaDenominator);
    }
    CborReader r = new CborReader(MemorySegment.ofArray(rawLeiosKey.get()));
    long fields = r.readArrayHeader();
    if (fields != 2 && fields != -1) {
      throw new CborException("leios_key must contain exactly 2 items but array has " + fields);
    }
    byte[] pubKey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] proof = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (fields == -1 && !r.tryReadBreak()) {
      throw new CborException("indefinite leios_key must end after exactly 2 items");
    }
    // The armed generation's slot sizes: [bstr96, bstr48] before W49, [bstr192, bstr96] from W49
    // (dijkstra.cddl bls_key, cardano-ledger #6290). The W49 key is carried as registered — the
    // seat compresses it (LeiosSeatCommittee.seatForW49), and an undecodable key seats keyless
    // there, as upstream's mkLeiosCommittee does, instead of failing the whole committee here.
    boolean w49 =
        com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49);
    int wantKey = w49 ? BlsVote.PUBLIC_KEY_SIZE_W49 : BlsVote.PUBLIC_KEY_SIZE;
    int wantProof = w49 ? BlsVote.POSSESSION_PROOF_SIZE_W49 : BlsVote.POSSESSION_PROOF_SIZE;
    if (pubKey.length != wantKey) {
      throw new CborException(
          "leios_key verification key must be " + wantKey + " bytes but found " + pubKey.length);
    }
    if (proof.length != wantProof) {
      throw new CborException(
          "leios_key possession proof must be " + wantProof + " bytes but found " + proof.length);
    }
    return new LeiosBlsStake(poolId, stake, sigmaNumerator, sigmaDenominator, pubKey, proof);
  }

  /** Whether this pool registered a {@code leios_key} at all (its proof may still be invalid). */
  public boolean hasRegisteredKey() {
    return blsPublicKey != null;
  }

  /** σ as an exact rational, for the cumulative-coverage comparison. */
  BigInteger[] sigma() {
    return new BigInteger[] {
      BigInteger.valueOf(sigmaNumerator), BigInteger.valueOf(sigmaDenominator)
    };
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] poolId() {
    return poolId;
  }

  /** WARNING: returns the internal array by reference (or {@code null}); do not mutate. */
  @Override
  public byte[] blsPublicKey() {
    return blsPublicKey;
  }

  /** WARNING: returns the internal array by reference (or {@code null}); do not mutate. */
  @Override
  public byte[] blsPossessionProof() {
    return blsPossessionProof;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosBlsStake p
        && p.stake == stake
        && p.sigmaNumerator == sigmaNumerator
        && p.sigmaDenominator == sigmaDenominator
        && Arrays.equals(p.poolId, poolId)
        && Arrays.equals(p.blsPublicKey, blsPublicKey)
        && Arrays.equals(p.blsPossessionProof, blsPossessionProof);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(stake);
    h = 31 * h + Long.hashCode(sigmaNumerator);
    h = 31 * h + Long.hashCode(sigmaDenominator);
    h = 31 * h + Arrays.hashCode(poolId);
    h = 31 * h + Arrays.hashCode(blsPublicKey);
    return 31 * h + Arrays.hashCode(blsPossessionProof);
  }
}
