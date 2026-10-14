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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.GovState;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>L-GB</b> — when {@code LedgerHandleTxApplier.apply} refuses a transaction, it must advance
 * <b>neither</b> the UTxO handle nor the certificate/governance overlays it carries across an EB
 * closure. That is the class contract, stated in its own javadoc: "a rejection publishes no partial
 * overlay or handle".
 *
 * <p><b>The specific hole this pins.</b> There are two refusal sites in {@code apply}: {@code
 * validator.validate} and {@code DijkstraLedgerValidator.conwayLevels}, which runs {@code
 * requireNoUnadjudicatedSubLevelEffects} for a {@code prototype-2026w35} hierarchy (the process
 * default this test runs under). Since X42 {@code validate} makes the same refusal first, and since
 * T15 a {@code prototype-2026w36} sub level's certificates and governance are folded rather than
 * refused; before X42 a w35 hierarchy whose parent was entirely valid but whose SUB level carried
 * body key 4 (or 19/20) passed validation in full and was refused at the level projection.
 *
 * <p>Between those two points sat the overlay fold. {@code certState.applyCertificates} and {@code
 * govState.applyTx} ran on the parent's own certificates and proposals BEFORE {@code conwayLevels}
 * could refuse the hierarchy, so the refusal left the applier carrying the effects of a transaction
 * whose UTxO diff was never applied — a decide/apply split of exactly the kind {@code 91ade5874}
 * was written to remove, but on the overlay axis instead of the UTxO one. Every later entry in the
 * same closure would then be judged against a transaction that was refused.
 *
 * <p><b>Reachability, stated honestly.</b> No production caller reaches the leak today. {@code
 * LeiosEbValidatingGate} is the only site that builds a ledger-bearing applier, and its fold
 * returns on the first {@code ValidationException}, discarding the applier; the profile that does
 * continue the fold past a refusal builds the applier with null overlays, so the block is skipped.
 * This is therefore a latent contract violation, not a live fault — and it is pinned here so that
 * making that fold continue, or wiring overlays into the other profile, cannot silently arm it.
 */
final class Regression_lgb_refused_hierarchy_advances_no_overlay {

  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] INPUT_A = filled(32, 0xA1);
  private static final byte[] INPUT_B = filled(32, 0xB2);
  /**
   * Both certificates register the credential of the very key the fixture signs with: a Conway
   * {@code reg_cert} needs a vkey witness for its stake credential, and the point here is the
   * overlay, not the witnessing rule.
   */
  private static final byte[] STAKE_KEY = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final long EB_SLOT = 42;

  /** (−) The hierarchy is refused, and neither overlay moved when it was. */
  @Test
  void aSubLevelCertificateRefusalLeavesBothOverlaysUntouched(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      CertState seedCerts = CertState.EMPTY;
      GovState seedGov = GovState.seeded(Map.of(), Map.of());
      LedgerHandleTxApplier applier =
          new LedgerHandleTxApplier(
              EB_SLOT, new ProtocolParams(0, 0), -1, seedCerts, seedGov, false);

      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> applier.apply(LedgerHandle.base(store), hierarchyWithSubLevelCert()),
              "a sub level carrying certificates is refused by the level projection");
      assertTrue(
          refused.getMessage().contains("certificates/governance"),
          "the refusal must be the sub-level-effects guard, not some other rule: "
              + refused.getMessage());

      assertSame(
          seedCerts,
          applier.certStateForTest(),
          "the refused hierarchy's PARENT-level certificate must not have been folded into the"
              + " certificate overlay — a refusal publishes no partial overlay");
      assertSame(
          seedGov,
          applier.govStateForTest(),
          "nor may the governance overlay have advanced past a refused transaction");
    }
  }

  /**
   * (+) The control: the very same parent, with the offending sub level replaced by a plain one,
   * still applies AND still folds its parent-level certificate. Without this the test above would
   * pass just as well if {@code apply} had stopped folding certificates altogether.
   */
  @Test
  void anAcceptedHierarchyStillAdvancesTheCertificateOverlay(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      CertState seedCerts = CertState.EMPTY;
      LedgerHandleTxApplier applier =
          new LedgerHandleTxApplier(
              EB_SLOT, new ProtocolParams(0, 0), -1, seedCerts, GovState.seeded(Map.of(), Map.of()),
              false);

      applier.apply(LedgerHandle.base(store), hierarchyWithPlainSubLevel());

      assertTrue(
          !applier.certStateForTest().stakeDeposits().isEmpty(),
          "the accepted hierarchy's parent-level registration must reach the overlay, or the"
              + " refusal case above proves nothing");
    }
  }

  // ---- wire builders (DijkstraSubTxWire shapes, mirroring the L-GB hierarchy regression) -------

  /** Parent: valid, and carrying its own certificate. Sub level: carries body key 4 — refused. */
  private static byte[] hierarchyWithSubLevelCert() {
    return signed(parentBody(subBodyWithCert()));
  }

  /** The same parent over a sub level the projection accepts. */
  private static byte[] hierarchyWithPlainSubLevel() {
    return signed(parentBody(DijkstraSubTxWire.subTransactionBody(INPUT_A, 0, address(), 2_000_000)));
  }

  /**
   * {@code {0: inputs, 1: outputs, 2: fee, 4: certificates, 23: sub_transactions}} — the parent's
   * own registration is the thing that must NOT survive a refusal of the hierarchy.
   */
  private static byte[] parentBody(byte[] rawSubBody) {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_800_000)),
            2, new CborWriter().writeUInt(200_000).toByteArray(),
            4, DijkstraSubTxWire.stakeRegistrationCerts(STAKE_KEY, 0),
            23, DijkstraSubTxWire.subTransactionSet(List.of(subTx(rawSubBody)))));
  }

  private static byte[] subBodyWithCert() {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 2_000_000)),
            4, DijkstraSubTxWire.stakeRegistrationCerts(STAKE_KEY, 0)));
  }

  private static byte[] subTx(byte[] rawSubBody) {
    return DijkstraSubTxWire.tx3(rawSubBody, vkeyWitnessSet(Blake2b.hash256(rawSubBody)));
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
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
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
