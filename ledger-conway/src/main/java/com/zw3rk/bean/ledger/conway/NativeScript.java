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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A Conway native (timelock/multisig) script — the phase-1 scripts that the ledger evaluates
 * directly (Plutus scripts are phase-2, deferred). Per conway.cddl {@code native_script}:
 *
 * <pre>
 *   script_pubkey      = (0, addr_keyhash)
 *   script_all         = (1, [* native_script])
 *   script_any         = (2, [* native_script])
 *   script_n_of_k      = (3, n, [* native_script])
 *   invalid_before     = (4, slot)   ; requires tx validity start &gt;= slot
 *   invalid_hereafter  = (5, slot)   ; requires tx validity end   &lt;= slot
 * </pre>
 *
 * <p>The script hash (its address credential) is {@code Blake2b-224(0x00 ‖ scriptCbor)} — the
 * {@code 0x00} tag distinguishes native scripts from the Plutus language versions (verified against
 * cardano-ledger {@code hashScript}).
 */
public sealed interface NativeScript {

  /** Reused hex formatter for the {@link #satisfied} leaf test (one per call was pure waste). */
  HexFormat HEX = HexFormat.of();

  record Signature(byte[] keyHash) implements NativeScript {}

  record All(List<NativeScript> scripts) implements NativeScript {
    public All {
      NativeScriptTrees.requireChildren(scripts);
    }

    // CBOR-DEPTH: iterative, not the recursive record defaults (NativeScriptTrees).
    @Override
    public boolean equals(Object o) {
      return NativeScriptTrees.equal(this, o);
    }

    @Override
    public int hashCode() {
      return NativeScriptTrees.hash(this);
    }

    @Override
    public String toString() {
      return NativeScriptTrees.render(this);
    }
  }

  record Any(List<NativeScript> scripts) implements NativeScript {
    public Any {
      NativeScriptTrees.requireChildren(scripts);
    }

    // CBOR-DEPTH: iterative, not the recursive record defaults (NativeScriptTrees).
    @Override
    public boolean equals(Object o) {
      return NativeScriptTrees.equal(this, o);
    }

    @Override
    public int hashCode() {
      return NativeScriptTrees.hash(this);
    }

    @Override
    public String toString() {
      return NativeScriptTrees.render(this);
    }
  }

  /**
   * {@code script_n_of_k = (3, n : int64, [* native_script])}. The threshold {@code required} is a
   * <em>signed 64-bit</em> value, faithful to conway.cddl {@code int64} and cardano-ledger {@code
   * RequireMOf !Int} — it is NOT narrowed to {@code int}, so a hostile threshold ≥ 2<sup>32</sup>
   * can no longer alias down into the satisfiable range (C-CRIT-01-adjacent). A threshold above the
   * sub-script count is simply unsatisfiable at evaluation, and a negative threshold is trivially
   * satisfied — both exactly as cardano-ledger {@code evalTimelock} computes ({@code m <=
   * satisfiedCount}); neither is rejected at decode.
   */
  record MOf(long required, List<NativeScript> scripts) implements NativeScript {
    public MOf {
      NativeScriptTrees.requireChildren(scripts);
    }

    // CBOR-DEPTH: iterative, not the recursive record defaults (NativeScriptTrees).
    @Override
    public boolean equals(Object o) {
      return NativeScriptTrees.equal(this, o);
    }

    @Override
    public int hashCode() {
      return NativeScriptTrees.hash(this);
    }

    @Override
    public String toString() {
      return NativeScriptTrees.render(this);
    }
  }

  record InvalidBefore(long slot) implements NativeScript {}

  record InvalidHereafter(long slot) implements NativeScript {}

  /**
   * T14: Dijkstra's {@code script_require_guard = (6, credential)}, satisfied when {@code
   * credential} is one of the transaction's {@code guards} (body key 14): cardano-ledger {@code
   * a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:598}, {@code
   * RequireGuard cred -> cred `OSet.member` guards}, evaluated by {@code
   * validateDijkstraNativeScript} with the level's own {@code guardsTxBodyL} ({@code
   * Dijkstra/Tx.hs:343-352}); the Leios testnet's {@code d93c6546} and {@code
   * cardano-ledger-conway-1.22.1.0} the same. Only the Dijkstra decoder version reads it ({@link
   * NativeScriptDecoder#decodeChecked(CborReader, int)}).
   */
  record RequireGuard(Credential credential) implements NativeScript {}

  /**
   * Whether this script is satisfied by the given set of signer key-hashes (hex-encoded) and the
   * transaction's validity interval. A timelock requires the corresponding interval bound to be
   * present and tight enough; an absent bound cannot satisfy it (cardano-ledger {@code
   * evalTimelock}).
   */
  default boolean satisfied(
      Set<String> signerKeyHashHex, OptionalLong validityStart, OptionalLong validityEnd) {
    return satisfied(signerKeyHashHex, validityStart, validityEnd, Set.of());
  }

  /**
   * {@link #satisfied(Set, OptionalLong, OptionalLong)} with the transaction's {@code guards},
   * which a {@link RequireGuard} reads (T14). A transaction with no guards satisfies no guard arm.
   */
  default boolean satisfied(
      Set<String> signerKeyHashHex,
      OptionalLong validityStart,
      OptionalLong validityEnd,
      Set<Credential> guards) {
    // Iterative post-order evaluation (CBOR-DEPTH): a recursive fold over a deeply-nested script
    // would StackOverflow on the validation thread — an Error that escapes the
    // catch(RuntimeException)
    // mempool/follower guards. We first lay the tree out leaves-first, then fold each node from its
    // already-evaluated children's results. Depth is bounded by the decoder (NativeScriptDecoder),
    // which itself never produces a tree the decode could not have built.
    Deque<NativeScript> toVisit = new ArrayDeque<>();
    Deque<NativeScript> postOrder = new ArrayDeque<>();
    toVisit.push(this);
    while (!toVisit.isEmpty()) {
      NativeScript n = toVisit.pop();
      postOrder.push(n);
      switch (n) {
        case All a -> a.scripts().forEach(toVisit::push);
        case Any a -> a.scripts().forEach(toVisit::push);
        case MOf m -> m.scripts().forEach(toVisit::push);
        default -> {
          /* leaf — no children */
        }
      }
    }
    // postOrder now holds children above their parents, so popping evaluates children first.
    Map<NativeScript, Boolean> sat = new IdentityHashMap<>();
    while (!postOrder.isEmpty()) {
      NativeScript n = postOrder.pop();
      boolean ok =
          switch (n) {
            case Signature s -> signerKeyHashHex.contains(NativeScript.HEX.formatHex(s.keyHash()));
            case All a -> allSatisfied(a.scripts(), sat);
            case Any a -> anySatisfied(a.scripts(), sat);
            // cardano-ledger evalTimelock: `m <= satisfiedCount`. count() is a small long and
            // m.required() is the full signed 64-bit threshold, so the comparison is done as
            // longs — a huge threshold is unsatisfiable, a negative one trivially satisfied.
            case MOf m -> countSatisfied(m.scripts(), sat) >= m.required();
            // invalid_before slot: tx is invalid before `slot`, so its start must be >= slot.
            // UNSIGNED: SlotNo is Word64 and the decoder reads these with readUInt(), which —
            // unlike the readInt() guarding the MOf threshold above — admits the full unsigned
            // range, so a script-authored slot >= 2^63 arrives as a negative long. cardano-ledger's
            // `lockStart `lteNegInfty` txStart` compares Word64s, so a signed `<=` here inverts the
            // verdict on exactly those values: the maxBound case makes bean reject a block the
            // network accepted, and the 2^63 case makes bean satisfy a script the network refuses.
            // The value is wire-legal upstream, so it must decode — only the comparison is wrong.
            case InvalidBefore b ->
                validityStart.isPresent()
                    && Long.compareUnsigned(b.slot(), validityStart.getAsLong()) <= 0;
            // invalid_hereafter slot: tx is invalid at/after `slot`, so its end must be <= slot.
            case InvalidHereafter h ->
                validityEnd.isPresent()
                    && Long.compareUnsigned(validityEnd.getAsLong(), h.slot()) <= 0;
            case RequireGuard g -> guards.contains(g.credential());
          };
      sat.put(n, ok);
    }
    return sat.get(this);
  }

  /**
   * Whether this script is satisfied by the given set of signer key-hashes (binary content keys)
   * and the transaction's validity interval — the same verdicts as {@link #satisfied(Set,
   * OptionalLong, OptionalLong, Set)} without hex-encoding each signature key hash.
   */
  default boolean satisfiedBytes(
      Set<BytesKey> signerKeyHashes,
      OptionalLong validityStart,
      OptionalLong validityEnd,
      Set<Credential> guards) {
    // Iterative post-order evaluation (CBOR-DEPTH), as in {@link #satisfied} above.
    Deque<NativeScript> toVisit = new ArrayDeque<>();
    Deque<NativeScript> postOrder = new ArrayDeque<>();
    toVisit.push(this);
    while (!toVisit.isEmpty()) {
      NativeScript n = toVisit.pop();
      postOrder.push(n);
      switch (n) {
        case All a -> a.scripts().forEach(toVisit::push);
        case Any a -> a.scripts().forEach(toVisit::push);
        case MOf m -> m.scripts().forEach(toVisit::push);
        default -> {
          /* leaf — no children */
        }
      }
    }
    // postOrder now holds children above their parents, so popping evaluates children first.
    Map<NativeScript, Boolean> sat = new IdentityHashMap<>();
    while (!postOrder.isEmpty()) {
      NativeScript n = postOrder.pop();
      boolean ok =
          switch (n) {
            case Signature s -> signerPresent(signerKeyHashes, s.keyHash());
            case All a -> allSatisfied(a.scripts(), sat);
            case Any a -> anySatisfied(a.scripts(), sat);
            // cardano-ledger evalTimelock: `m <= satisfiedCount` — longs, as above.
            case MOf m -> countSatisfied(m.scripts(), sat) >= m.required();
            // invalid_before slot: tx is invalid before `slot`, so its start must be >= slot
            // (UNSIGNED comparison, as above).
            case InvalidBefore b ->
                validityStart.isPresent()
                    && Long.compareUnsigned(b.slot(), validityStart.getAsLong()) <= 0;
            // invalid_hereafter slot: tx is invalid at/after `slot`, so its end must be <= slot.
            case InvalidHereafter h ->
                validityEnd.isPresent()
                    && Long.compareUnsigned(validityEnd.getAsLong(), h.slot()) <= 0;
            case RequireGuard g -> guards.contains(g.credential());
          };
      sat.put(n, ok);
    }
    return sat.get(this);
  }

  /**
   * Whether {@code keyHash} is among {@code signers}, without allocating a {@link BytesKey} (which
   * defensively clones its 28 bytes and recomputes their hash) per signature leaf per evaluation —
   * the allocation the Dijkstra per-sub-transaction amplification repeated at every level. A
   * level's presented signers are few (its vkey witnesses), so below a small bound a linear scan
   * comparing content in place ({@link BytesKey#length()}/{@link BytesKey#byteAt}) is cheaper than
   * the allocation; above it the set lookup wins and the allocation is made once per leaf as
   * before. Either path answers exactly the {@code contains} question.
   */
  private static boolean signerPresent(Set<BytesKey> signers, byte[] keyHash) {
    if (signers.size() > 16) {
      return signers.contains(BytesKey.of(keyHash));
    }
    for (BytesKey signer : signers) {
      if (signer.length() != keyHash.length) {
        continue;
      }
      boolean equal = true;
      for (int i = 0; i < keyHash.length; i++) {
        if (signer.byteAt(i) != keyHash[i]) {
          equal = false;
          break;
        }
      }
      if (equal) {
        return true;
      }
    }
    return false;
  }

  /** Direct loop for {@code All}: every child satisfied (vacuously true when empty). */
  private static boolean allSatisfied(List<NativeScript> scripts, Map<NativeScript, Boolean> sat) {
    for (NativeScript child : scripts) {
      if (!sat.get(child)) {
        return false;
      }
    }
    return true;
  }

  /** Direct loop for {@code Any}: some child satisfied (false when empty). */
  private static boolean anySatisfied(List<NativeScript> scripts, Map<NativeScript, Boolean> sat) {
    for (NativeScript child : scripts) {
      if (sat.get(child)) {
        return true;
      }
    }
    return false;
  }

  /** Direct loop for {@code MOf}: the count of satisfied children. */
  private static long countSatisfied(List<NativeScript> scripts, Map<NativeScript, Boolean> sat) {
    long count = 0;
    for (NativeScript child : scripts) {
      if (sat.get(child)) {
        count++;
      }
    }
    return count;
  }

  /**
   * T14: whether a {@link RequireGuard} arm occurs anywhere in this script, the only arm whose
   * verdict reads the transaction's guards. Iterative for the same reason as {@link #satisfied}
   * (CBOR-DEPTH).
   */
  default boolean readsGuards() {
    Deque<NativeScript> toVisit = new ArrayDeque<>();
    toVisit.push(this);
    while (!toVisit.isEmpty()) {
      switch (toVisit.pop()) {
        case RequireGuard g -> {
          return true;
        }
        case All a -> a.scripts().forEach(toVisit::push);
        case Any a -> a.scripts().forEach(toVisit::push);
        case MOf m -> m.scripts().forEach(toVisit::push);
        default -> {
          /* a leaf other than RequireGuard */
        }
      }
    }
    return false;
  }

  /** The native-script hash (address credential): {@code Blake2b-224(0x00 ‖ scriptCbor)}. */
  static byte[] hashOf(byte[] scriptCbor) {
    byte[] tagged = new byte[scriptCbor.length + 1];
    tagged[0] = 0x00; // native-script language tag
    System.arraycopy(scriptCbor, 0, tagged, 1, scriptCbor.length);
    return Blake2b.hash224(tagged);
  }

  /** Decode a native script from its CBOR {@code [tag, ...]} array. */
  static NativeScript decode(byte[] scriptCbor) {
    return decode(new CborReader(MemorySegment.ofArray(scriptCbor)));
  }

  /**
   * Decode a witness-set native script, refusing a key hash that is not 28 bytes. See {@link
   * NativeScriptDecoder#decodeChecked}.
   */
  static NativeScript decodeChecked(byte[] scriptCbor) {
    return NativeScriptDecoder.decodeChecked(new CborReader(MemorySegment.ofArray(scriptCbor)));
  }

  /**
   * {@link #decodeChecked(byte[])} at {@code decoderVersion}: from the Dijkstra decoder version
   * (12) a {@link RequireGuard} arm is read, below it tag 6 is unknown (T14).
   */
  static NativeScript decodeChecked(byte[] scriptCbor, int decoderVersion) {
    return NativeScriptDecoder.decodeChecked(
        new CborReader(MemorySegment.ofArray(scriptCbor)), decoderVersion);
  }

  /**
   * Decode a native script from a reader positioned at its {@code [tag, ...]} array. Delegates to
   * the iterative {@link NativeScriptDecoder} so a deeply-nested {@code script_all}/{@code
   * script_any} cannot StackOverflow the decoder (CBOR-DEPTH) — the recursive form blew the stack
   * on a hostile script that fit within a transaction, an Error that escaped the mempool/follower
   * {@code catch (RuntimeException)} guards.
   */
  static NativeScript decode(CborReader r) {
    return NativeScriptDecoder.decode(r);
  }
}
