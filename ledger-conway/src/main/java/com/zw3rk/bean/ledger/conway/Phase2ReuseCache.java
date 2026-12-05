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

import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * A bounded, fail-closed cache of mempool-verified Phase-2 verdicts for peer block adoption.
 *
 * <p>A node Phase-2-validates a Plutus transaction when it admits it to its mempool, and then
 * re-evaluates the same UPLC scripts from scratch when a peer's block containing that transaction
 * arrives ({@code cdfPeerAdoption} p90). This cache lets the block path reuse the already-verified
 * verdict instead of re-running UPLC evaluation — but ONLY when every fail-closed check below
 * matches identically; any miss or difference falls back transparently to full
 * {@link Phase2Validator} evaluation.
 *
 * <p><b>Safety contract (all must hold for a hit).</b> The stored {@link Snapshot} and the lookup
 * snapshot must agree on:
 *
 * <ol>
 *   <li>Exact transaction body (the txId, Blake2b-256 of the canonical body, which covers the
 *       validity interval, mint, certificates and every other body field) and exact witness-set
 *       bytes.
 *   <li>Exact resolved spending + reference input UTxOs: every {@link Transaction#readInputs()}
 *       entry's full phase-2 content (coin, credentials, assets, reference scripts, datum, address —
 *       the same field selection {@link LedgerValidator}'s own reuse token snapshots), normalized
 *       to value-safe leaves so separately decoded but byte-identical entries compare equal.
 *   <li>Exact protocol parameters (value equality, including the deep cost-model vectors) and
 *       exact protocol major version.
 *   <li>Exact slot-to-POSIX clock (the four mapping longs plus era parameters) and a compatible
 *       forecast horizon: the block side runs with no horizon (no bound check — the entry passed
 *       under its own horizon, so the same bounds pass unchecked), or with a horizon whose {@code
 *       endSlot} covers the entry's. The horizon bound check ({@code 0 <= s < endSlot}) is the
 *       only horizon effect on the verdict, so a covered entry cannot throw where it did not throw
 *       before. A tighter block horizon, or a clock that differs anywhere else, misses.
 *   <li>Same script-plan enforcement flag, same {@link CostModel.TextMeasureMode} (or protocol
 *       major 11+, where the two modes are byte-identical by construction), same guard set, and
 *       the same {@link LeiosPrototype} generation.
 * </ol>
 *
 * <p>Additionally: only passing verdicts ({@code valid && planValid}) of {@code is_valid == true}
 * transactions are ever published, never anything from a Dijkstra hierarchy or a seam-claimed
 * (non-Conway) evaluation, and never a witness-less entry. The map holds at most {@link
 * #MAX_ENTRIES} transactions (LRU eviction) and is {@link #clear() cleared} whenever the owning
 * mempool replaces its protocol parameters or major version; any parameter drift that is not
 * cleared explicitly still misses by value comparison.
 *
 * <p>Thread-safe: every method is {@code synchronized}. Values are defensively copied in and out
 * (the {@link Phase2Validator.Result} carries a mutable {@link BitSet}).
 */
public final class Phase2ReuseCache {

  /** Bound on held verdicts: far above a block's Plutus transaction count, bounded memory. */
  public static final int MAX_ENTRIES = 2048;

  private static final HexFormat HEX = HexFormat.of();

  /** The effective POSIX clock a Phase-2 evaluation ran under, decomposed for comparison. */
  public record Clock(
      long systemStartMs,
      long shelleyFirstSlot,
      long byronSlotMs,
      long shelleySlotMs,
      ForecastHorizon.EraParams eraParams,
      ForecastHorizon horizon) {

    /** Decompose {@code clock} (null stays null: a clockless evaluation). */
    static Clock of(SlotTime clock) {
      if (clock == null) {
        return null;
      }
      return new Clock(
          clock.systemStartMs(),
          clock.shelleyFirstSlot(),
          clock.byronSlotMs(),
          clock.shelleySlotMs(),
          clock.eraParams(),
          clock.horizon());
    }
  }

  /**
   * The full evaluation environment of one verified verdict. Every component is value-safe
   * (strings, longs, booleans, enums, value records, sorted collections of those), so two
   * snapshots built independently compare by content, never by object identity.
   */
  public record Snapshot(
      String txIdHex,
      String witnessHex,
      Map<String, List<Object>> inputs,
      ProtocolParams pparams,
      int protocolMajor,
      Clock clock,
      boolean planEnforce,
      CostModel.TextMeasureMode textMode,
      Set<String> guards,
      LeiosPrototype generation) {

    public Snapshot {
      inputs = Map.copyOf(new TreeMap<>(inputs));
      guards = Set.copyOf(guards);
    }

    /**
     * Whether this stored snapshot authorizes reuse for {@code query}: exact agreement on
     * everything, except the horizon rule documented on {@link Phase2ReuseCache}.
     */
    boolean compatibleWith(Snapshot query) {
      return txIdHex.equals(query.txIdHex)
          && witnessHex.equals(query.witnessHex)
          && inputs.equals(query.inputs)
          && Objects.equals(pparams, query.pparams)
          && protocolMajor == query.protocolMajor
          && clocksCompatible(clock, query.clock)
          && planEnforce == query.planEnforce
          && (textMode == query.textMode
              || protocolMajor >= CostModelFromFlat.VAN_ROSSEM_PV)
          && guards.equals(query.guards)
          && generation == query.generation;
    }

    /**
     * The entry ran under {@code stored}; the query would run under {@code query}. Compatible when
     * the base mappings agree and the query checks no bound the entry did not already satisfy: no
     * query horizon (no check at all), or a query horizon covering the entry's end slot. The bound
     * check is {@code 0 <= s < endSlot} — the only horizon effect on the verdict — so a covered
     * entry evaluates identically.
     */
    static boolean clocksCompatible(Clock stored, Clock query) {
      if (stored == null || query == null) {
        return stored == null && query == null;
      }
      if (stored.systemStartMs != query.systemStartMs
          || stored.shelleyFirstSlot != query.shelleyFirstSlot
          || stored.byronSlotMs != query.byronSlotMs
          || stored.shelleySlotMs != query.shelleySlotMs
          || !Objects.equals(stored.eraParams, query.eraParams)) {
        return false;
      }
      ForecastHorizon entryHorizon = stored.horizon;
      ForecastHorizon queryHorizon = query.horizon;
      return queryHorizon == null
          || (entryHorizon != null && queryHorizon.endSlot() >= entryHorizon.endSlot());
    }
  }

  private record Entry(Snapshot snapshot, Phase2Validator.Result result) {}

  private final LinkedHashMap<String, Entry> entries =
      new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
          return size() > MAX_ENTRIES;
        }
      };

  private long publishes;
  private long hits;
  private long misses;

  /**
   * Publish a verified verdict. Silently ignored unless {@code result} is a passing verdict; the
   * stored copy is detached from the caller's mutable {@link BitSet}.
   */
  public synchronized void publish(Snapshot snapshot, Phase2Validator.Result result) {
    if (snapshot == null || result == null || !result.valid() || !result.planValid()) {
      return;
    }
    entries.put(snapshot.txIdHex, new Entry(snapshot, copyResult(result)));
    publishes++;
  }

  /**
   * Look up a verified verdict for {@code query}: a detached copy on a full-contract match, else
   * null (the caller runs full evaluation). Never throws for a well-formed query.
   */
  public synchronized Phase2Validator.Result lookup(Snapshot query) {
    if (query == null) {
      misses++;
      return null;
    }
    Entry entry = entries.get(query.txIdHex);
    if (entry != null && entry.snapshot.compatibleWith(query)) {
      hits++;
      return copyResult(entry.result);
    }
    misses++;
    return null;
  }

  /** Drop every held verdict (epoch / protocol-parameter / major-version change). */
  public synchronized void clear() {
    entries.clear();
  }

  /** How many verdicts are currently held. */
  public synchronized int size() {
    return entries.size();
  }

  /** How many verdicts were published. */
  public synchronized long publishCount() {
    return publishes;
  }

  /** How many lookups hit. */
  public synchronized long hitCount() {
    return hits;
  }

  /** How many lookups missed. */
  public synchronized long missCount() {
    return misses;
  }

  private static Phase2Validator.Result copyResult(Phase2Validator.Result result) {
    return new Phase2Validator.Result(
        result.valid(),
        result.planValid(),
        List.copyOf(result.errors()),
        result.budgetUsed(),
        (BitSet) result.failedRedeemers().clone(),
        result.textMeasureDisagreements());
  }

  /**
   * Build the publish/lookup snapshot for one transaction, or null when any fail-closed gate
   * trips (nothing cached, nothing reusable — the caller evaluates from scratch).
   *
   * @param tx the decoded transaction body
   * @param witnesses the decoded witness set (its redeemers must be non-empty)
   * @param witnessBytes the verbatim witness-set bytes (null ⇒ no snapshot)
   * @param valid the envelope {@code is_valid} flag (false is never cached or reused)
   * @param working the resolved UTxO view the evaluation reads
   * @param pparams the parameters the evaluation costs under (nullable)
   * @param protocolMajor the enacted major the evaluation costs under
   * @param effectiveClock the exact POSIX clock the evaluation translates slots with (nullable)
   * @param planEnforce whether the evaluation ran under the script-purpose plan
   * @param textMode the Text measure the evaluation charged
   * @param guards the guard credentials the evaluation judged against
   * @param generation the Leios generation the evaluation ran under
   * @param seamClaimed whether a non-Conway admission seam claimed this transaction (never cached)
   * @param hierarchy whether the raw body folds as a Dijkstra hierarchy (never cached)
   */
  static Snapshot snapshotFor(
      Transaction tx,
      WitnessSet witnesses,
      byte[] witnessBytes,
      boolean valid,
      Map<Transaction.Input, UtxoEntry> working,
      ProtocolParams pparams,
      int protocolMajor,
      SlotTime effectiveClock,
      boolean planEnforce,
      CostModel.TextMeasureMode textMode,
      Set<Credential> guards,
      LeiosPrototype generation,
      boolean seamClaimed,
      boolean hierarchy) {
    if (tx == null
        || !valid
        || witnesses == null
        || witnesses.redeemers().isEmpty()
        || witnessBytes == null
        || working == null
        || textMode == null
        || guards == null
        || generation == null
        || seamClaimed
        || hierarchy) {
      return null;
    }
    Map<String, List<Object>> inputs = new TreeMap<>();
    for (Transaction.Input input : tx.readInputs()) {
      UtxoEntry entry = working.get(input);
      if (entry == null) {
        return null;
      }
      List<Object> normalized = normalizeContents(LedgerValidator.phase2InputContents(entry));
      if (normalized == null) {
        return null;
      }
      inputs.put(inputKey(input), normalized);
    }
    Set<String> guardHex = new java.util.TreeSet<>();
    for (Credential guard : guards) {
      String normalized = normalizeCredential(guard);
      if (normalized == null) {
        return null;
      }
      guardHex.add(normalized);
    }
    return new Snapshot(
        HEX.formatHex(tx.txId()),
        HEX.formatHex(witnessBytes),
        inputs,
        pparams,
        protocolMajor,
        Clock.of(effectiveClock),
        planEnforce,
        textMode,
        guardHex,
        generation);
  }

  private static String inputKey(Transaction.Input input) {
    return HEX.formatHex(input.txId()) + "#" + input.index();
  }

  /**
   * Normalize one {@link LedgerValidator#phase2InputContents} snapshot to value-safe leaves
   * (strings, longs, booleans, enums, sorted lists of those). Null when any leaf has no
   * value-safe rendering — the snapshot is then unusable and the verdict is never cached or
   * reused (fail-closed: a miss costs a re-evaluation, never a wrong verdict).
   */
  static List<Object> normalizeContents(List<Object> raw) {
    if (raw == null) {
      return null;
    }
    List<Object> normalized = new ArrayList<>(raw.size());
    for (Object leaf : raw) {
      Object converted = normalizeLeaf(leaf);
      if (converted == null) {
        return null;
      }
      normalized.add(converted);
    }
    return List.copyOf(normalized);
  }

  private static Object normalizeLeaf(Object leaf) {
    if (leaf == null) {
      // A missing optional field normalizes to a value-safe sentinel, never a null element:
      // List.copyOf rejects nulls with NPE. "none" cannot collide with a hex snapshot ("n" and
      // "o" are not hex digits) and differs in type from every boolean/long/enum leaf, so null
      // and empty stay distinct and byte-identical entries still compare equal.
      return "none";
    }
    if (leaf instanceof Long
        || leaf instanceof Integer
        || leaf instanceof Boolean
        || leaf instanceof String
        || leaf instanceof Enum<?>) {
      return leaf;
    }
    if (leaf instanceof byte[] bytes) {
      return HEX.formatHex(bytes);
    }
    if (leaf instanceof Credential credential) {
      return normalizeCredential(credential);
    }
    if (leaf instanceof MultiAsset assets) {
      return normalizeAssets(assets);
    }
    if (leaf instanceof NativeScript script) {
      return renderNative(script);
    }
    if (leaf instanceof Addresses.PaymentAddress address) {
      return renderAddress(address);
    }
    if (leaf instanceof Addresses.StakePointer) {
      return leaf;
    }
    if (leaf instanceof Transaction.Output.OutputDatum datum) {
      return List.of(hexOrEmpty(datum.hash()), hexOrEmpty(datum.inline()));
    }
    if (leaf instanceof List<?> list) {
      List<Object> normalized = new ArrayList<>(list.size());
      for (Object member : list) {
        Object converted = normalizeLeaf(member);
        if (converted == null) {
          return null;
        }
        normalized.add(converted);
      }
      return List.copyOf(normalized);
    }
    // Unknown leaf type: no value-safe rendering exists. Refuse the snapshot rather than
    // comparing by object identity (which would silently miss at best).
    return null;
  }

  private static String normalizeCredential(Credential credential) {
    if (credential == null) {
      return null;
    }
    return (credential.isScript() ? "s#" : "k#") + HEX.formatHex(credential.hash());
  }

  private static List<String> normalizeAssets(MultiAsset assets) {
    if (assets == null) {
      return null;
    }
    List<String> normalized = new ArrayList<>();
    for (Map.Entry<AssetId, java.math.BigInteger> e : assets.quantities().entrySet()) {
      if (e.getKey() == null || e.getValue() == null) {
        return null;
      }
      normalized.add(
          HEX.formatHex(e.getKey().policyId())
              + "."
              + HEX.formatHex(e.getKey().assetName())
              + "="
              + e.getValue());
    }
    normalized.sort(String::compareTo);
    return List.copyOf(normalized);
  }

  /**
   * Render a decoded native script structurally. Exhaustive over the sealed variants with no
   * default: adding a variant breaks compilation here, forcing the snapshot to cover it rather
   * than silently missing. The consensus script hash is snapshotted alongside, so content is
   * bound twice.
   */
  private static Object renderNative(NativeScript script) {
    if (script == null) {
      return null;
    }
    if (script instanceof NativeScript.Signature signature) {
      return "sig#" + HEX.formatHex(signature.keyHash());
    }
    if (script instanceof NativeScript.All all) {
      return "all#" + renderNativeList(all.scripts());
    }
    if (script instanceof NativeScript.Any any) {
      return "any#" + renderNativeList(any.scripts());
    }
    if (script instanceof NativeScript.MOf mOf) {
      return "mof#" + mOf.required() + "#" + renderNativeList(mOf.scripts());
    }
    if (script instanceof NativeScript.InvalidBefore before) {
      return "before#" + before.slot();
    }
    if (script instanceof NativeScript.InvalidHereafter hereafter) {
      return "after#" + hereafter.slot();
    }
    if (script instanceof NativeScript.RequireGuard guard) {
      return "guard#" + normalizeCredential(guard.credential());
    }
    // No default: a future variant must be rendered explicitly (see above).
    return null;
  }

  private static List<Object> renderNativeList(List<NativeScript> scripts) {
    if (scripts == null) {
      return null;
    }
    List<Object> rendered = new ArrayList<>(scripts.size());
    for (NativeScript script : scripts) {
      Object converted = renderNative(script);
      if (converted == null) {
        return null;
      }
      rendered.add(converted);
    }
    return List.copyOf(rendered);
  }

  /**
   * Render a payment address. Exhaustive over the sealed variants with no default (see {@link
   * #renderNative}). Markers are non-hex strings, so a rendered address can never collide with a
   * rendered byte string.
   */
  private static Object renderAddress(Addresses.PaymentAddress address) {
    if (address == null) {
      return null;
    }
    if (address instanceof Addresses.PaymentAddress.Shelley shelley) {
      String credential = normalizeCredential(shelley.credential());
      if (credential == null) {
        return null;
      }
      return List.of(
          "shelley", credential, shelley.stakePointer() == null ? "none" : shelley.stakePointer());
    }
    if (address instanceof Addresses.PaymentAddress.Bootstrap bootstrap) {
      // Same field selection as the ledger's own snapshot: exact root, attributes, type, network.
      return List.of(
          hexOrEmpty(bootstrap.root()),
          hexOrEmpty(bootstrap.attributesCbor()),
          bootstrap.addressType(),
          bootstrap.networkId());
    }
    if (address instanceof Addresses.PaymentAddress.Malformed malformed) {
      return List.of("malformed", hexOrEmpty(malformed.raw()), String.valueOf(malformed.reason()));
    }
    if (address instanceof Addresses.PaymentAddress.Unknown) {
      return "unknown";
    }
    // No default: a future variant must be rendered explicitly (see above).
    return null;
  }

  private static String hexOrEmpty(byte[] bytes) {
    return bytes == null ? "none" : HEX.formatHex(bytes);
  }
}
