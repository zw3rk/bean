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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T15 at Gate B's applier: from {@code prototype-2026w36} on, {@code LedgerHandleTxApplier} folds
 * EVERY level's certificates and governance into the overlays it carries across an EB closure, sub
 * levels first, each proposal under its own level's id.
 *
 * <p>The rule, cardano-ledger {@code d93c6546} (the Leios testnet) and the pin {@code a8202cd7f3}:
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:401-467} (the parent's
 * ENTITIES and GOV start from the certificate state and proposals SUBLEDGERS leaves, and the LEDGER
 * result carries them), {@code Rules/SubLedger.hs:261-301} (each sub level's SUBCERTS and SUBGOV,
 * the latter under the sub body's own {@code txIdTxBody}). {@code cardano-ledger-conway-1.22.1.0}:
 * {@code Rules/Ledger.hs:421-424}, {@code Rules/SubLedger.hs:266-306}. The w35 ledger {@code
 * f3104f00} discards the sub levels' certificate state on a valid parent, so w35 keeps refusing.
 *
 * <p>bean refused such a hierarchy in {@code conwayLevels}, and folded only the PARENT's
 * certificates and governance into the overlays when it did not.
 */
final class Regression_t15_applier_folds_sub_level_certificates {

  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] INPUT_A = filled(32, 0xA1);
  private static final byte[] INPUT_B = filled(32, 0xB2);
  private static final byte[] STAKE_KEY = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final long EB_SLOT = 42;
  private static final long GOV_DEPOSIT = 100_000;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * (+) The sub level's registration and the proposal it tables reach the overlays the next closure
   * entry is judged against.
   */
  @Test
  void aW42SubLevelsCertificateAndProposalReachTheOverlays(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandleTxApplier applier = applier();
      byte[] subBody = subBodyWithCertAndProposal();

      applier.apply(LedgerHandle.base(store), hierarchy(subBody));

      assertTrue(
          applier.certStateForTest().isStakeRegistered(Credential.keyHash(STAKE_KEY)),
          "the sub level's registration must be in the certificate overlay");
      assertTrue(
          applier
              .govStateForTest()
              .proposal(new Governance.GovActionId(Blake2b.hash256(subBody), 0))
              .isPresent(),
          "the sub level's proposal must be tabled under the SUB body's id");
    }
  }

  /** (−) The w35 generation still refuses it, and neither overlay moves. */
  @Test
  void theW35GenerationStillRefusesAndMovesNoOverlay(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    try (LsmUtxoStore store = seededBase(dir)) {
      CertState seedCerts = CertState.EMPTY;
      GovState seedGov = GovState.seeded(Map.of(), Map.of());
      LedgerHandleTxApplier applier =
          new LedgerHandleTxApplier(
              EB_SLOT, new ProtocolParams(0, 0), -1, seedCerts, seedGov, false);

      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  applier.apply(LedgerHandle.base(store), hierarchy(subBodyWithCertAndProposal())));
      assertTrue(refused.getMessage().contains("certificates/governance"), refused.getMessage());
      assertSame(seedCerts, applier.certStateForTest());
      assertSame(seedGov, applier.govStateForTest());
    }
  }

  // ---- wire builders ----------------------------------------------------------------------------

  private static LedgerHandleTxApplier applier() {
    return new LedgerHandleTxApplier(
        EB_SLOT,
        new ProtocolParams(0, 0),
        -1,
        CertState.EMPTY,
        GovState.seeded(Map.of(), Map.of()),
        false);
  }

  /** Sub level: registers the signing key's account and tables an info action. */
  private static byte[] subBodyWithCertAndProposal() {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
            1,
                DijkstraSubTxWire.outputs(
                    DijkstraSubTxWire.txOut(address(), 2_000_000 - GOV_DEPOSIT)),
            4, DijkstraSubTxWire.stakeRegistrationCerts(STAKE_KEY, 0),
            20, infoProposals()));
  }

  /** Parent {@code {0, 1, 2, 23}} over {@code rawSubBody}. */
  private static byte[] hierarchy(byte[] rawSubBody) {
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_800_000)),
                2, new CborWriter().writeUInt(200_000).toByteArray(),
                23, DijkstraSubTxWire.subTransactionSet(List.of(signed(rawSubBody)))));
    // W42: the top-level closure entry is a 4-element block_transaction; below W42 the gate
    // reads a 3-element envelope. Sub-transactions in key 23 stay 3-element signed(sub).
    return LeiosPrototype.active().atLeast(LeiosPrototype.W42)
        ? TxEnvelope.blockInclusionOf(signed(parent))
        : signed(parent);
  }

  /** Key 20: one {@code info_action} returning its deposit to the signing key's account. */
  private static byte[] infoProposals() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(STAKE_KEY, 0, account, 1, 28);
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(GOV_DEPOSIT)
        .writeBytes(account)
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 0x07))
        .toByteArray();
  }

  private static byte[] signed(byte[] rawBody) {
    return DijkstraSubTxWire.tx3(rawBody, vkeyWitnessSet(Blake2b.hash256(rawBody)));
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(STAKE_KEY, 0, addr, 1, 28);
    return addr;
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(INPUT_A, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.put(INPUT_B, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.flush(5);
    return store;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
