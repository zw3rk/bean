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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.EbFoldingBlockSink;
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
 * T15 at Gate B itself: the certificate-state snapshot {@link LeiosEbValidatingGate} takes for a
 * closure must name the credentials and pools of EVERY level of a Dijkstra hierarchy, not only the
 * parent's, because from {@code prototype-2026w36} on each sub level is judged against that
 * snapshot.
 *
 * <p>The rule: a sub level's proposals run SUBGOV, which is Conway's GOV ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubGov.hs:86} at the pin {@code a8202cd7f3};
 * {@code :93} at {@code cardano-ledger-conway-1.22.1.0}), in a {@code GovEnv} over {@code
 * certStateAfterSubEntities} ({@code Rules/SubLedger.hs:265-283}, the same at {@code d93c6546}):
 * the whole account state, so a return account registered before the transaction passes {@code
 * ProposalReturnAccountDoesNotExist} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:504-508} at the pin, {@code :515-519} at
 * the relays) whether or not the parent names it.
 *
 * <p>bean's snapshot ({@code CertStateSource.credentialsFor}) was built from the parent level's
 * projection alone, and a credential the snapshot was not asked for reads as unregistered, so such
 * a closure was refused and, in {@link LeiosEbValidatingGate.Mode#ENFORCE}, parked.
 */
final class Regression_t15_gate_snapshot_covers_sub_levels {

  private static final byte[] SEED = filled(32, 0x5A);
  private static final byte[] INPUT_A = filled(32, 0xA5);
  private static final byte[] INPUT_B = filled(32, 0xB5);
  private static final byte[] STAKE_KEY = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x1E);
  private static final long GOV_DEPOSIT = 100_000;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * (+) A w36 sub level tables an info action returning to an account the live state has
   * registered; the parent names no certificate and no proposal. The closure folds.
   */
  @Test
  void aSubLevelProposalReturningToARegisteredAccountFolds(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerStateTracker live = new LedgerStateTracker();
    live.ledgerState().seedRegisteredStake(List.of(Credential.keyHash(STAKE_KEY)));
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink.Verdict verdict =
          enforcingGate(store, live).validate(EB_SLOT, EB_HASH, List.of(hierarchy()));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          verdict.decision(),
          "the sub level's return account is registered in the live state: " + verdict.reason());
    }
  }

  /** (−) The same closure with the account unregistered stays parked. */
  @Test
  void theSameClosureWithTheAccountUnregisteredStaysParked(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerStateTracker live = new LedgerStateTracker();
    try (LsmUtxoStore store = seededBase(dir)) {
      EbFoldingBlockSink.Verdict verdict =
          enforcingGate(store, live).validate(EB_SLOT, EB_HASH, List.of(hierarchy()));

      assertEquals(EbFoldingBlockSink.Verdict.Decision.PARK, verdict.decision());
      assertTrue(
          verdict.reason().contains("ProposalReturnAccountDoesNotExist"),
          "the park names the return-account rule: " + verdict.reason());
    }
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /**
   * Gate B in its ledger-bearing ENFORCE profile, with the live tracker as its reward and
   * certificate source, exactly as {@code StatefulValidationWiring.buildEbValidatingGate} wires it.
   */
  private static LeiosEbValidatingGate enforcingGate(LsmUtxoStore store, LedgerStateTracker live) {
    LedgerHandle base = LedgerHandle.base(store);
    GovState gov = GovState.seeded(Map.of(), Map.of());
    return new LeiosEbValidatingGate(
        () -> base,
        LeiosEbValidatingGate.Mode.ENFORCE,
        () -> new ProtocolParams(0, 0),
        0,
        live,
        live::certStateForValidation,
        () -> gov);
  }

  /** Parent {@code {0, 1, 2, 23}}: no certificate, no proposal, one sub level. */
  private static byte[] hierarchy() {
    byte[] sub =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
                1,
                    DijkstraSubTxWire.outputs(
                        DijkstraSubTxWire.txOut(address(), 2_000_000 - GOV_DEPOSIT)),
                20, infoProposals()));
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_800_000)),
                2, new CborWriter().writeUInt(200_000).toByteArray(),
                23, DijkstraSubTxWire.subTransactionSet(List.of(signed(sub)))));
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
