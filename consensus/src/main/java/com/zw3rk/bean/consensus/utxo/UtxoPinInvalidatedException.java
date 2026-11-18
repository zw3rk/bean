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

/**
 * HC21: a {@link UtxoPin} read after the settled store under it was replaced in a way its undo log
 * could not record — a hard reset (the trusted deep re-anchor's {@code SnapshotUtxoLsm.reset}, an
 * invalid checkpoint's discard) or a below-frontier restore. The pin can no longer prove its answer
 * is the UTxO at its point, so it refuses instead of answering from the replaced store.
 */
public final class UtxoPinInvalidatedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public UtxoPinInvalidatedException(String message) {
    super(message);
  }
}
