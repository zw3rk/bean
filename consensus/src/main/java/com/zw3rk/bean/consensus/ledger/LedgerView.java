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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.storage.LedgerHandle;
import java.util.Collection;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * A capture at one point. Every read answers for {@link #point()}, or throws {@link
 * LiveLedger.StateUnavailable} (fail closed) once the point's priors have left the window (today's
 * {@code historyPinStale} rule).
 *
 * <p>The capture stores values or exact-point keys, never live references (R2): the UTxO pin,
 * frozen gov, committee, treasury and pparams, and accounts and certs read later through the
 * first-touch history at that exact point. A worker that reads after the follow thread moved on
 * therefore still reads {@code point()}'s state, or fails closed.
 *
 * <p>{@link #close()} releases the UTxO pin. After it, every read throws {@link
 * IllegalStateException}.
 *
 * <p><b>M3 (header).</b> {@link #header()} is a <em>point-keyed history lookup</em>, not a read of
 * live state. The {@code HeaderMonitor} runs outside the ordering lock and is not fed at all on
 * {@code --peers}, so in L0 {@code header()} is <b>unavailable on {@code --peers}</b> and throws
 * {@link LiveLedger.StateUnavailable} there.
 */
public interface LedgerView extends AutoCloseable {

  /** The point this view answers for. */
  LedgerPoint point();

  /** The ledger's epoch at {@link #point()}. */
  long epoch();

  /**
   * The Praos header state at {@link #point()}. A point-keyed lookup (M3); unavailable on {@code
   * --peers} in L0.
   *
   * @throws LiveLedger.StateUnavailable when the point has no retained header state
   */
  HeaderState header();

  /** The reward accounts for {@code credentials} at {@link #point()}. */
  RewardAccountView.Accounts accounts(Collection<Credential> credentials);

  /** The certificate state for {@code credentials} and {@code poolIds} at {@link #point()}. */
  CertState certState(Collection<Credential> credentials, Collection<String> poolIds);

  /** The governance state at {@link #point()}. */
  GovState govState();

  /** The vote-delegation state at {@link #point()}. */
  VoteDelegationState voteDelegation();

  /** The constitutional committee state ({@code BlockValidator.committeeAt}, {@code :1894}). */
  ConstitutionalCommitteeState committee();

  /** The protocol parameters in force, as the ledger encodes them. */
  byte[] protocolParams();

  /** The treasury in lovelace, empty if the ledger does not know it. */
  OptionalLong treasury();

  /** The UTxO handle pinned at {@link #point()} ({@code MultiForkUtxoSink.pin}, {@code :667}). */
  LedgerHandle utxo();

  /**
   * Runs {@code read} against the core ledger state at {@link #point()}: the N2C and relay-peer
   * reads. At a past point it works only with typed priors on (Q5); otherwise it throws {@link
   * LiveLedger.StateUnavailable}. {@code read} must not retain the {@code LedgerState}.
   */
  <R> R readCore(Function<LedgerState, R> read);

  /** The F9 sorted Blake2b digest of the state at this point, for tools and digest tests. */
  byte[] digest();

  /** Releases the UTxO pin. Idempotent. */
  @Override
  void close();
}
