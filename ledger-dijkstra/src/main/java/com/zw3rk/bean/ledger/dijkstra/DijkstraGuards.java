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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The decoded Dijkstra {@code guards} (transaction_body key 14) — the new Dijkstra witness source
 * that replaces Conway's {@code required_signers}. Per the pinned CDDL (@ {@link
 * PinnedCddl#COMMIT}):
 *
 * <pre>
 *   guards     = nonempty_set&lt;addr_keyhash&gt; / nonempty_oset&lt;credential&gt;
 *   credential = [0, addr_keyhash] / [1, script_hash]
 * </pre>
 *
 * <p>The wire has <em>two</em> shapes: a set of bare 28-byte {@code addr_keyhash}es (each a
 * <em>key-hash</em> credential), or an ordered set of {@code [type, hash]} {@code credential} pairs
 * (key-hash <em>or</em> script-hash). This record normalises both into one typed list of {@link
 * Credential} preserving wire order — a bare {@code addr_keyhash} becomes {@link
 * Credential#keyHash(byte[])}.
 *
 * <p><b>Witness mapping</b> (cardano-ledger Dijkstra {@code TxBody.hs} {@code
 * reqSignerHashesTxBodyG} + {@code UTxO.hs} {@code getDijkstraScriptsNeeded}): a <em>key-hash</em>
 * guard is a required vkey witness ({@code insertKeyHash (KeyHashObj kh) = Set.insert kh}); a
 * <em>script-hash</em> guard is a guarding-script need ({@code GuardingPurpose}, {@code
 * credScriptHash cred}). The validator ({@link DijkstraLedgerValidator}) routes each accordingly.
 */
public record DijkstraGuards(List<Credential> credentials) {

  /** Defensive copy so the list cannot be mutated after construction. */
  public DijkstraGuards {
    credentials = List.copyOf(credentials);
  }

  /** The key-hash guard credentials — each a required vkey witness (a Conway required_signer). */
  public List<byte[]> keyHashes() {
    List<byte[]> out = new ArrayList<>();
    for (Credential c : credentials) {
      if (!c.isScript()) {
        out.add(c.hash());
      }
    }
    return out;
  }

  /**
   * The script-hash guard credentials — each a guarding-script need (a {@code GuardingPurpose}).
   */
  public List<byte[]> scriptHashes() {
    List<byte[]> out = new ArrayList<>();
    for (Credential c : credentials) {
      if (c.isScript()) {
        out.add(c.hash());
      }
    }
    return out;
  }

  /**
   * Decode the raw {@code guards} value CBOR (the bytes {@link DijkstraTransaction#guards()}
   * preserves) into the typed form. Accepts either wire shape; an optional {@code 258} set tag is
   * tolerated on both. A bare 28-byte {@code addr_keyhash} element is a key-hash credential; a
   * 2-element {@code [type, hash]} array is a {@code credential} (type 0 = key-hash, 1 = script).
   * An empty set is accepted (decoding to an empty credential list): upstream {@code
   * Cardano/Ledger/Dijkstra/TxBody.hs:399-401} decodes body key 14 via {@code decodeGuards} ({@code
   * decodeOSet} -&gt; {@code decodeSetLikeEnforceNoDuplicates}) without {@code failOnNull} ({@code
   * conformance/catalogue/15-cddl-vs-code.md} CDL-06, {@code MUST-INHERIT}). The raw item must be
   * consumed in full — a trailing byte means the preserved value was not one well-formed {@code
   * guards}.
   *
   * <p>A <b>repeated</b> element is rejected. Both CDDL alternatives are distinctness-bearing —
   * {@code guards = nonempty_set<addr_keyhash> / nonempty_oset<credential>} — and upstream decodes
   * either shape into one {@code OSet (Credential Guard)} (cardano-ledger {@link
   * PinnedCddl#COMMIT}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs}:1371-1387,
   * {@code decodeGuards … decodeOSet decodeElement}), whose decoder is {@code
   * decodeSetLikeEnforceNoDuplicates} — a repeat is a decode FAILURE, not a silent collapse ({@code
   * libs/cardano-data/src/Data/OSet/Strict.hs}:109-110). Accepting one left bean deciding a body
   * the network rejects as malformed, while the txid still covered the original bytes.
   */
  public static DijkstraGuards decode(byte[] rawGuards) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawGuards));
    if (r.peekMajorType() == 6) {
      long tag = r.readTag(); // optional set tag — must be 258 if present
      if (tag != 258) {
        throw new IllegalStateException("guards set tag must be 258, was " + tag);
      }
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    List<Credential> credentials = new ArrayList<>();
    Set<Credential> seen = new HashSet<>();
    long i = 0;
    // Which of the two CDDL alternatives this set is written in, latched by the FIRST element.
    // Upstream decides the shape once and then applies that element decoder to every element:
    // `decodeGuards` peeks the token type into an STRef only while it is Nothing, after which it is
    // `Just True -> decCBOR` (credential array) or `Just False -> KeyHashObj <$> decCBOR` (bare
    // keyhash) for the whole set (TxBody.hs:1371-1387). A mixed set therefore fails upstream on the
    // first element of the other shape. Deciding per element instead — which is what bean did —
    // accepts `[h1, [0, h2]]`, a body the network rejects as malformed: the same over-accept class
    // as the duplicate-element rule above, and the same consequence, since the txid still covers
    // the original bytes (BEAN-AR-20260819-19).
    Boolean elementsAreCredentialArrays = null;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      // The element is either a bare byte-string (addr_keyhash) or a [type, hash] credential array.
      boolean isBareKeyHash = r.peekMajorType() == 2;
      if (elementsAreCredentialArrays == null) {
        elementsAreCredentialArrays = !isBareKeyHash;
      } else if (elementsAreCredentialArrays == isBareKeyHash) {
        throw new IllegalStateException(
            "guards (body key 14) mixes both CDDL alternatives: the first element fixes the set as "
                + (elementsAreCredentialArrays
                    ? "nonempty_oset<credential>"
                    : "nonempty_set<addr_keyhash>")
                + ", so every element must use that shape");
      }
      Credential credential;
      if (isBareKeyHash) {
        credential = Credential.keyHash(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      } else {
        credential = DijkstraCredentials.decode(r);
      }
      if (!seen.add(credential)) {
        throw new IllegalStateException(
            "duplicate element in guards (body key 14): it is a set, so every element must be"
                + " distinct");
      }
      credentials.add(credential);
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after guards (body key 14)");
    }
    return new DijkstraGuards(credentials);
  }
}
