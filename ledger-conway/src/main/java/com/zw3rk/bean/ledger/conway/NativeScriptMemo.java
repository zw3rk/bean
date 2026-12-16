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

import com.zw3rk.bean.crypto.BytesKey;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A per-hierarchy memoization cache for {@link NativeScript} evaluation — the fix for the Dijkstra
 * native-script CPU amplification where one large native script shared by a parent transaction and
 * its sub-transactions (the 320-sub-transaction, 15.5&nbsp;KB shape) was re-evaluated in full on
 * every level, and again inside each level's witness rule and script-purpose plan.
 *
 * <p><b>100% consensus-preserving.</b> {@link NativeScript#satisfiedBytes(Set, OptionalLong,
 * OptionalLong, Set)} is a pure function of four inputs: the script, the signer key hashes, the
 * validity start and the validity end (and the guards). Most of those inputs most scripts never
 * read. This memo therefore pre-analyzes each script once — lazily, on its first evaluation in the
 * hierarchy — for exactly the inputs its AST depends on:
 *
 * <ul>
 *   <li>{@code usesValidityStart} — the AST contains an {@link NativeScript.InvalidBefore} arm;
 *   <li>{@code usesValidityEnd} — the AST contains an {@link NativeScript.InvalidHereafter} arm;
 *   <li>{@code referencedKeys} — the distinct {@link NativeScript.Signature} key hashes;
 *   <li>{@code referencedGuards} — the distinct {@link NativeScript.RequireGuard} credentials.
 * </ul>
 *
 * <p>The cache key projects the evaluation context onto only those inputs: the start is dropped
 * unless the script uses it, the end likewise, and the signers/guards are reduced to a bitmask over
 * the referenced keys/credentials (bit {@code i} set iff the {@code i}-th referenced key was
 * presented). Two contexts that project to the same key therefore give the script the same verdict
 * for <em>every</em> script — a timelock the AST does not contain cannot change its outcome, a
 * signer it never names cannot either — so a cache hit is identical to re-evaluating {@code
 * satisfiedBytes} from scratch. That defeats both the identical-context amplification and trivial
 * cache-busting (varying {@code invalid_before} on a timelock-free script, adding an irrelevant
 * signer or guard per sub-transaction), while a change to an input the script does read always
 * changes the key and re-evaluates.
 *
 * <p>The bitmask is computed by walking the <em>presented</em> signers and guards (small sets: the
 * witnesses of one level) and looking each up in the script's referenced-index maps — never by
 * walking the referenced keys — so a lookup costs O(|signers| + |guards|), independent of the
 * script's size. The analysis itself is an iterative traversal (CBOR-DEPTH: no recursion over a
 * hostile deep AST).
 *
 * <p><b>Scope.</b> One instance per Dijkstra hierarchy (parent + sub-transactions), created by
 * {@code DijkstraLedgerValidator} and shared by every level's {@link LedgerValidator}. The verdict
 * is a pure function of the projected key, so the instance would stay correct across transactions
 * too; it is scoped per hierarchy to bound its growth by the hierarchy being judged, not by an
 * attacker's lifetime traffic. {@code scriptHash} must be the hash that commits to {@code script}
 * (the hex script hash every caller already carries — a level's need hash, a spent input's script
 * credential, a provider's hash): under that precondition two scripts under one hash are the same
 * script, so one analysis and one verdict set serve both.
 *
 * <p>Not thread-safe, like the validators that hold it: callers synchronize externally.
 */
public final class NativeScriptMemo {

  /**
   * What one script's verdict actually depends on. {@code referencedKeys} and {@code
   * referencedGuards} are in first-occurrence order (the bitmask indices); the index maps are the
   * lookup form of the same sets.
   */
  public record Analysis(
      boolean usesValidityStart,
      boolean usesValidityEnd,
      List<BytesKey> referencedKeys,
      List<Credential> referencedGuards,
      Map<BytesKey, Integer> keyIndex,
      Map<Credential, Integer> guardIndex) {
    public Analysis {
      referencedKeys = List.copyOf(referencedKeys);
      referencedGuards = List.copyOf(referencedGuards);
      keyIndex = Map.copyOf(keyIndex);
      guardIndex = Map.copyOf(guardIndex);
    }
  }

  /** The projected context: only the inputs the analyzed script reads, in mask form. */
  private record MemoKey(
      String scriptHash,
      OptionalLong validityStart,
      OptionalLong validityEnd,
      BitSet signerMask,
      BitSet guardMask) {}

  private final Map<String, Analysis> analyses = new HashMap<>();
  private final Map<MemoKey, Boolean> verdicts = new HashMap<>();
  private long evaluations;
  private long lookups;

  /** How many times a verdict was taken from the cache without evaluating the script. */
  public long hits() {
    return lookups - evaluations;
  }

  /** How many times {@code scriptHash} was asked for, from {@link #satisfied} alone. */
  public long lookups() {
    return lookups;
  }

  /** How many times the script AST was actually evaluated (cache misses). */
  public long evaluations() {
    return evaluations;
  }

  /** The analysis of the script under {@code scriptHash}, computed once and then reused. */
  public Analysis analysisFor(String scriptHash, NativeScript script) {
    Analysis cached = analyses.get(scriptHash);
    if (cached != null) {
      return cached;
    }
    Analysis computed = analyze(script);
    analyses.put(scriptHash, computed);
    return computed;
  }

  /**
   * The verdict of {@code script} (under {@code scriptHash}, see the class doc) against {@code
   * signers}, {@code validityStart}, {@code validityEnd} and {@code guards} — identical to {@code
   * script.satisfiedBytes(signers, validityStart, validityEnd, guards)}, evaluated at most once
   * per projected context.
   */
  public boolean satisfied(
      String scriptHash,
      NativeScript script,
      Set<BytesKey> signers,
      OptionalLong validityStart,
      OptionalLong validityEnd,
      Set<Credential> guards) {
    lookups++;
    Analysis analysis = analysisFor(scriptHash, script);
    MemoKey key =
        new MemoKey(
            scriptHash,
            analysis.usesValidityStart() ? validityStart : OptionalLong.empty(),
            analysis.usesValidityEnd() ? validityEnd : OptionalLong.empty(),
            mask(signers, analysis.keyIndex()),
            mask(guards, analysis.guardIndex()));
    Boolean cached = verdicts.get(key);
    if (cached != null) {
      return cached;
    }
    evaluations++;
    boolean verdict = script.satisfiedBytes(signers, validityStart, validityEnd, guards);
    verdicts.put(key, verdict);
    return verdict;
  }

  /** The bits of {@code presented} that {@code script} references, by referenced-index. */
  private static <T> BitSet mask(Set<T> presented, Map<T, Integer> index) {
    BitSet bits = new BitSet(index.size());
    if (index.isEmpty()) {
      return bits;
    }
    for (T value : presented) {
      Integer at = index.get(value);
      if (at != null) {
        bits.set(at);
      }
    }
    return bits;
  }

  /**
   * The dependency analysis of one script AST, by an iterative walk (CBOR-DEPTH): which validity
   * bounds it reads and which signer keys / guard credentials it names, each distinct value once,
   * in first-occurrence order.
   */
  public static Analysis analyze(NativeScript script) {
    boolean usesValidityStart = false;
    boolean usesValidityEnd = false;
    Map<BytesKey, Integer> keyIndex = new LinkedHashMap<>();
    Map<Credential, Integer> guardIndex = new LinkedHashMap<>();
    Deque<NativeScript> toVisit = new ArrayDeque<>();
    toVisit.push(script);
    while (!toVisit.isEmpty()) {
      switch (toVisit.pop()) {
        case NativeScript.Signature s ->
            keyIndex.putIfAbsent(BytesKey.of(s.keyHash()), keyIndex.size());
        case NativeScript.InvalidBefore b -> usesValidityStart = true;
        case NativeScript.InvalidHereafter h -> usesValidityEnd = true;
        case NativeScript.RequireGuard g ->
            guardIndex.putIfAbsent(g.credential(), guardIndex.size());
        case NativeScript.All a -> a.scripts().forEach(toVisit::push);
        case NativeScript.Any a -> a.scripts().forEach(toVisit::push);
        case NativeScript.MOf m -> m.scripts().forEach(toVisit::push);
      }
    }
    return new Analysis(
        usesValidityStart,
        usesValidityEnd,
        List.copyOf(keyIndex.keySet()),
        List.copyOf(guardIndex.keySet()),
        keyIndex,
        guardIndex);
  }
}
