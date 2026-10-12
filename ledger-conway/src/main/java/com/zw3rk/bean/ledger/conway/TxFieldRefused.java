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
package com.zw3rk.bean.ledger.conway;

/**
 * A transaction field whose size, range or shape the Haskell type does not admit: a hash of the
 * wrong length, a url or DNS name over its byte bound, a port or input index above 65535, a
 * protocol version out of range, an anchor where the field is not optional.
 *
 * <p>cardano-ledger fails the decode of the whole block on such a field (for a hash: {@code
 * packByteString}, {@code Cardano/Ledger/Binary/Decoding/DecCBOR.hs:547-553} at {@code
 * a8202cd7f3}). {@link ConwayBlockBody} contains every other refusal of one transaction, because a
 * transaction bean cannot yet read must not wedge the follower; it rethrows this one, so the block
 * is refused as the network refuses it. The wire decoder and the mempool see an ordinary {@link
 * IllegalStateException}.
 */
public final class TxFieldRefused extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  public TxFieldRefused(String message) {
    super(message);
  }
}
