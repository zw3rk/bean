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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import java.lang.foreign.ValueLayout;

/**
 * The one {@code credential} decoder the three Dijkstra credential-keyed fields share — {@code
 * guards} (body key 14), {@code required_top_level_guards} (key 24) and {@code
 * account_balance_intervals} (key 26). Per the pinned CDDL (@ {@link PinnedCddl#COMMIT}):
 *
 * <pre>
 *   credential = [0, addr_keyhash] / [1, script_hash]
 * </pre>
 *
 * <p>Both the <b>arity</b> and the <b>type tag</b> are enforced, because each was previously
 * ignored (A-MED-15) and each is an accept-what-the-network-rejects hole on its own:
 *
 * <ul>
 *   <li>the arity was read and <em>discarded</em>, so {@code [0, hash, junk]} left the reader
 *       inside the element and desynchronised every element after it (silently mis-decoding, or
 *       aborting, the rest of the field);
 *   <li>any tag other than 1 was treated as a <em>key-hash</em>, so {@code [2, <28-byte hash>]} —
 *       which upstream's {@code credential} {@code DecCBOR} rejects outright — became a key-hash
 *       guard, and with a matching signature bean validated a transaction the network drops at
 *       decode.
 * </ul>
 *
 * <p>There is deliberately one implementation rather than three: the grammar is one rule in the
 * CDDL, so a per-field copy is a place for the next divergence to hide.
 */
final class DijkstraCredentials {

  private DijkstraCredentials() {}

  private static final int TYPE_KEY_HASH = 0;
  private static final int TYPE_SCRIPT_HASH = 1;

  /**
   * Decode one {@code credential = [0, addr_keyhash] / [1, script_hash]} at the reader's cursor,
   * consuming exactly that element. Rejects any arity other than 2 and any type tag outside {@code
   * {0, 1}}.
   */
  static Credential decode(CborReader r) {
    // decodeRecordSum "Credential" from decoder version 12 (Credential.hs:327-343, d93c6546): a
    // definite header must declare 2 elements, an indefinite one must break right after them.
    long arity = r.readArrayHeader();
    if (arity >= 0 && arity != 2) {
      throw new IllegalStateException(
          "credential must be a 2-element [type, hash] ([0, addr_keyhash] / [1, script_hash]), got "
              + arity
              + " elements");
    }
    long type = r.readUInt();
    if (type != TYPE_KEY_HASH && type != TYPE_SCRIPT_HASH) {
      throw new IllegalStateException(
          "credential type must be 0 (addr_keyhash) or 1 (script_hash), was "
              + Long.toUnsignedString(type));
    }
    byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (arity < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException("excess terms in an indefinite-length credential");
    }
    return new Credential(type == TYPE_SCRIPT_HASH, hash);
  }
}
