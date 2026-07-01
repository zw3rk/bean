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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * W2b — re-derive the live incremental (UTxO) stake from a persisted index (plan {@code
 * from-genesis-accounting-and-checkpoint.md} §W2b). This is the half of active stake deliberately
 * left OUT of the settled accounting checkpoint (it is a pure function of the current UTxO the
 * index already holds). The synthetic index below has a hand-computable per-credential unspent
 * total, so the rebuilt aggregate is checked against a known answer with no external oracle.
 */
final class IncrementalStakeRebuildTest {

  private static final int S1 = 0x11; // two outputs, distinct payment creds, share this stake cred
  private static final int S2 = 0x22;
  private static final int S3 = 0x33;

  private static Credential stake(int fill) {
    return Credential.keyHash(Fixtures.hash28(fill));
  }

  /**
   * Build an index whose unspent-by-stake-credential totals are known by construction: block 1
   * produces S1←100, S1←200, S2←50 (S1 held across two distinct payment addresses); block 2 spends
   * the 200 output, leaving S1=100, S2=50, and creates S3←300.
   */
  private static InMemoryIndex syntheticIndex() {
    InMemoryIndex index = new InMemoryIndex();

    Transaction a =
        Fixtures.tx(0xA0, List.of(), List.of(Fixtures.adaOut(Fixtures.baseAddress(0x01, S1), 100)));
    Transaction b =
        Fixtures.tx(0xB0, List.of(), List.of(Fixtures.adaOut(Fixtures.baseAddress(0x02, S1), 200)));
    Transaction c =
        Fixtures.tx(0xC0, List.of(), List.of(Fixtures.adaOut(Fixtures.baseAddress(0x03, S2), 50)));
    index.apply(
        new IngestBlock(
            Fixtures.point(1, 0xF1),
            1,
            List.of(Fixtures.btx(a), Fixtures.btx(b), Fixtures.btx(c))));

    // Spend b#0 (the 200-coin S1 output) and create a fresh S3 output.
    Transaction d =
        Fixtures.tx(
            0xD0,
            List.of(new Transaction.Input(b.txId(), 0)),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x04, S3), 300)));
    index.apply(new IngestBlock(Fixtures.point(2, 0xF2), 2, List.of(Fixtures.btx(d))));
    return index;
  }

  @Test
  void computesPerCredentialUnspentTotalsFromTheIndex() {
    Map<Credential, Long> byCred = IncrementalStakeRebuild.compute(syntheticIndex());

    // S1 = 100 (the 200 output was spent), S2 = 50, S3 = 300.
    assertEquals(3, byCred.size(), "exactly the three stake creds with a positive unspent balance");
    assertEquals(100L, byCred.get(stake(S1)), "S1: spent output excluded, only the 100 remains");
    assertEquals(50L, byCred.get(stake(S2)), "S2: single unspent output");
    assertEquals(300L, byCred.get(stake(S3)), "S3: the freshly created output");
  }

  @Test
  void rebuildSeedsTheLedgerIncrementalStake() {
    LedgerState ledger = new LedgerState();
    Map<Credential, Long> seeded = IncrementalStakeRebuild.rebuild(syntheticIndex(), ledger);

    assertEquals(100L, ledger.utxoStakeOf(stake(S1)), "ledger utxo stake S1");
    assertEquals(50L, ledger.utxoStakeOf(stake(S2)), "ledger utxo stake S2");
    assertEquals(300L, ledger.utxoStakeOf(stake(S3)), "ledger utxo stake S3");
    assertEquals(seeded, Map.of(stake(S1), 100L, stake(S2), 50L, stake(S3), 300L));
  }

  @Test
  void emptyIndexRebuildsToNoStake() {
    LedgerState ledger = new LedgerState();
    Map<Credential, Long> seeded = IncrementalStakeRebuild.rebuild(new InMemoryIndex(), ledger);
    assertTrue(seeded.isEmpty(), "no outputs ⇒ no incremental stake");
    assertEquals(0L, ledger.utxoStakeOf(stake(S1)), "unknown credential has zero utxo stake");
  }

  @Test
  void credKeyInvertsToTheOriginalCredential() {
    // credKey = [isScript?1:0] ‖ hash28 — the inverse must round-trip both key and script creds.
    Credential keyCred = Credential.keyHash(Fixtures.hash28(0x7a));
    Credential scriptCred = Credential.scriptHash(Fixtures.hash28(0x7b));
    assertEquals(keyCred, IncrementalStakeRebuild.credentialFromKey(IndexCodecs.credKey(keyCred)));
    assertEquals(
        scriptCred, IncrementalStakeRebuild.credentialFromKey(IndexCodecs.credKey(scriptCred)));
  }

  @Test
  void malformedCredKeyIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> IncrementalStakeRebuild.credentialFromKey(new byte[10]),
        "a wrong-length credKey must be rejected rather than yield a bad credential");
  }
}
