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
 * distributed under the Apache License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W49 (cardano-ledger {@code cf400247}, {@code Dijkstra/Rules/Pool.hs:250-268}): the Dijkstra
 * admission seam judges the tag-8 duplicate-key rule against the live tip source, exactly like the
 * Conway admission path. A guarded registration copying another pool's {@code [key, proof]}
 * verifies the proof (the proof signs only the key) and must still be refused as a duplicate;
 * without the seam wiring such a transaction would be admitted and forged.
 */
final class Regression_w49_dijkstra_admission_refuses_a_duplicate_bls_key {

  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0);

  private static final byte[] COLD_A = filled(32, 0x11);
  private static final byte[] COLD_B = filled(32, 0x22);
  private static final byte[] POOL_A =
      com.zw3rk.bean.crypto.Blake2b.hash224(Ed25519.derivePublicKey(COLD_A));
  private static final byte[] POOL_B =
      com.zw3rk.bean.crypto.Blake2b.hash224(Ed25519.derivePublicKey(COLD_B));
  private static final byte[] VRF = filled(32, 0x44);
  private static final byte[] KEY_X = filled(192, 0xBB);
  private static final byte[] KEY_Y = filled(192, 0xBC);
  private static final byte[] POP = filled(96, 0xCC);
  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] INPUT = filled(32, 0x01);
  private static final long OUTPUT_COIN = 1_000_000L;

  private static final LedgerValidator.EnactedGovView GENESIS_ROOTS =
      new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, null);

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
    LeiosKeyRegistrationRule.install(identityVerifier());
  }

  @AfterEach
  void reset() {
    LeiosKeyRegistrationRule.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  /** (−) The seam refuses a registration reusing the tip's key for another pool. */
  @Test
  void duplicateAtTheTipIsRefused() {
    TxAdmissionSeam.Phase1Outcome outcome = judge(tipOwnerOf(KEY_X, HEX.formatHex(POOL_A)), true);
    assertFalse(outcome.valid(), "a duplicate BLS key must not be admitted: " + outcome.reason());
    assertTrue(outcome.reason().contains("BlsKeyAlreadyRegistered"), outcome.reason());
  }

  /** (+) With a clean tip the same-shaped transaction is admitted (the positive control). */
  @Test
  void cleanTipIsAdmitted() {
    TxAdmissionSeam.Phase1Outcome outcome = judge(Map.of(), false);
    assertTrue(outcome.valid(), "a fresh key must be admitted: " + outcome.reason());
  }

  /**
   * (−) A key held only at the tip is refused even though the transaction itself registers it
   * exactly once. Unlike {@link #duplicateAtTheTipIsRefused}, no in-transaction duplicate exists,
   * so the refusal must come from the live tip source reaching the seam.
   */
  @Test
  void duplicateHeldOnlyAtTheTipIsRefused() {
    DijkstraTxAdmission seam = DijkstraTxAdmission.of(LeiosPrototype.W49);
    Mempool.Tx tx = seam.decode(standaloneSingle(), 12).orElseThrow();
    LedgerValidator.PoolBlsKeyHashSource source =
        (hashHex, exclude) ->
            Optional.ofNullable(tipOwnerOf(KEY_X, HEX.formatHex(POOL_A)).get(hashHex))
                .filter(owner -> !owner.equals(exclude));
    TxAdmissionSeam.Phase1Outcome outcome =
        seam.validatePhase1(
            tx,
            working(),
            PP,
            0,
            150,
            null,
            null,
            null,
            false,
            GovState.EMPTY,
            true,
            null,
            source,
            true,
            context());
    assertFalse(outcome.valid(), "a tip-held BLS key must not be admitted: " + outcome.reason());
    assertTrue(outcome.reason().contains("BlsKeyAlreadyRegistered"), outcome.reason());
  }

  /** (+) With no source wired the rule is inert (fail-open, logged once). */
  @Test
  void noSourceIsInert() {
    DijkstraTxAdmission seam = DijkstraTxAdmission.of(LeiosPrototype.W49);
    Mempool.Tx tx = seam.decode(standalone(false), 12).orElseThrow();
    TxAdmissionSeam.Phase1Outcome outcome =
        seam.validatePhase1(
            tx,
            working(),
            PP,
            0,
            150,
            null,
            null,
            null,
            false,
            GovState.EMPTY,
            true,
            null,
            null,
            true,
            context());
    assertTrue(outcome.valid(), "no BLS source means no judgement: " + outcome.reason());
  }

  // ---- fixtures
  // ----------------------------------------------------------------------------------

  private static TxAdmissionSeam.Phase1Outcome judge(
      Map<String, String> tipOwners, boolean duplicate) {
    DijkstraTxAdmission seam = DijkstraTxAdmission.of(LeiosPrototype.W49);
    Mempool.Tx tx = seam.decode(standalone(duplicate), 12).orElseThrow();
    LedgerValidator.PoolBlsKeyHashSource source =
        (hashHex, exclude) ->
            Optional.ofNullable(tipOwners.get(hashHex)).filter(owner -> !owner.equals(exclude));
    return seam.validatePhase1(
        tx,
        working(),
        PP,
        0,
        150,
        null,
        null,
        null,
        false,
        GovState.EMPTY,
        true,
        null,
        source,
        true,
        context());
  }

  private static Map<String, String> tipOwnerOf(byte[] key, String ownerHex) {
    return Map.of(HexFormat.of().formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(key)), ownerHex);
  }

  private static LeiosKeyRegistrationRule.PossessionProofVerifier identityVerifier() {
    return new LeiosKeyRegistrationRule.PossessionProofVerifier() {
      @Override
      public boolean verifies(byte[] blsPubKey, byte[] blsPop) {
        return true;
      }

      @Override
      public boolean verifiesW49(byte[] blsPubKey, byte[] blsPop) {
        return true;
      }

      @Override
      public byte[] canonicalBlsPublicKeyW49(byte[] blsPubKey) {
        return blsPubKey.clone();
      }

      @Override
      public byte[] canonicalBlsProofW49(byte[] blsPop) {
        return blsPop.clone();
      }
    };
  }

  private static Map<Transaction.Input, UtxoEntry> working() {
    Map<Transaction.Input, UtxoEntry> working = new java.util.HashMap<>();
    working.put(
        new Transaction.Input(INPUT, 0),
        new UtxoEntry(OUTPUT_COIN + 2 * POOL_DEPOSIT + 1_000, payCred(), MultiAsset.EMPTY));
    return working;
  }

  private static TxAdmissionSeam.Phase1Context context() {
    return new TxAdmissionSeam.Phase1Context(
        s -> s / 100, null, null, null, null, null, true, false, GENESIS_ROOTS, -1);
  }

  /**
   * A Dijkstra standalone whose Conway body registers pools A and B with the same BLS key. The
   * direct-deposits map (key 25) routes the transaction to the Dijkstra seam — the same seam a
   * guarded copy of the key would take — without demanding a script witness.
   */
  private static byte[] standalone(boolean duplicate) {
    byte[] rawBody =
        body(registration(POOL_A, KEY_X), registration(POOL_B, duplicate ? KEY_X : KEY_Y));
    return tx3(rawBody, witnesses(rawBody));
  }

  /** A standalone registering only pool B with KEY_X: the transaction itself is clean. */
  private static byte[] standaloneSingle() {
    byte[] rawBody = body(registration(POOL_B, KEY_X));
    return tx3(rawBody, witnessesFor(rawBody, COLD_B));
  }

  private static byte[] body(byte[]... certs) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(INPUT)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address())
            .writeUInt(1)
            .writeUInt(OUTPUT_COIN)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(certs.length);
    for (byte[] cert : certs) {
      writer.writeEncoded(cert);
    }
    return writer
        .writeUInt(25)
        .writeMapHeader(1)
        .writeBytes(depositAccount())
        .writeUInt(1_000)
        .toByteArray();
  }

  /** Vkey witnesses for the input key and both pools' cold keys (pool regs must be signed). */
  private static byte[] witnesses(byte[] rawBody) {
    return witnessesFor(rawBody, COLD_A, COLD_B);
  }

  /** Vkey witnesses for the input key and the given pools' cold keys. */
  private static byte[] witnessesFor(byte[] rawBody, byte[]... colds) {
    byte[] id = bodyId(rawBody);
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1 + colds.length)
            .writeArrayHeader(2)
            .writeBytes(vkey())
            .writeBytes(Ed25519.sign(DijkstraTestWire.SEED, id));
    for (byte[] cold : colds) {
      writer
          .writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(cold))
          .writeBytes(Ed25519.sign(cold, id));
    }
    return writer.toByteArray();
  }

  private static byte[] registration(byte[] pool, byte[] key) {
    byte[] slot =
        new CborWriter().writeArrayHeader(2).writeBytes(key).writeBytes(POP).toByteArray();
    byte[] rewardAccount = filled(29, 0x11);
    rewardAccount[0] = (byte) 0xE0;
    return new CborWriter()
        .writeArrayHeader(11)
        .writeUInt(3)
        .writeBytes(pool)
        .writeBytes(VRF)
        .writeEncoded(slot)
        .writeUInt(0)
        .writeUInt(0)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(rewardAccount)
        .writeTag(258)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] address() {
    byte[] a = filled(29, 0x11);
    a[0] = (byte) 0x60;
    return a;
  }

  private static byte[] depositAccount() {
    byte[] a = filled(29, 0x33);
    a[0] = (byte) 0xE0;
    return a;
  }
}
