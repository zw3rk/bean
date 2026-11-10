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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ZD9: the anchored branch judge collected the state a branch reads only from decoded transactions,
 * so a raw-parts Dijkstra hierarchy (valid, undecoded, yet judged and folded) gave no credentials
 * or pools to the anchor lookups, and the candidate account view claimed coverage for every
 * credential it was asked about. A valid branch whose next transaction used what a hierarchy
 * registered was then judged against "not registered". The collectors now read the hierarchy's
 * levels, and the candidate view claims coverage only for what was resolved.
 */
final class Regression_zd9_anchored_collectors_read_hierarchy_levels {

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5A);
  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA8);
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB8);

  @BeforeEach
  void arm() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  private static byte[] stakeKeyHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /** A hierarchy whose SUB level registers {@link #stakeKeyHash()}. */
  private static ConwayBlockBody hierarchyRegisteringAStakeKey() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(stakeKeyHash(), 0, address, 1, 28);
    byte[] sub =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address, 1_000_000L)),
                4, DijkstraSubTxWire.stakeRegistrationCerts(stakeKeyHash(), 1_000_000L)));
    byte[] parent =
        DijkstraSubTxWire.bodyWithSubTransactions(
            INPUT_B,
            0,
            address,
            1_800_000L,
            200_000L,
            List.of(DijkstraSubTxWire.tx3(sub, DijkstraSubTxWire.emptyWitnessSet())));
    byte[] tx = DijkstraSubTxWire.tx3(parent, DijkstraSubTxWire.emptyWitnessSet());
    CborWriter txs = new CborWriter().writeArrayHeader(1).writeEncoded(tx);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeEncoded(txs.toByteArray())
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(raw, 12, DijkstraTxLevels.INSTANCE);
  }

  /** (+) the credential a hierarchy level registers is requested from the anchor lookups. */
  @Test
  void theCollectorsNameWhatAHierarchyLevelRegisters() {
    ConwayBlockBody body = hierarchyRegisteringAStakeKey();
    assertFalse(body.transactions().get(0).decoded(), "the fixture is a raw-parts hierarchy");
    assertTrue(body.transactions().get(0).valid());

    Credential stake = new Credential(false, stakeKeyHash());
    Set<Credential> accounts =
        AnchoredBranchLedger.collectAccounts(
            List.of(body), TxLevelProjection.active(), LeiosPrototype.W42);
    assertTrue(accounts.contains(stake), "reward-account lookup names it: " + accounts);

    Set<Credential> certs =
        AnchoredBranchLedger.collectCertCredentials(
            List.of(body), accounts, TxLevelProjection.active(), LeiosPrototype.W42);
    assertTrue(certs.contains(stake), "certificate lookup names it: " + certs);
  }

  /** (-) a transaction nothing judges (here: chain-invalid) names nothing. */
  @Test
  void aBodyWithNoTransactionsNamesNothing() {
    ConwayBlockBody none = new ConwayBlockBody(List.of());
    assertEquals(
        Set.of(),
        AnchoredBranchLedger.collectAccounts(
            List.of(none), TxLevelProjection.active(), LeiosPrototype.W42));
  }

  /** (+) the candidate view claims coverage only for credentials it resolved. */
  @Test
  void theCandidateAccountViewDoesNotClaimWhatItDidNotResolve() {
    Credential resolved = new Credential(false, DijkstraSubTxWire.filled(28, 1));
    Credential unresolved = new Credential(false, DijkstraSubTxWire.filled(28, 2));
    RewardAccountView.Accounts base =
        new RewardAccountView.Accounts(Set.of(resolved), Map.of(resolved, 5L), 0L);
    AnchoredBranchLedger.CandidateAccounts view = new AnchoredBranchLedger.CandidateAccounts(base);

    RewardAccountView.Accounts seen = view.lookup(List.of(resolved, unresolved));

    assertTrue(seen.covers(resolved));
    assertTrue(seen.isRegistered(resolved));
    assertFalse(seen.covers(unresolved), "unresolved is not 'not registered'");
  }
}
