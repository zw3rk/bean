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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Dijkstra {@code bls_key_registration_cert} (tag 19) validity rule — cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a> {@code
 * Dijkstra/Rules/Cert.hs}:
 *
 * <ol>
 *   <li>the pool must already be registered ({@code StakePoolNotRegisteredOnKeyPOOL});
 *   <li>the proof of possession must verify ({@code BlsKeyPossessionProofInvalidPOOL}).
 * </ol>
 *
 * <p>Both make the <b>transaction</b> invalid. That is a change from the w30 {@code pool_params}
 * slot, where a bad proof only produced a keyless committee seat — so bean cannot keep treating a
 * bad proof as a cosmetic problem: its transaction validity, and therefore every downstream state
 * hash, would diverge from the network's.
 *
 * <p>The proof check is supplied by an injected verifier because {@code ledger-dijkstra} must not
 * depend on {@code crypto-ffi-sodium} (the boundary {@code LedgerConwayDependencyBoundaryTest}
 * enforces). node-app wires {@code BlsVote::verifyPossessionProof}; the tests here use a stub, so
 * this file pins the <em>rule</em>, and {@code BlsPossessionProofDstFlipTest} pins the
 * <em>predicate</em>.
 *
 * <p><b>Red observable:</b> deleting the {@code requireLeiosKeyRegistrations} call from {@code
 * validate} makes both rejection tests pass a transaction the network refuses.
 */
final class DijkstraLeiosKeyRegistrationRuleTest {

  private static final byte[] SEED = filled(32, 0x42);

  /**
   * The registering pool's cold-key hash. It is the hash of the fixture's <em>own</em> signing key
   * so the certificate's cold-key witness requirement is satisfied by the single vkey witness —
   * otherwise UTXOW refuses the transaction before the certificate rule is ever reached, and these
   * tests would pass for the wrong reason.
   */
  private static final byte[] POOL_ID = Blake2b.hash224(Ed25519.derivePublicKey(filled(32, 0x42)));

  private static final byte[] BLS_PUBKEY = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] BAD_POP = filled(48, 0xDD);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A verifier that accepts exactly {@link #GOOD_POP} — the rule's predicate, stubbed. */
  private static DijkstraLedgerValidator.LeiosPossessionProofVerifier acceptOnlyGoodPop() {
    return (key, pop) -> Arrays.equals(key, BLS_PUBKEY) && Arrays.equals(pop, GOOD_POP);
  }

  /**
   * A Conway-shaped Dijkstra body {@code {0: inputs, 1: outputs, 2: fee, 4: [tag-19 cert]}}. The
   * certificate carries no deposit, so value conservation is unaffected by it.
   */
  private static byte[] bodyWithLeiosKeyCert(byte[] inputTxId, byte[] pop, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(19)
        .writeBytes(POOL_ID)
        .writeBytes(BLS_PUBKEY)
        .writeBytes(pop)
        .toByteArray();
  }

  /**
   * The transaction, its UTxO view, and a validator wired the way a real one is. The spent input is
   * locked by the witness key AND the pool cold key is the same key, so the certificate's own
   * witness requirement is satisfied by the single vkey witness.
   */
  private static final class Fixture {
    final byte[] tx;
    final DijkstraLedgerValidator validator;

    Fixture(byte[] pop, CertState certState) {
      byte[] vkey = Ed25519.derivePublicKey(SEED);
      Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
      byte[] inputTxId = filled(32, 0xAB);
      byte[] rawBody = bodyWithLeiosKeyCert(inputTxId, pop, 1_000_000, 170_000);
      byte[] bodyId = Blake2b.hash256(rawBody);
      byte[] wits =
          new CborWriter()
              .writeMapHeader(1)
              .writeUInt(0)
              .writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeBytes(vkey)
              .writeBytes(Ed25519.sign(SEED, bodyId))
              .toByteArray();
      this.tx =
          new CborWriter()
              .writeArrayHeader(3)
              .writeEncoded(rawBody)
              .writeEncoded(wits)
              .writeNull()
              .toByteArray();

      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      utxo.put(
          new Transaction.Input(inputTxId, 0), new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));
      this.validator = new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
      this.validator.setCertState(certState);
    }
  }

  private static CertState withPoolRegistered() {
    return CertState.EMPTY.registerPool(HexFormat.of().formatHex(POOL_ID), 500_000_000L);
  }

  /** (+) A registered pool with a verifying proof of possession is accepted. */
  @Test
  void aValidRegistrationIsAccepted() {
    Fixture f = new Fixture(GOOD_POP, withPoolRegistered());
    f.validator.setLeiosPossessionProofVerifier(acceptOnlyGoodPop());
    assertDoesNotThrow(() -> f.validator.validate(DijkstraTx.decodeTransaction(f.tx)));
  }

  /**
   * (-) A proof that does not verify makes the transaction invalid, not merely the seat keyless.
   */
  @Test
  void anInvalidPossessionProofRejectsTheTransaction() {
    Fixture f = new Fixture(BAD_POP, withPoolRegistered());
    f.validator.setLeiosPossessionProofVerifier(acceptOnlyGoodPop());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> f.validator.validate(DijkstraTx.decodeTransaction(f.tx)));
    assertTrue(e.getMessage().contains("BlsKeyPossessionProofInvalidPOOL"), e.getMessage());
  }

  /** (-) Registering a key for a pool that is not registered is refused. */
  @Test
  void anUnregisteredPoolIsRefused() {
    Fixture f = new Fixture(GOOD_POP, CertState.EMPTY);
    f.validator.setLeiosPossessionProofVerifier(acceptOnlyGoodPop());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> f.validator.validate(DijkstraTx.decodeTransaction(f.tx)));
    assertTrue(e.getMessage().contains("StakePoolNotRegisteredOnKeyPOOL"), e.getMessage());
  }

  /**
   * (+) With no verifier wired the proof check is <b>skipped</b>, not failed. Fail-open is the
   * deliberate choice: fail-closed would turn one unwired call site into a rejection of every valid
   * key registration on chain — the follow outage the whole tag-19 change exists to prevent. The
   * skip is logged; this pins that it does not throw.
   */
  @Test
  void aMissingVerifierSkipsTheProofCheckRatherThanFailingClosed() {
    Fixture f = new Fixture(BAD_POP, withPoolRegistered());
    assertDoesNotThrow(() -> f.validator.validate(DijkstraTx.decodeTransaction(f.tx)));
  }

  /** (+) With no certificate state wired the registration check is skipped, not failed. */
  @Test
  void aMissingCertStateSkipsTheRegistrationCheck() {
    Fixture f = new Fixture(GOOD_POP, null);
    f.validator.setLeiosPossessionProofVerifier(acceptOnlyGoodPop());
    assertDoesNotThrow(() -> f.validator.validate(DijkstraTx.decodeTransaction(f.tx)));
  }
}
