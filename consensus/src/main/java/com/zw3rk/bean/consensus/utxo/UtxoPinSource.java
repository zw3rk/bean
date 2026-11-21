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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Optional;

/**
 * HC21: the UTxO half of a LocalStateQuery acquisition at a past point. A session that acquires
 * point P takes a {@link UtxoPin} here and answers every UTxO query of that acquisition from it,
 * however the chain moves afterwards — upstream's forker model (ouroboros-consensus {@code
 * 0ce94ef21} {@code V2.hs:467-477}, {@code V2/InMemory.hs:95}: a held forker keeps answering at its
 * point indefinitely).
 *
 * <p>Resolution is hash-exact, like {@code MultiForkUtxoSink.handleAt}: there is no slot-only
 * fallback. An empty result means the exact point is not retained (it is on another fork, below the
 * settled point, or the source is lagging), and the caller must fail the acquire rather than serve
 * a neighbouring state.
 */
public interface UtxoPinSource {

  /**
   * A pin answering exactly the UTxO at {@code point}, or empty when that exact point is not
   * retained. The caller owns the pin and must {@link UtxoPin#close() close} it (Release,
   * ReAcquire, Done, disconnect).
   */
  Optional<UtxoPin> pin(LedgerPoint point);

  /** Metrics: the number of open pins. */
  default int pinCount() {
    return 0;
  }

  /** Metrics: the undo-log entries all open pins hold together. */
  default long pinLogEntries() {
    return 0;
  }

  /** Metrics: an estimate of the heap those undo-log entries take, in bytes. */
  default long pinLogBytes() {
    return 0;
  }
}
