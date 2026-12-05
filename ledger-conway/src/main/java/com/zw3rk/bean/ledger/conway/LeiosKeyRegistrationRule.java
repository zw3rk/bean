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

import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * The {@code bls_key_registration_cert} (certificate tag 19) validity rule — cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a> {@code
 * Dijkstra/Rules/Cert.hs}, repeated in {@code Rules/SubCert.hs}:
 *
 * <ol>
 *   <li>the pool must already be registered, else {@code StakePoolNotRegisteredOnKeyPOOL};
 *   <li>the proof of possession must verify against the key, else {@code
 *       BlsKeyPossessionProofInvalidPOOL}.
 * </ol>
 *
 * <p>Both make the <em>transaction</em> invalid. This is the one implementation every path shares
 * (D-POP): Gate B's {@code DijkstraLedgerValidator}, and {@link LedgerValidator}'s mempool
 * admission and block apply. Before D-POP only Gate B verified the proof, so the mempool admitted,
 * diffused and packed a registration the network refuses, and the follow stored its key unverified.
 *
 * <p><b>The cryptographic half is injected.</b> {@code ledger-conway} must not depend on {@code
 * crypto-ffi-sodium} ({@code LedgerConwayDependencyBoundaryTest}), and the proof's
 * domain-separation tag is decided by the Leios wire generation, which {@code consensus} resolves.
 * So {@code node-app} installs the verifier once at boot ({@link #install}); a validator may also
 * be given its own. A process-wide default exists because {@link LedgerValidator} is constructed at
 * five production sites, and a rule that each site must remember to wire is the bypass class D-POP
 * is.
 *
 * <p><b>With no verifier, the proof check is skipped and logged</b> — fail-open, deliberately: a
 * fail-closed default would turn one unwired process into a rejection of every valid key
 * registration on chain, which stops the follow. Under-rejecting costs a validity divergence on a
 * transaction invalid for everyone else — bad, loud, and recoverable.
 */
public final class LeiosKeyRegistrationRule {

  private static final System.Logger LOG =
      System.getLogger(LeiosKeyRegistrationRule.class.getName());

  private static final HexFormat HEX = HexFormat.of();

  /** Verifies a Leios {@code bls_possession_proof} against its {@code bls_pubkey}. */
  @FunctionalInterface
  public interface PossessionProofVerifier {
    /** Whether {@code blsPop} is a valid proof of possession for {@code blsPubKey}. */
    boolean verifies(byte[] blsPubKey, byte[] blsPop);

    /**
     * Whether {@code blsPop} (96-byte uncompressed G1) is a valid proof of possession for {@code
     * blsPubKey} (192-byte uncompressed G2) on a W49 network (cardano-ledger <a
     * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>). The default
     * throws: verifiers written for the W42 shapes (lambdas, test fakes) cannot judge the W49
     * shapes, and callers treat that as "no W49 verifier" (fail-open, logged once) rather than
     * guessing.
     */
    default boolean verifiesW49(byte[] blsPubKey, byte[] blsPop) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot verify a W49 (uncompressed) proof of possession");
    }

    /**
     * The canonical 192-byte G2 encoding of {@code blsPubKey} (a W49 {@code bls_pubkey}): decode
     * (on-curve, non-infinity — the same unchecked gate the slot codec applies) then re-serialize,
     * exactly as upstream's {@code hashBlsKey} hashes the re-serialized key rather than the wire
     * bytes (cardano-base {@code blsSerializeUnchecked}, cardano-ledger <a
     * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a> {@code
     * Rules/Pool.hs:250-268}). The duplicate-key rule hashes this, never the wire bytes, so a
     * non-canonical-but-decodable encoding still maps to its point's hash. The default throws like
     * {@link #verifiesW49}: no canonicaliser, no duplicate-key judgement (fail-open, logged once).
     */
    default byte[] canonicalBlsPublicKeyW49(byte[] blsPubKey) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot canonicalise a W49 (uncompressed) BLS public key");
    }

    /**
     * The canonical 96-byte G1 encoding of {@code blsPop} (a W49 {@code bls_possession_proof}):
     * decode then re-serialize, exactly as upstream's {@code BlsKeyAlreadyRegistered} carries the
     * re-serialized proof rather than the wire bytes (cardano-ledger {@code State/StakePool.hs},
     * {@code bksKey} re-serialization). The default throws like {@link #verifiesW49}; callers that
     * only need the bytes for a diagnostic fall back to the wire form.
     */
    default byte[] canonicalBlsProofW49(byte[] blsPop) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot canonicalise a W49 (uncompressed) BLS proof");
    }
  }

  /** The process-wide verifier {@code node-app} installs at boot, or {@code null}. */
  private static final AtomicReference<PossessionProofVerifier> INSTALLED = new AtomicReference<>();

  /** One warning per process when a tag-19 certificate meets no verifier. */
  private static final AtomicBoolean WARNED_UNWIRED = new AtomicBoolean();

  private LeiosKeyRegistrationRule() {}

  /**
   * Install the process-wide verifier every {@link LedgerValidator} (and every {@code
   * DijkstraLedgerValidator} without its own) consults. {@code node-app} calls this once at boot.
   */
  public static void install(PossessionProofVerifier verifier) {
    INSTALLED.set(verifier);
  }

  /** The installed process-wide verifier, or {@code null} when none is installed. */
  public static PossessionProofVerifier installed() {
    return INSTALLED.get();
  }

  /** Drop the installed verifier. <b>Tests only.</b> */
  public static void resetForTesting() {
    INSTALLED.set(null);
  }

  /**
   * Enforce the rule over {@code tx}'s tag-19 certificates.
   *
   * @param poolRegistered whether a pool id (hex) is registered, or {@code null} to skip the
   *     registration half (no reliable certificate state on this path)
   * @param verifier the proof verifier, or {@code null} to skip the proof half (logged once)
   * @throws ValidationException on the first certificate that fails either half
   */
  public static void require(
      Transaction tx, Predicate<String> poolRegistered, PossessionProofVerifier verifier) {
    // CERTS folds certificates in order: a pool registered by an EARLIER certificate of this
    // transaction is registered by the time a later tag-19 certificate is judged.
    Set<String> registeredInTx = new HashSet<>();
    for (Cert cert : tx.certificates().certs()) {
      if (cert instanceof Cert.PoolRegister pool) {
        registeredInTx.add(HEX.formatHex(pool.poolId()));
        continue;
      }
      if (!(cert instanceof Cert.LeiosKeyRegister registration)) {
        continue;
      }
      String poolIdHex = HEX.formatHex(registration.poolId());
      if (poolRegistered != null
          && !registeredInTx.contains(poolIdHex)
          && !poolRegistered.test(poolIdHex)) {
        throw new ValidationException(
            "bls_key_registration_cert for pool "
                + poolIdHex
                + " whose stake pool is not registered (StakePoolNotRegisteredOnKeyPOOL)");
      }
      if (verifier == null) {
        if (WARNED_UNWIRED.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "a bls_key_registration_cert (tag 19) was admitted WITHOUT verifying its proof of"
                  + " possession: no verifier is wired. bean may therefore accept a transaction"
                  + " the network rejects (BlsKeyPossessionProofInvalidPOOL). node-app installs"
                  + " one at boot via LeiosKeyRegistrationRule.install");
        }
        continue;
      }
      if (!verifier.verifies(registration.blsPubKey(), registration.blsPop())) {
        throw new ValidationException(
            "bls_key_registration_cert for pool "
                + poolIdHex
                + " carries a proof of possession that does not verify against its bls_pubkey"
                + " (BlsKeyPossessionProofInvalidPOOL)");
      }
    }
  }
}
