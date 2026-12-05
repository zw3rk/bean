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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Objects;

/**
 * The Dijkstra {@code bls_key_registration_cert} — certificate tag <b>19</b>, the way a pool puts
 * its Leios voting key on chain after cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a>:
 *
 * <pre>{@code
 * bls_key_registration_cert = (19, pool_keyhash, bls_pubkey, bls_possession_proof)
 * bls_pubkey                = bytes .size 96   (W42; 192 uncompressed from W49, #6290)
 * bls_possession_proof      = bytes .size 48   (W42; 96 uncompressed from W49, #6290)
 * }</pre>
 *
 * <p>This replaces {@link PoolRegistrationCert#withLeiosKey}: the key is no longer squeezed into
 * {@code pool_params}, and re-registering the key no longer means re-registering the pool. The
 * certificate carries no deposit; the pool must already be registered; and the pool <b>cold key</b>
 * is its only witness — a script credential cannot authorise one.
 *
 * <p><b>The proof is not verified here, and length is not enough.</b> This class applies the same
 * structural gate as {@link PoolParameters#encodeLeiosKey} — 28/96/48 bytes on W42 (28/192/96 on
 * W49), and an explicit refusal of the 96-byte CIP-0164 {@code mu1 ‖ mu2} form — but it cannot
 * check that the proof bytes are a proof at all: {@code BlsVote} lives in {@code crypto-ffi-sodium}
 * and {@code ledger-conway} deliberately does not depend on it. Under #6048 an unverifiable proof
 * is worse than before: it no longer produces a keyless seat, it makes the whole
 * <em>transaction</em> invalid ({@code BlsKeyPossessionProofInvalidPOOL}). Assemble a real
 * registration through {@code LeiosOperatorBlsKey.verifiedRegistrationCert} (node-app), which
 * applies this gate and then verifies the proof cryptographically.
 *
 * <p><b>#6048 is still an open pull request.</b> The wire shape above is what bean emits; re-verify
 * it against the merged CDDL at the release pin before any registration goes out.
 *
 * <p><b>W42 only.</b> The {@code leios-main} line (rc-2026w49, {@link LeiosPrototype#W49}) has no
 * tag-19 certificate: upstream registers the BLS key inside {@code pool_params} (a {@code
 * pool_registration_cert} carrying {@code bls_key = [bstr192, bstr96]}, cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>, {@code
 * dijkstra.cddl:488}), and checks the proof of possession in the POOL rule (cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6226">#6226</a>). Constructing this
 * certificate while W49 is armed throws: use a pool re-registration instead.
 */
public record LeiosKeyRegistrationCert(byte[] poolId, byte[] blsPubKey, byte[] blsPop) {

  /** The on-chain certificate tag. */
  public static final int CERT_TAG = 19;

  /** {@code pool_keyhash} — the operator (cold) key's Blake2b-224 hash. */
  public static final int POOL_KEYHASH_SIZE = 28;

  public LeiosKeyRegistrationCert {
    Objects.requireNonNull(poolId, "poolId");
    Objects.requireNonNull(blsPubKey, "blsPubKey");
    Objects.requireNonNull(blsPop, "blsPop");
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
      throw new IllegalArgumentException(
          "bls_key_registration_cert (tag 19) does not exist on W49 networks: register the BLS"
              + " key in pool_params (pool_registration_cert with bls_key [bstr192, bstr96])");
    }
    if (poolId.length != POOL_KEYHASH_SIZE) {
      throw new IllegalArgumentException(
          "pool_keyhash must be " + POOL_KEYHASH_SIZE + " bytes but found " + poolId.length);
    }
    int pubkeySize = PoolParameters.leiosPubkeySize();
    int proofSize = PoolParameters.leiosPossessionProofSize();
    if (blsPubKey.length != pubkeySize) {
      throw new IllegalArgumentException(
          "bls_pubkey must be " + pubkeySize + " bytes but found " + blsPubKey.length);
    }
    if (proofSize == PoolParameters.LEIOS_POSSESSION_PROOF_SIZE
        && blsPop.length == 2 * PoolParameters.LEIOS_POSSESSION_PROOF_SIZE) {
      throw new IllegalArgumentException(
          "bls_possession_proof must be the "
              + PoolParameters.LEIOS_POSSESSION_PROOF_SIZE
              + "-byte cardano-base createPossessionProofDSIGN proof (BlsVote.possessionProof), not"
              + " the 96-byte CIP-0164 mu1||mu2 proof (BlsVote.makeLeiosPop): the ledger rejects"
              + " the whole transaction for an invalid proof");
    }
    if (blsPop.length != proofSize) {
      throw new IllegalArgumentException(
          "bls_possession_proof must be " + proofSize + " bytes but found " + blsPop.length);
    }
    poolId = poolId.clone();
    blsPubKey = blsPubKey.clone();
    blsPop = blsPop.clone();
  }

  /** The registering pool's 28-byte cold-key hash. <b>Returns a copy.</b> */
  @Override
  public byte[] poolId() {
    return poolId.clone();
  }

  /** The 96-byte compressed G2 Leios verification key. <b>Returns a copy.</b> */
  @Override
  public byte[] blsPubKey() {
    return blsPubKey.clone();
  }

  /** The 48-byte compressed G1 proof of possession. <b>Returns a copy.</b> */
  @Override
  public byte[] blsPop() {
    return blsPop.clone();
  }

  /** The certificate's CBOR, ready to drop into a transaction body's {@code certificates} array. */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    writeTo(w);
    return w.toByteArray();
  }

  /** Append this certificate to {@code w} (for a caller assembling the whole array in one pass). */
  public void writeTo(CborWriter w) {
    w.writeArrayHeader(4)
        .writeUInt(CERT_TAG)
        .writeBytes(poolId)
        .writeBytes(blsPubKey)
        .writeBytes(blsPop);
  }

  /**
   * The single key hash that must vkey-witness the transaction carrying this certificate — the
   * pool's cold key. Upstream's {@code getVKeyWitnessDijkstraTxCert} yields {@code Just (asWitness
   * poolId)} and {@code getScriptWitnessDijkstraTxCert} yields {@code Nothing}, so there is no
   * script alternative. <b>Returns a copy.</b>
   */
  public byte[] requiredWitness() {
    return poolId.clone();
  }
}
