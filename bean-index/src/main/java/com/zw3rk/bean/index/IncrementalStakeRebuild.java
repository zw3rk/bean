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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Re-derive the live <b>incremental (UTxO) stake</b> from the persisted index (plan {@code
 * from-genesis-accounting-and-checkpoint.md} §W2b). The UTxO half of active stake is a pure
 * function of the <em>current</em> unspent-output set — which a persistent bean-index backend
 * already holds — so it is deliberately <b>excluded</b> from the settled accounting checkpoint
 * ({@link com.zw3rk.bean.index.backend.AccountingCheckpointStore}) and rebuilt here on
 * restore instead of carrying a redundant, ~UTxO-sized copy in the checkpoint.
 *
 * <p><b>Recipe.</b> Page every distinct stake credential the index knows ({@link
 * QueryIndex#pageDistinctStakeCredKeys}); for each, sum {@link Match#coin()} over its
 * <em>unspent</em> matches ({@link QueryIndex#matchesByStakeCredential} filtered by {@link
 * Match#isUnspent()}); seed the aggregate map into the ledger via {@link
 * LedgerState#seedIncrementalStakeByCredential}. This reproduces the ledger's own incremental-stake
 * aggregate ({@code utxosStakeDistr}) — the UTxO stake of a credential is the sum of the coin of
 * the base-address outputs whose stake part is that credential.
 *
 * <p>The whole scan runs under a single {@link QueryIndex#read} so it reads a consistent index
 * snapshot; it is invoked once at startup (before live follow begins) so it never contends with a
 * writer. O(distinct stake creds + their unspent outputs) — the same order as the persisted index.
 */
public final class IncrementalStakeRebuild {

  /**
   * {@code credKey} layout ({@code IndexCodecs.credKey}): {@code [isScript?1:0] ‖ 28-byte hash}.
   */
  private static final int CRED_KEY_LEN = 29;

  /** Distinct-stake-cred page size — bounds one query's result list without changing the total. */
  private static final int PAGE = 10_000;

  private IncrementalStakeRebuild() {}

  /**
   * Re-derive the incremental stake from {@code index} and seed it into {@code ledger}. Returns the
   * per-credential aggregate that was seeded (only credentials with a positive unspent balance).
   */
  public static Map<Credential, Long> rebuild(QueryIndex index, LedgerState ledger) {
    Map<Credential, Long> byCredential = compute(index);
    ledger.seedIncrementalStakeByCredential(byCredential);
    return byCredential;
  }

  /**
   * Compute the per-credential summed unspent coin from {@code index}, without touching a ledger —
   * the pure core (so it is testable against a synthetic index with a hand-computable total).
   */
  public static Map<Credential, Long> compute(QueryIndex index) {
    return index.read(
        () -> {
          Map<Credential, Long> byCredential = new HashMap<>();
          byte[] after = null;
          while (true) {
            List<byte[]> page = index.pageDistinctStakeCredKeys(after, PAGE);
            if (page.isEmpty()) {
              break;
            }
            for (byte[] credKey : page) {
              Credential cred = credentialFromKey(credKey);
              long sum = 0L;
              for (Match m : index.matchesByStakeCredential(cred)) {
                if (m.isUnspent()) {
                  sum += m.coin();
                }
              }
              if (sum > 0L) {
                byCredential.put(cred, sum);
              }
            }
            after = page.get(page.size() - 1);
          }
          return byCredential;
        });
  }

  /**
   * Invert {@code IndexCodecs.credKey}: a distinct-stake-cred page key is {@code [isScript?1:0] ‖
   * 28-byte hash}, so recover the {@link Credential} the ledger keys its incremental stake by.
   */
  static Credential credentialFromKey(byte[] credKey) {
    if (credKey.length != CRED_KEY_LEN) {
      throw new IllegalArgumentException(
          "stake credKey must be " + CRED_KEY_LEN + " bytes, got " + credKey.length);
    }
    boolean isScript = credKey[0] == 1;
    return new Credential(isScript, Arrays.copyOfRange(credKey, 1, CRED_KEY_LEN));
  }
}
