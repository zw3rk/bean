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

import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.LedgerHandle;

/**
 * A discarded, copy-on-write candidate state over a {@link LedgerView} anchor: today's {@code
 * AnchoredBranchLedger} candidate behind an interface (X4).
 *
 * <p>There is no {@code fork()}. A boundary is never run on a candidate ({@code
 * BOUNDARY_UNJUDGED}). Candidate headers seed from {@code anchor.header()} and fold through {@link
 * PraosHeaderFold}. An overlay is dropped, never undone, and never changes the live ledger. Reads
 * reflect every {@code apply*} call made so far.
 */
public interface BranchOverlay {

  /** The view this overlay was built over. */
  LedgerView anchor();

  /** The account facts of the anchor plus every applied transaction. */
  RewardAccountView.AccountFacts accounts();

  /** The certificate state of the anchor plus every applied transaction. */
  CertState certState();

  /** The governance state of the anchor plus every applied transaction. */
  GovState govState();

  /** The UTxO handle of the anchor plus every applied diff. */
  LedgerHandle utxo();

  /** Applies one validated transaction to accounts, certificates and governance. */
  void applyValidated(Transaction tx);

  /** Applies a block's UTxO diff at {@code slot}. */
  void applyUtxo(UtxoBlockDiff diff, long slot);
}
