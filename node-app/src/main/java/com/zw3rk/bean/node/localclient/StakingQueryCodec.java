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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The CBOR codecs for the N2C LocalStateQuery staking queries (n2c-staking-queries I1/I2) — the
 * query-argument decoders and the byte-exact result encoders for {@code GetStakePools} (16), {@code
 * GetFilteredDelegationsAndRewardAccounts} (10) and {@code GetStakeDelegDeposits} (22).
 *
 * <p><b>Byte-exactness.</b> The cardano-ledger reply serialiser ({@code Encoder.encodeSet}/{@code
 * encodeMap}) at the modern serialisation version (≥ 2, what Conway NtC uses) emits a set/map as a
 * <em>definite-length</em> array/map when it holds ≤ 23 elements and an <em>indefinite-length</em>
 * one when it holds &gt; 23 — and emits no {@code 258} set tag (that tag is only used at the legacy
 * version &lt; 2). Keys are folded in Haskell {@code Ord} order, so this codec sorts before
 * encoding:
 *
 * <ul>
 *   <li>{@code KeyHash StakePool} (a 28-byte hash) — lexicographic by the (unsigned) hash bytes.
 *   <li>{@code Credential Staking} — derived {@code Ord} over {@code ScriptHashObj | KeyHashObj}:
 *       <em>all</em> script-hash credentials sort before <em>all</em> key-hash credentials, then by
 *       hash bytes. A credential encodes as {@code [0, b28]} (key) / {@code [1, b28]} (script).
 * </ul>
 *
 * <p>Decoders tolerate an optional leading {@code 258} set tag and both definite- and
 * indefinite-length arrays — what a {@code cardano-cli} may send — mirroring {@link UtxoCodec}.
 */
final class StakingQueryCodec {

  private StakingQueryCodec() {}

  /** Length threshold above which cardano-ledger switches to indefinite-length encoding (≥ 2). */
  private static final int LENGTH_THRESHOLD = 23;

  /** Unsigned lexicographic byte-array order — Haskell {@code Ord} over a hash. */
  private static final Comparator<byte[]> UNSIGNED_BYTES =
      (a, b) -> {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
          int d = (a[i] & 0xff) - (b[i] & 0xff);
          if (d != 0) {
            return d;
          }
        }
        return a.length - b.length;
      };

  /**
   * Haskell {@code Ord (Credential kr)}: {@code ScriptHashObj} (constructor 0) precedes {@code
   * KeyHashObj} (constructor 1); within a constructor, by the (unsigned) 28-byte hash.
   */
  static final Comparator<Credential> CREDENTIAL_ORD =
      Comparator.comparing(Credential::isScript, Comparator.reverseOrder()) // script (true) first
          .thenComparing(Credential::hash, UNSIGNED_BYTES);

  // ---- query-argument decoders ------------------------------------------------------------------

  /**
   * Decode a {@code Set (Credential Staking)} query argument: an optional {@code 258} set tag, then
   * a (definite or indefinite) array of {@code [0|1, b28]} credentials.
   */
  static Set<Credential> decodeCredentialSet(byte[] cbor) {
    Set<Credential> creds = new LinkedHashSet<>();
    if (cbor == null) {
      return creds;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [credType, hash]
      long credType = r.readUInt(); // 0 = key hash, 1 = script hash
      byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      creds.add(new Credential(credType == 1, hash));
    }
    return creds;
  }

  // ---- result encoders --------------------------------------------------------------------------

  /**
   * {@code GetStakePools} result = {@code Set (KeyHash StakePool)} — the registered pool key
   * hashes, each a 28-byte string, in unsigned lexicographic order.
   */
  static byte[] encodePoolKeyHashSet(Set<byte[]> poolKeyHashes) {
    List<byte[]> sorted = new ArrayList<>(poolKeyHashes);
    sorted.sort(UNSIGNED_BYTES);
    CborWriter w = new CborWriter();
    writeSetHeader(w, sorted.size());
    for (byte[] h : sorted) {
      w.writeBytes(h);
    }
    finishVarLen(w, sorted.size());
    return w.toByteArray();
  }

  /**
   * {@code GetFilteredDelegationsAndRewardAccounts} result = {@code [ map<credential, bytes28>,
   * map<credential, coin> ]} — the delegations map (cred → pool key hash) and the rewards map (cred
   * → reward balance), each keyed in credential {@code Ord} order. A cred appears in delegations
   * iff it delegates to a pool, and in rewards iff it is registered (cardano-ledger {@code
   * filterStakePoolDelegsAndRewards} domain-restricts to exactly those).
   */
  static byte[] encodeDelegationsAndRewards(
      Map<Credential, byte[]> delegations, Map<Credential, Long> rewards) {
    CborWriter w = new CborWriter().writeArrayHeader(2);
    writeCredentialMap(w, delegations, CborWriter::writeBytes);
    writeCredentialMap(w, rewards, CborWriter::writeUInt);
    return w.toByteArray();
  }

  /**
   * {@code GetStakeDelegDeposits} result = {@code map<credential, coin>} — the stake deposit per
   * registered credential, keyed in credential {@code Ord} order.
   */
  static byte[] encodeDeposits(Map<Credential, Long> deposits) {
    CborWriter w = new CborWriter();
    writeCredentialMap(w, deposits, CborWriter::writeUInt);
    return w.toByteArray();
  }

  /** Append a credential {@code [0|1, b28]} (key/script). */
  static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  // ---- internals --------------------------------------------------------------------------------

  /**
   * Write a {@code map<credential, V>} with credential keys in {@code Ord} order, applying {@code
   * writeValue} to each value. Uses the ledger's variable-length map convention (definite ≤ 23,
   * indefinite otherwise).
   */
  private static <V> void writeCredentialMap(
      CborWriter w, Map<Credential, V> map, ValueWriter<V> writeValue) {
    List<Map.Entry<Credential, V>> entries = new ArrayList<>(map.entrySet());
    entries.sort(Map.Entry.comparingByKey(CREDENTIAL_ORD));
    writeMapHeader(w, entries.size());
    for (Map.Entry<Credential, V> e : entries) {
      writeCredential(w, e.getKey());
      writeValue.write(w, e.getValue());
    }
    finishVarLen(w, entries.size());
  }

  /** A {@code (CborWriter, V) -> void} value-encoder, so int/byte[] values share the map writer. */
  @FunctionalInterface
  private interface ValueWriter<V> {
    void write(CborWriter w, V value);
  }

  /** Set header: definite array if ≤ 23, else indefinite — matching {@code Encoder.encodeSet}. */
  private static void writeSetHeader(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
    } else {
      w.beginIndefiniteArray(); // 0x9f …
    }
  }

  /** Map header: definite map if ≤ 23, else indefinite — matching {@code Encoder.encodeMap}. */
  private static void writeMapHeader(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeMapHeader(size);
    } else {
      w.beginIndefiniteMap(); // 0xbf …
    }
  }

  /** Close an indefinite-length array/map with a break byte; a no-op for the definite form. */
  private static void finishVarLen(CborWriter w, int size) {
    if (size > LENGTH_THRESHOLD) {
      w.writeBreak();
    }
  }
}
