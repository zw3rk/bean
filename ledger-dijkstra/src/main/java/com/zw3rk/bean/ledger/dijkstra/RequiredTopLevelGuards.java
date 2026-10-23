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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.PlutusDataGrammar;
import com.zw3rk.bean.ledger.conway.Credential;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The decoded Dijkstra {@code required_top_level_guards} (sub_transaction_body key 24) — a {@code
 * sub_transaction_body}-only field naming the top-level guard credentials this sub-transaction
 * requires, each with the {@code plutus_data} datum its (Plutus) guard consumes. Per the pinned
 * CDDL (@ {@link PinnedCddl#COMMIT}):
 *
 * <pre>
 *   required_top_level_guards = {+ credential =&gt; plutus_data/ nil}
 *   credential                = [0, addr_keyhash] / [1, script_hash]
 * </pre>
 *
 * <p>This record preserves wire order in a list of {@link Entry}; each entry's datum is the raw
 * {@code plutus_data} CBOR, or {@link Optional#empty()} when the wire carries {@code nil}.
 *
 * <h2>Phase-1 datum-consistency — {@code validateGuardDatums} (cardano-ledger Dijkstra {@code
 * Rules/SubUtxow.hs} @ {@link PinnedCddl#COMMIT})</h2>
 *
 * {@code validateGuardDatums} (failure {@code SubMalformedGuardDatums}) is a pure phase-1
 * structural check on this map: a <em>key-hash</em> credential or a <em>native-script</em>
 * credential must carry <b>no</b> datum ({@code SNothing}); a <em>Plutus-script</em> credential
 * must carry a datum ({@code SJust}). Distinguishing native-script from Plutus-script needs the
 * provided-scripts map: the <b>key-hash</b> branch needs no state (its datum must be nil), and the
 * script branches are decided whenever the hierarchy-wide provided sets know the script hash
 * (PLT5-8) — a hash in neither set stays deferred with the rest of the Plutus guard path. {@link
 * #malformedKeyHashGuardDatums()} surfaces the key-hash credentials that violate it (a non-nil
 * datum); {@link #malformedScriptGuardDatums} surfaces the script-hash credentials whose datum
 * state contradicts the provided sets.
 */
public record RequiredTopLevelGuards(List<Entry> entries) {

  /**
   * One {@code credential =&gt; plutus_data/nil} entry; {@code datum} empty when the wire is nil.
   */
  public record Entry(Credential credential, Optional<byte[]> datum) {

    /** Defensive copy of the raw datum CBOR. */
    public Entry {
      datum = datum.map(byte[]::clone);
    }
  }

  /** Defensive copy so the entry list cannot be mutated after construction. */
  public RequiredTopLevelGuards {
    entries = List.copyOf(entries);
  }

  /**
   * The key-hash guard credentials carrying a (forbidden) non-nil datum — the {@code
   * SubMalformedGuardDatums} offenders bean can decide with no external state. A key-hash
   * credential must have a nil datum (it is not a Plutus script, so it consumes no datum). Empty
   * when every key-hash entry is well-formed.
   */
  public List<Credential> malformedKeyHashGuardDatums() {
    return malformedKeyHashGuardDatums(this.entries);
  }

  private static List<Credential> malformedKeyHashGuardDatums(List<Entry> entries) {
    List<Credential> bad = new ArrayList<>();
    for (Entry e : entries) {
      if (!e.credential().isScript() && e.datum().isPresent()) {
        bad.add(e.credential());
      }
    }
    return bad;
  }

  /**
   * The script-hash guard entries whose datum state contradicts the hierarchy-wide provided-scripts
   * map (PLT5-8): a script hash the map knows as <em>native</em> must carry no datum, one it knows
   * as <em>Plutus</em> must carry a datum. Hashes are lowercase hex, matching the provided-maps'
   * keys. A script hash in neither set is undecidable without the providing witness and is skipped
   * (still deferred). Empty when every decidable script entry is well-formed.
   */
  public List<Entry> malformedScriptGuardDatums(
      Set<String> nativeScriptHashes, Set<String> plutusScriptHashes) {
    List<Entry> bad = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (Entry e : entries) {
      if (!e.credential().isScript()) {
        continue; // key-hash branch: malformedKeyHashGuardDatums
      }
      String hash = hex.formatHex(e.credential().hash());
      if (nativeScriptHashes.contains(hash)) {
        if (e.datum().isPresent()) {
          bad.add(e);
        }
      } else if (plutusScriptHashes.contains(hash)) {
        if (e.datum().isEmpty()) {
          bad.add(e);
        }
      }
    }
    return bad;
  }

  /**
   * Decode the raw {@code required_top_level_guards} value CBOR (the bytes {@link
   * DijkstraTransaction#requiredTopLevelGuards()} preserves) into the typed form. The value is a
   * non-empty map from a {@code credential} ({@code [type, hash]}) to {@code plutus_data} or {@code
   * nil}. An empty map is rejected (the CDDL {@code {+ ...}}), a malformed {@code credential} key
   * throws ({@link DijkstraCredentials} enforces its arity and type tag), and the raw item must be
   * consumed in full.
   *
   * <p>A <b>repeated</b> {@code credential} key is rejected, matching key 25 ({@link
   * DirectDeposits}) and the top-level body key rule. Upstream decodes this field with {@code
   * decodeMap decCBOR (decodeNullStrictMaybe decCBOR)} (cardano-ledger {@link PinnedCddl#COMMIT},
   * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs}:424-431), and {@code
   * decodeMap} at decoder version ≥ 9 is {@code decodeMapLikeEnforceNoDuplicates} — a duplicate key
   * is a decode FAILURE, not last-wins ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/ Decoder.hs}:784-799). Dijkstra
   * decodes at version 12. Accepting one let a repeated credential silently drop the first datum,
   * so {@link #malformedKeyHashGuardDatums} judged the wrong half of a body the node never admits
   * at all.
   *
   * <p>A datum is {@code nil} or one Plutus {@code Data} value (P20). The value decoder is {@code
   * decodeNullStrictMaybe decCBOR} over {@code Data era} (cardano-ledger {@code a8202cd7f3}, {@code
   * TxBody.hs}:433-439; {@code cardano-ledger-conway-1.22.1.0}, {@code :408-414}), and {@code Data}
   * decodes with plutus-core's own decoder ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs}:99-113; {@code :89-97}), so a text
   * string, a byte string of more than 64 bytes in one chunk or a foreign tag fails the decode of
   * the body whatever the credential. {@link PlutusDataGrammar} is that decoder's grammar, the one
   * every other datum of a transaction is read by.
   */
  public static RequiredTopLevelGuards decode(byte[] rawGuards) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawGuards));
    long n = r.readMapHeader();
    boolean indef = n < 0;
    List<Entry> entries = new ArrayList<>();
    Set<Credential> seen = new HashSet<>();
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      Credential credential = DijkstraCredentials.decode(r);
      if (!seen.add(credential)) {
        throw new IllegalStateException(
            "duplicate credential key in required_top_level_guards (body key 24)");
      }
      Optional<byte[]> datum;
      if (r.peekMajorType() == 7) {
        r.readNull(); // plutus_data = nil
        datum = Optional.empty();
      } else {
        MemorySegment item = r.readRawItem();
        try {
          PlutusDataGrammar.checkWhole(item);
        } catch (CborException notData) {
          throw new IllegalStateException(
              "required_top_level_guards (body key 24) datum is neither nil nor plutus_data: "
                  + notData.getMessage(),
              notData);
        }
        datum = Optional.of(item.toArray(ValueLayout.JAVA_BYTE));
      }
      entries.add(new Entry(credential, datum));
    }
    if (entries.isEmpty()) {
      throw new IllegalStateException(
          "required_top_level_guards (body key 24) must be a non-empty map");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException(
          "trailing bytes after required_top_level_guards (body key 24)");
    }
    return new RequiredTopLevelGuards(entries);
  }
}
