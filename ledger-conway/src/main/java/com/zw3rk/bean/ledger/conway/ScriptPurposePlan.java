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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.LongAdder;

/**
 * The one authoritative Conway script-purpose plan.
 *
 * <p>For each of the six ledger purposes, the plan binds the exact purpose pointer and script hash
 * to one matching witness or reference provider. A Plutus provider additionally binds the exact
 * redeemer and, for spending, the output's datum requirement. A native provider is evaluated here
 * against the same signers and validity interval. Phase-1 completeness, phase-2 work selection, and
 * validity-tag classification therefore consume one representation instead of independently
 * reconstructing overlapping subsets.
 *
 * <p>Building a plan is side-effect free; only {@link #enforce} changes acceptance. L-DISJ-ENABLE
 * (WS65, 2026-10-01, owner decision): {@link #ENFORCE_PROPERTY} is a kill-switch for {@link
 * Mempool}'s own admission/forge posture (default-on there — see that field). E2 (owner ruling
 * 2026-10-14, after the count over mainnet epochs 644 to 661): it is the same kill-switch for the
 * node's enforcing block validator ({@code BlockValidator.scriptPlanEnforce}, default-on), which
 * raises the plan on the {@link LedgerValidator} of each leg it judges. A {@link LedgerValidator}
 * nobody raised ({@link LedgerValidator#followScriptPlan}) stays COUNT-ONLY, governed independently
 * by {@link #COUNT_PROPERTY} (also default-on). {@link #enforcementConfigured()} below keeps its
 * original pure opt-in shape for every OTHER caller ({@link LedgerValidator}'s own {@code
 * scriptPlanEnforce} field, {@code Phase2Validator}'s public overload, diagnostics/dry-run tools) —
 * those must stay off until their own soak evidence is in. The opt-in keeps its shape but reads
 * its own property, {@link #ENFORCE_UNRAISED_PROPERTY}, so it and the kill-switch {@link
 * #ENFORCE_PROPERTY} never share one name with opposite polarities again (P1).
 */
public final class ScriptPurposePlan {

  public static final String ENFORCE_PROPERTY = "cardano.bean.script-plan.enforce";

  /**
   * Opt-in for the UN-RAISED path: a {@link LedgerValidator} nobody raises (nor any other direct
   * {@link #enforcementConfigured()} caller) enforces the plan only when this is {@code =true}.
   * Default OFF ({@link Boolean#getBoolean}), so the kill-switch {@link #ENFORCE_PROPERTY} — which
   * is default-ON for the raised paths (mempool admission/forge, the enforcing block validator) —
   * and this opt-in never share one property with opposite polarities again (P1).
   */
  public static final String ENFORCE_UNRAISED_PROPERTY = "cardano.bean.script-plan.enforceUnraised";

  /**
   * Count-only gate for the block path. Never changes acceptance: a failure is logged and counted,
   * then the transaction applies as the chain says. Enforcement stays {@link #ENFORCE_PROPERTY}.
   * L-DISJ-ENABLE (WS65, 2026-10-01, owner decision): on by default — {@link #countConfigured()} is
   * now a kill-switch ({@code =false} turns counting off too).
   */
  public static final String COUNT_PROPERTY = "cardano.bean.script-plan.count";

  private static final HexFormat HEX = HexFormat.of();

  private static final System.Logger LOG = System.getLogger(ScriptPurposePlan.class.getName());

  /**
   * CN11 (count-first gate): transactions whose spending and reference inputs overlap inside the
   * {@code disjointRefInputs} window (pv 9-10), i.e. where upstream rejects {@code
   * BabbageNonDisjointRefInputs}. Counted on every path that sees such a transaction, whether or
   * not {@link #ENFORCE_UNRAISED_PROPERTY} enforces it: the un-raised plan ({@code enforce=false}),
   * the dry-run PHASE_ONE verdict, and a plan build that refuses. Process-wide because a dry run
   * builds a fresh validator per call and so has no instance to hold it. The gate flips only after
   * this reads zero on real data (OWNER count-first rule).
   */
  private static final LongAdder DISJOINT_DISAGREEMENTS = new LongAdder();


  private ScriptPurposePlan() {}

  public enum ProviderSource {
    WITNESS,
    REFERENCE
  }

  /** One resolved script body. Exactly one of {@code plutus}/{@code nativeScript} is non-null. */
  public record Provider(
      ProviderSource source,
      WitnessSet.PlutusScript plutus,
      NativeScript nativeScript,
      byte[] hash) {
    public Provider {
      hash = hash.clone();
    }

    public boolean isPlutus() {
      return plutus != null;
    }
  }

  /** One required purpose and its exact provider/redeemer/datum binding. */
  public record Purpose(
      WitnessSet.Redeemer.Tag tag,
      int index,
      byte[] scriptHash,
      Provider provider,
      WitnessSet.Redeemer redeemer,
      byte[] spendingDatum) {
    public Purpose {
      scriptHash = scriptHash.clone();
      spendingDatum = spendingDatum == null ? null : spendingDatum.clone();
    }

    public boolean isPlutus() {
      return provider.isPlutus();
    }
  }

  public record Plan(List<Purpose> purposes) {
    public Plan {
      purposes = List.copyOf(purposes);
    }

    public List<Purpose> plutusPurposes() {
      return purposes.stream().filter(Purpose::isPlutus).toList();
    }
  }

  /** CN11: transactions seen so far that would fail the disjoint-inputs rule (see the field). */
  public static long disjointInputsDisagreementCount() {
    return DISJOINT_DISAGREEMENTS.sum();
  }

  /**
   * CN11: record (count and log) that {@code tx} would fail the disjoint-inputs rule at {@code
   * protocolMajor}, without refusing it. Returns whether it would fail. Cheap on the common path:
   * outside the pv 9-10 window or with no reference inputs it returns before building any set.
   */
  public static boolean countDisjointDisagreement(Transaction tx, int protocolMajor) {
    Set<Transaction.Input> overlap = disjointOverlap(tx, protocolMajor);
    if (overlap.isEmpty()) {
      return false;
    }
    DISJOINT_DISAGREEMENTS.increment();
    LOG.log(
        System.Logger.Level.WARNING,
        "[ledger] ⚠ disjoint-inputs disagreement (BabbageNonDisjointRefInputs, count-only unless -D"
            + ENFORCE_UNRAISED_PROPERTY
            + "=true): "
            + overlap
            + " in tx "
            + id(tx));
    return true;
  }

  /**
   * The un-raised opt-in: {@link #ENFORCE_UNRAISED_PROPERTY} is false when absent, so a {@link
   * LedgerValidator} nobody raises (and every other direct caller here) stays COUNT-ONLY without
   * an explicit owner flip. The raised paths (mempool admission/forge, the enforcing block
   * validator) do NOT read this — they share the default-ON kill-switch {@link
   * #killSwitchEnabled()}.
   */
  public static boolean enforcementConfigured() {
    return Boolean.getBoolean(ENFORCE_UNRAISED_PROPERTY);
  }

  /**
   * The shared kill-switch default for the RAISED paths: {@link #ENFORCE_PROPERTY} is true unless
   * explicitly set to {@code false}. Read by {@link Mempool} (admission/forge) and the node's
   * enforcing block validator, so the two raised postures can never drift apart again (P1).
   */
  public static boolean killSwitchEnabled() {
    String value = System.getProperty(ENFORCE_PROPERTY);
    return value == null || Boolean.parseBoolean(value);
  }

  /**
   * Whether the follow/block path counts (never rejects on) a script-purpose-plan failure.
   * L-DISJ-ENABLE (WS65, 2026-10-01, owner decision): true unless the process explicitly set {@link
   * #COUNT_PROPERTY} to {@code false}.
   */
  public static boolean countConfigured() {
    String value = System.getProperty(COUNT_PROPERTY);
    return value == null || Boolean.parseBoolean(value);
  }

  /**
   * "No protocol version supplied": the version-gated rules then bind (fail closed). Only the
   * unversioned overloads use it; every production caller passes the enacted major.
   */
  static final int PROTOCOL_MAJOR_UNKNOWN = -1;

  /**
   * {@link #enforce(Transaction, WitnessSet, Map, boolean, int)} with no protocol version, so the
   * version-gated rules bind. For fixtures that judge a transaction with no notion of version.
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce) {
    return enforce(tx, witnesses, utxo, enforce, PROTOCOL_MAJOR_UNKNOWN);
  }

  /**
   * Build and validate the plan only when the owner gate is enabled, as of the ENACTED protocol
   * major {@code protocolMajor}, which selects the version-gated rules (see {@link
   * #requireDisjointInputs}).
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor) {
    return enforce(tx, witnesses, utxo, enforce, protocolMajor, Set.of());
  }

  /**
   * {@link #enforce(Transaction, WitnessSet, Map, boolean, int)} for the top transaction of a
   * Dijkstra hierarchy, whose supplemental datums may also name {@code
   * extraSupplementalDatumHashes} (lowercase hex): see {@link #build(Transaction, WitnessSet, Map,
   * int, Set)}.
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes) {
    return enforce(
        tx, witnesses, utxo, enforce, protocolMajor, extraSupplementalDatumHashes, Set.of());
  }

  /**
   * {@link #enforce(Transaction, WitnessSet, Map, boolean, int, Set)} for a transaction with {@code
   * guards}: see {@link #build(Transaction, WitnessSet, Map, int, Set, Set)}.
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards) {
    return enforce(
        tx, witnesses, utxo, enforce, protocolMajor, extraSupplementalDatumHashes, guards, null);
  }

  /**
   * {@link #enforce(Transaction, WitnessSet, Map, boolean, int, Set, Set)} with the guards in
   * credential order: the plan covers the guarding script needs, so a guarded transaction keeps
   * full phase-1 redeemer/datum-set enforcement (PLT-3).
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards) {
    return enforce(
        tx,
        witnesses,
        utxo,
        enforce,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        List.of());
  }

  /**
   * {@link #enforce(Transaction, WitnessSet, Map, boolean, int, Set, Set, List)} where {@code
   * plutusV4WitnessScripts} are the judged transaction's key-8 PlutusV4 witness scripts (PLT6-1):
   * {@link WitnessSet} does not hold key 8, so the TX-10 tests count them through {@link
   * LedgerValidator#setPlutusV4WitnessScripts}, and the plan binds them as providers here.
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts) {
    return enforce(
        tx,
        witnesses,
        utxo,
        enforce,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        null);
  }

  /**
   * {@link #enforce(Transaction, WitnessSet, Map, boolean, int, Set, Set, List, Collection)} where
   * {@code hierarchyNativeScripts} are the native scripts the whole Dijkstra hierarchy provides by
   * hex script hash (DJK23-1 — {@code null} outside a hierarchy). See {@link #build(Transaction,
   * WitnessSet, Map, int, Set, Set, List, Collection, Map)}.
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts,
      Map<String, NativeScript> hierarchyNativeScripts) {
    return enforce(
        tx,
        witnesses,
        utxo,
        enforce,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        hierarchyNativeScripts,
        protocolMajor);
  }

  /**
   * The terminal {@code enforce}, with the judging era's major beside the enacted protocol major.
   * Era-indexed plan rules (the duplicate-certificate pointer index: first-equal pre-Conway, own
   * index from Conway) read {@code eraMajor}; rules upstream gates on the ledger version (the
   * disjoint reference inputs window) read {@code protocolMajor}. Live paths pass the birth-era
   * floor above the enacted major; every other overload passes {@code protocolMajor} for both,
   * preserving the legacy single-major behavior.
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts,
      Map<String, NativeScript> hierarchyNativeScripts,
      int eraMajor) {
    return enforce(
        tx,
        witnesses,
        utxo,
        enforce,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        hierarchyNativeScripts,
        eraMajor,
        null);
  }

  /**
   * The terminal {@code enforce} with an optional per-hierarchy {@link NativeScriptMemo} ({@code
   * null} outside a hierarchy, or from every caller that predates it): the level's native scripts
   * are then judged through the memo, so a script shared by the parent and its sub-transactions is
   * evaluated once per projected context, not once per level (see {@link NativeScriptMemo}).
   */
  public static Plan enforce(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      boolean enforce,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts,
      Map<String, NativeScript> hierarchyNativeScripts,
      int eraMajor,
      NativeScriptMemo nativeScriptMemo) {
    if (!enforce) {
      // CN11: the un-raised path builds no plan, but the disjointness disagreement is still counted.
      countDisjointDisagreement(tx, protocolMajor);
    }
    return enforce
        ? build(
            tx,
            witnesses,
            utxo,
            protocolMajor,
            extraSupplementalDatumHashes,
            guards,
            orderedGuards,
            plutusV4WitnessScripts,
            hierarchyNativeScripts,
            eraMajor,
            nativeScriptMemo)
        : null;
  }

  /** {@link #build(Transaction, WitnessSet, Map, int)} with no protocol version (fixtures). */
  public static Plan build(
      Transaction tx, WitnessSet witnesses, Map<Transaction.Input, UtxoEntry> utxo) {
    return build(tx, witnesses, utxo, PROTOCOL_MAJOR_UNKNOWN);
  }

  /** Build the exact plan, or throw the first deterministic phase-1 completeness failure. */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor) {
    return build(tx, witnesses, utxo, protocolMajor, Set.of());
  }

  /**
   * {@link #build(Transaction, WitnessSet, Map, int)} with {@code extraSupplementalDatumHashes}
   * (lowercase hex) added to the datum hashes a supplemental datum may name.
   *
   * <p>LF4 (rc-2026w41 step 7b): the top transaction of a Dijkstra hierarchy in non-legacy mode may
   * carry, as supplemental datums, the datum hashes of its sub-transactions' outputs and of the
   * outputs their reference inputs name: {@code getDijkstraSupplementalDataHashes} unions {@code
   * getBabbageSupplementalDataHashes} over the top body and every sub-transaction body
   * (cardano-ledger {@code 505fa722}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
   * UTxO.hs:201, 213-230}). The caller computes that union; an empty set is every earlier rule.
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes) {
    return build(tx, witnesses, utxo, protocolMajor, extraSupplementalDatumHashes, Set.of());
  }

  /**
   * {@link #build(Transaction, WitnessSet, Map, int, Set)} for a transaction with {@code guards}
   * (Dijkstra body key 14), which a needed native script's {@link NativeScript.RequireGuard} arm
   * reads (T14). Upstream evaluates a native script the same way for every script purpose: {@code
   * validateDijkstraNativeScript} with the judged transaction's {@code guardsTxBodyL}
   * (cardano-ledger {@code a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
   * Tx.hs:343-352}; {@code RequireGuard cred -> cred `OSet.member` guards}, {@code
   * Dijkstra/Scripts.hs:598}), so the plan reads the guards the witness rule reads ({@link
   * LedgerValidator#setGuards}). Empty for every Conway transaction.
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards) {
    return build(tx, witnesses, utxo, protocolMajor, extraSupplementalDatumHashes, guards, null);
  }

  /**
   * {@link #build(Transaction, WitnessSet, Map, int, Set, Set)} with the guards in credential order
   * ({@code orderedGuards}), so the plan also covers the guarding script needs ({@code
   * getDijkstraScriptsNeeded = getConwayScriptsNeeded <> guarding}, {@code Dijkstra/UTxO.hs}).
   * {@code null} (or empty) is every Conway transaction: no GUARD needs, exactly as before.
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards) {
    return build(
        tx,
        witnesses,
        utxo,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        List.of());
  }

  /**
   * {@link #build(Transaction, WitnessSet, Map, int, Set, Set, List)} where {@code
   * plutusV4WitnessScripts} are the judged transaction's key-8 PlutusV4 witness scripts (PLT6-1).
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts) {
    return build(
        tx,
        witnesses,
        utxo,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        null);
  }

  /**
   * {@link #build(Transaction, WitnessSet, Map, int, Set, Set, List, Collection)} for one level of
   * a Dijkstra hierarchy, where {@code hierarchyNativeScripts} are the native scripts the whole
   * hierarchy provides by hex script hash (DJK23-1 — {@code null} outside a hierarchy).
   *
   * <p>On a hierarchy level the missing- and extraneous-script tests are one equality over every
   * level ({@code Utxow.hs:252-277}), judged by {@code requireHierarchyScriptWitnesses} — so the
   * per-level extraneous-witness test is skipped, and a needed native script the level itself does
   * not witness falls back to the hierarchy-wide map (evaluated on this level, against its own
   * signers and validity interval, per {@code Utxow.hs:260}).
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts,
      Map<String, NativeScript> hierarchyNativeScripts) {
    return build(
        tx,
        witnesses,
        utxo,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        hierarchyNativeScripts,
        protocolMajor);
  }

  /**
   * The terminal {@code build}, with the judging era's major beside the enacted protocol major (see
   * the terminal {@code enforce}): the duplicate-certificate pointer index reads {@code eraMajor}
   * (first-equal pre-Conway per {@code Alonzo/UTxO.hs}, own index from Conway per {@code
   * Conway/UTxO.hs}), the disjoint reference inputs window reads {@code protocolMajor}.
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts,
      Map<String, NativeScript> hierarchyNativeScripts,
      int eraMajor) {
    return build(
        tx,
        witnesses,
        utxo,
        protocolMajor,
        extraSupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        hierarchyNativeScripts,
        eraMajor,
        null);
  }

  /**
   * The terminal {@code build} with an optional per-hierarchy {@link NativeScriptMemo} ({@code
   * null} = no cross-level cache): native verdicts are then memoized across the levels that share
   * the memo, projected onto the inputs each script actually reads (see {@link NativeScriptMemo}).
   * With no memo, this build still evaluates each needed native script at most once per level:
   * the verdicts below are deduplicated by script hash within the build, whose signers and
   * validity interval are fixed — a script needed by many purposes of one level (320 spending
   * inputs locked by one shared script, say) was previously evaluated once per need.
   */
  public static Plan build(
      Transaction tx,
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor,
      Set<String> extraSupplementalDatumHashes,
      Set<Credential> guards,
      List<Credential> orderedGuards,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts,
      Map<String, NativeScript> hierarchyNativeScripts,
      int eraMajor,
      NativeScriptMemo nativeScriptMemo) {
    requireDisjointInputs(tx, protocolMajor);

    // WS74-B: every pass below reads only the read set, so resolve it once (see readSet) instead
    // of once per pass. `utxo` is not read again in this method.
    List<Transaction.Input> readInputs = utxo == null ? List.of() : tx.readInputs();
    Map<Transaction.Input, UtxoEntry> resolved = readSet(readInputs, utxo);
    LinkedHashMap<String, Provider> supplied =
        suppliedScripts(witnesses, resolved, readInputs, plutusV4WitnessScripts);
    Set<String> referenceHashes = referenceScriptHashes(resolved, readInputs);
    List<Need> needs = scriptNeeds(tx, resolved, orderedGuards, eraMajor);
    Set<String> neededHashes = new LinkedHashSet<>();
    for (Need need : needs) {
      neededHashes.add(HEX.formatHex(need.hash()));
    }

    Set<BytesKey> signers = Witnessing.presentKeyHashes(witnesses);
    // L5 (HC41): UTXOW's script tests in upstream's order, each reporting its whole set, ahead of
    // every datum/redeemer test below — validateFailedBabbageScripts, then babbageMissingScripts'
    // extraneous and missing halves (cardano-ledger a8202cd7f3 Babbage/Rules/Utxow.hs:364-369,
    // :215-219), then missingRequiredDatums and hasExactSetOfRedeemers (:372-376).
    Set<String> failingNative = new TreeSet<>();
    Set<String> missingScripts = new TreeSet<>();
    // Dedup by script hash within this build (its signers/interval/guards are fixed): a script
    // needed N times at this level is evaluated once here, and — through the memo when one is
    // wired — once per projected context across the whole hierarchy. providerFor is deterministic
    // per hash within a build, so the deduplicated verdict is the per-need verdict.
    Map<String, Boolean> nativeVerdicts = nativeScriptMemo == null ? new HashMap<>() : null;
    for (Need need : needs) {
      String hash = HEX.formatHex(need.hash());
      Provider provider = providerFor(hash, need, supplied, hierarchyNativeScripts);
      if (provider == null) {
        missingScripts.add(hash);
      } else if (!provider.isPlutus()) {
        boolean satisfied;
        if (nativeScriptMemo != null) {
          satisfied =
              nativeScriptMemo.satisfied(
                  hash,
                  provider.nativeScript(),
                  signers,
                  tx.validityInterval().start(),
                  tx.validityInterval().end(),
                  guards);
        } else {
          satisfied =
              nativeVerdicts.computeIfAbsent(
                  hash,
                  h ->
                      provider
                          .nativeScript()
                          .satisfiedBytes(
                              signers,
                              tx.validityInterval().start(),
                              tx.validityInterval().end(),
                              guards));
        }
        if (!satisfied) {
          failingNative.add(hash);
        }
      }
    }
    if (!failingNative.isEmpty()) {
      throw new ValidationException(
          "native script not satisfied " + failingNative + " in tx " + id(tx),
          new ConwayApplyTxErr.FailingNativeScripts(
              failingNative.stream().map(HEX::parseHex).toList()));
    }
    // DJK23-1: on a hierarchy level the extraneous-script test is the hierarchy-wide equality in
    // requireHierarchyScriptWitnesses, so the per-level loops are skipped (a script another level
    // provides is not extraneous here, and a script this level needs may live on another level).
    if (hierarchyNativeScripts == null) {
      Set<String> extraneous = new TreeSet<>();
      for (Provider provider : supplied.values()) {
        if (provider.source() == ProviderSource.WITNESS
            && isExtraneousWitness(provider.hash(), neededHashes, referenceHashes)) {
          extraneous.add(HEX.formatHex(provider.hash()));
        }
      }
      if (!extraneous.isEmpty()) {
        throw new ValidationException(
            "extraneous script witness(es) " + extraneous,
            new ConwayApplyTxErr.ExtraneousScripts(
                extraneous.stream().map(HEX::parseHex).toList()));
      }
    }
    if (!missingScripts.isEmpty()) {
      throw new ValidationException(
          "missing script(s) " + missingScripts + " in tx " + id(tx),
          new ConwayApplyTxErr.MissingScripts(missingScripts.stream().map(HEX::parseHex).toList()));
    }

    Map<Pointer, WitnessSet.Redeemer> redeemers = new LinkedHashMap<>();
    for (WitnessSet.Redeemer redeemer : witnesses.redeemers()) {
      // Upstream decodes the redeemers into a Map with Map.fromList, so a repeated pointer is
      // collapsed and the LAST copy wins (cardano-ledger a8202cd7f3, Alonzo/TxWits.hs:552-583).
      // ConwayTx.decodeRedeemers already folds the wire form that way; this keeps the plan total
      // for a programmatically built WitnessSet as well, instead of rejecting.
      redeemers.put(new Pointer(redeemer.tag(), redeemer.index()), redeemer);
    }

    Map<String, byte[]> datumsByHash = HashMap.newHashMap(witnesses.plutusDatums().size());
    for (byte[] datum : witnesses.plutusDatums()) {
      datumsByHash.putIfAbsent(HEX.formatHex(Blake2b.hash256(datum)), datum);
    }
    Set<String> datumHashes = datumsByHash.keySet();
    Set<String> allowedDatumHashes = allowedDatumHashes(tx, resolved);
    allowedDatumHashes.addAll(extraSupplementalDatumHashes);
    List<Purpose> purposes = new ArrayList<>(needs.size());
    Set<Pointer> consumedRedeemers = new HashSet<>();
    // CN102/CN103/CN105: Alonzo/Babbage UTXOW judges, in order, missingRequiredDatums
    // (UnspendableUTxONoDatumHash, MissingRequiredDatums, NotAllowedSupplementalDatums) and then
    // hasExactSetOfRedeemers, which reports ExtraRedeemers first and then MissingRedeemers
    // (Babbage/Rules/Utxow.hs:372-376; Alonzo/Rules/Utxow.hs:216-253 and :271-274, sequenceA_).
    // So each need is judged without aborting, and the failures are raised after the loop, each
    // carrying its whole set (the reference collects every offender, not the first).
    List<Transaction.Input> noDatumInputs = new ArrayList<>();
    List<ConwayApplyTxErr.SpendRedeemer> missingRedeemers = new ArrayList<>();
    String firstMissingRedeemerText = null;
    ValidationException firstMissingDatum = null;

    for (Need need : needs) {
      String hash = HEX.formatHex(need.hash());
      // Resolved by the pre-pass above, which refused a missing or failing script already.
      Provider provider = providerFor(hash, need, supplied, hierarchyNativeScripts);
      WitnessSet.Redeemer redeemer = null;
      byte[] spendingDatum = null;
      if (provider.isPlutus()) {
        redeemer = redeemers.get(need.pointer());
        if (redeemer == null) {
          if (firstMissingRedeemerText == null) {
            firstMissingRedeemerText =
                "missing redeemer " + need.pointer() + " for script " + hash + " in tx " + id(tx);
          }
          missingRedeemers.add(
              PlutusPurposeItems.missing(
                  tx, need.pointer().tag(), need.pointer().index(), need.hash(), need.input()));
        } else {
          consumedRedeemers.add(need.pointer());
        }
        if (need.pointer().tag() == WitnessSet.Redeemer.Tag.SPEND) {
          UtxoEntry spent =
              need.input() == null || resolved == null ? null : resolved.get(need.input());
          Transaction.Output.OutputDatum datum = spent == null ? null : spent.datum();
          if (datum == null || (datum.inline() == null && datum.hash() == null)) {
            // CIP-69: from PlutusV3 a spending datum is optional. Upstream flags a datum-less
            // input only for `lang < PlutusV3` (cardano-ledger a8202cd7f3, Alonzo/UTxO.hs:269-273,
            // getInputDataHashesTxBody -> UnspendableUTxONoDatumHash). V3 binds no datum here;
            // its ScriptInfo carries Nothing.
            if (provider.plutus().language().compareTo(WitnessSet.PlutusScript.Language.V3) < 0) {
              noDatumInputs.add(need.input());
            }
          } else if (datum.inline() != null) {
            spendingDatum = datum.inline();
          } else if (datum.hash() != null) {
            String required = HEX.formatHex(datum.hash());
            allowedDatumHashes.add(required);
            if (!datumHashes.contains(required)) {
              if (firstMissingDatum == null) {
                firstMissingDatum =
                    new ValidationException(
                        "missing required datum "
                            + required
                            + " for "
                            + need.pointer()
                            + " in tx "
                            + id(tx),
                        new ConwayApplyTxErr.MissingRequiredDatums(
                            List.of(datum.hash()),
                            datumHashes.stream().map(HEX::parseHex).toList()));
              }
            } else {
              spendingDatum = datumsByHash.get(required);
            }
          }
        }
      }
      purposes.add(
          new Purpose(
              need.pointer().tag(),
              need.pointer().index(),
              need.hash(),
              provider,
              redeemer,
              spendingDatum));
    }

    if (!noDatumInputs.isEmpty()) {
      // CN102: UnspendableUTxONoDatumHash (UTXOW Sum 14, NonEmptySet TxIn) — every datum-less
      // PlutusV1/V2 spending input, ahead of the other datum and redeemer failures.
      throw new ValidationException(
          "missing spending datum for " + noDatumInputs.get(0) + " in tx " + id(tx),
          new ConwayApplyTxErr.UnspendableUtxoNoDatumHash(noDatumInputs));
    }
    if (firstMissingDatum != null) {
      throw firstMissingDatum;
    }

    List<Pointer> extraRedeemers =
        redeemers.keySet().stream()
            .filter(pointer -> !consumedRedeemers.contains(pointer))
            .toList();
    if (!extraRedeemers.isEmpty()) {
      ValidationException extra =
          new ValidationException(
              "extraneous redeemer pointer(s) " + extraRedeemers + " in tx " + id(tx),
              new ConwayApplyTxErr.ExtraneousRedeemers(
                  extraRedeemers.stream()
                      .map(
                          p ->
                              new ConwayApplyTxErr.RedeemerPointer(
                                  p.tag().ordinal(), Integer.toUnsignedLong(p.index())))
                      .toList()));
      // CN105: sequenceA_ reports ExtraRedeemers (Sum 15) first and MissingRedeemers (Sum 10)
      // second; the first failure stays the primary, the second is carried beside it.
      throw missingRedeemers.isEmpty()
          ? extra
          : extra.withAdditionalStructuredErrors(
              List.of(new ConwayApplyTxErr.MissingRedeemers(missingRedeemers)));
    }
    if (!missingRedeemers.isEmpty()) {
      // CN89/CN103: MissingRedeemers (UTXOW Sum 10) carries (PlutusPurpose AsItem, ScriptHash) for
      // every purpose, and the whole missing set.
      throw new ValidationException(
          firstMissingRedeemerText, new ConwayApplyTxErr.MissingRedeemers(missingRedeemers));
    }

    List<String> extraDatums =
        datumHashes.stream().filter(hash -> !allowedDatumHashes.contains(hash)).sorted().toList();
    if (!extraDatums.isEmpty()) {
      throw new ValidationException(
          "supplemental datum(s) not allowed " + extraDatums + " in tx " + id(tx),
          new ConwayApplyTxErr.NotAllowedSupplementalDatums(
              extraDatums.stream().map(HEX::parseHex).toList(),
              allowedDatumHashes.stream().sorted().map(HEX::parseHex).toList()));
    }
    deferPlutusV4Runs(tx, purposes);
    return new Plan(purposes);
  }

  /**
   * X50: a PlutusV4 script (a type-4 reference script of Dijkstra data) is a provider like any
   * Plutus script, found and bound above: the Dijkstra ledger takes the reference scripts of the
   * read set, of any language, as provided (cardano-ledger {@code a8202cd7f3}, {@code
   * Babbage/UTxO.hs:143-166}; {@code Dijkstra/Rules/Utxow.hs:276-277}, {@code
   * Babbage/Rules/Utxow.hs:215-223}). The purpose it serves then runs it in phase 2 ({@code
   * Dijkstra/TxInfo.hs:296-306}), which bean does not do yet (Plutus V4 steps L2-L4 build its
   * ScriptContext). So, once every phase-1 rule above has passed, such a transaction is deferred
   * with that reason instead of judged: no ledger failure stands for a script bean has not run (no
   * structured error), and an enforcing caller does not take it. A V4 reference script no purpose
   * needs is only present and defers nothing.
   */
  private static void deferPlutusV4Runs(Transaction tx, List<Purpose> purposes) {
    // PLT6-1: from the first Leios generation on, Dijkstra phase 2 judges the V4 runs itself, so
    // the phase-1 plan no longer defers them. This tree knows no W41 constant (only NONE,
    // W42), and W41 is the first Leios generation: any armed generation is at least it. NONE keeps
    // the deferral, so Regression_x50_v4_reference_script_is_a_provider keeps passing.
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      return;
    }
    for (Purpose purpose : purposes) {
      // PLT-3: guarding purposes are exempt. Only the Dijkstra phase-2 path judges them
      // (DijkstraPhase2 builds V4 guard ScriptContexts from rc-2026w41 on), so deferring them
      // here would refuse every guarded V4 transaction at phase 1 instead of judging it.
      if (purpose.tag() == WitnessSet.Redeemer.Tag.GUARD) {
        continue;
      }
      if (purpose.isPlutus()
          && purpose.provider().plutus().language() == WitnessSet.PlutusScript.Language.V4) {
        throw new ValidationException(
            "Plutus V4 evaluation not yet validated (deferred): PlutusV4 script "
                + HEX.formatHex(purpose.scriptHash())
                + " must run for "
                + new Pointer(purpose.tag(), purpose.index())
                + " in tx "
                + id(tx)
                + " (Plutus V4 steps L2-L4)");
      }
    }
  }

  /**
   * WS74-B: the entries of the transaction's read set ({@link Transaction#readInputs()}, spending
   * then reference inputs), each looked up in {@code utxo} exactly once; an absent entry is absent
   * here too. Null when {@code utxo} is null (no UTxO: the passes skip it, as before).
   *
   * <p>The plan reads nothing else: script needs and spending datums come from the spending inputs,
   * supplemental datums from the reference inputs, supplied reference scripts from both — and it
   * read every one of these keys before, once per pass (up to five lookups of one input; at
   * admission each one that is not a mempool-chained output falls through to the live tip UTxO).
   * One lookup per key, from the same view with no mutation in between, gives every pass exactly
   * the entry it read before, overlay semantics included: a mempool-chained output is visible and a
   * base entry a held transaction spent is not. Measured with {@link AdmissionCostProbe} on the I6
   * at-cap scenario ({@code Regression_ws74b_admission_cost_split}): the plan phase of a one-input
   * candidate went from 3 base lookups to 1.
   */
  private static Map<Transaction.Input, UtxoEntry> readSet(
      List<Transaction.Input> read, Map<Transaction.Input, UtxoEntry> utxo) {
    if (utxo == null) {
      return null;
    }
    Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>(read.size() * 2);
    for (Transaction.Input input : read) {
      UtxoEntry entry = utxo.get(input);
      if (entry != null) {
        resolved.put(input, entry);
      }
    }
    return resolved;
  }

  private record Pointer(WitnessSet.Redeemer.Tag tag, int index) {}

  private record Need(Pointer pointer, byte[] hash, Transaction.Input input) {}

  /** One script need: the purpose's redeemer pointer and the hash of the script it needs. */
  public record ScriptNeed(WitnessSet.Redeemer.Tag tag, int index, byte[] hash) {
    public ScriptNeed {
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /**
   * The script needs of {@code tx} as this plan computes them — upstream {@code
   * getConwayScriptsNeeded} — in the plan's order: spending, withdrawing, certifying, minting,
   * voting, proposing. Dijkstra phase 2 reads them for a Dijkstra body's Conway projection and adds
   * the guarding needs ({@code getDijkstraScriptsNeeded = getConwayScriptsNeeded <> guarding},
   * cardano-ledger {@code 505fa722} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
   * UTxO.hs:188-199}).
   */
  public static List<ScriptNeed> scriptsNeeded(
      Transaction tx, Map<Transaction.Input, UtxoEntry> utxo) {
    return scriptsNeeded(tx, utxo, -1);
  }

  /**
   * The script needs of {@code tx} at judging-era major {@code eraMajor}: the duplicate certificate
   * pointer is first-equal pre-Conway, the certificate's own index from Conway ({@code
   * Conway/UTxO.hs} zips positions). Callers pass the birth-era floor above the enacted major
   * ({@link LedgerValidator} does); a negative (unknown) version keeps the Conway indexing (no
   * pre-Conway duplicate folding).
   */
  public static List<ScriptNeed> scriptsNeeded(
      Transaction tx, Map<Transaction.Input, UtxoEntry> utxo, int eraMajor) {
    List<ScriptNeed> out = new ArrayList<>();
    for (Need need : scriptNeeds(tx, utxo, null, eraMajor)) {
      out.add(new ScriptNeed(need.pointer().tag(), need.pointer().index(), need.hash()));
    }
    return List.copyOf(out);
  }

  /**
   * L-DISJ: UTXO {@code BabbageNonDisjointRefInputs}. Spending and reference inputs must be
   * disjoint, but only at protocol majors 9 and 10. cardano-ledger {@code a8202cd7f3}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:222-229} {@code disjointRefInputs}:
   *
   * <pre>{@code when (pvMajor pp > eraProtVerHigh @BabbageEra && pvMajor pp < natVersion @11)
   *   (failureOnNonEmpty (inputs `Set.intersection` refInputs) BabbageNonDisjointRefInputs)}</pre>
   *
   * <p>{@code eraProtVerHigh @BabbageEra} is 8. So the rule is off in Babbage itself, on at Conway
   * PV9-10, and off again from PV11. Conway's UTXO reaches it through Babbage's; Dijkstra's UTXO
   * does not call it at all. Collateral is in neither set: no upstream rule rejects a collateral
   * input that is also spent or referenced, so this check must not invent one. That would be a
   * false reject once the owner gate is on. A negative {@code protocolMajor} (unknown) binds.
   */
  public static void requireDisjointInputsFor(Transaction tx, int protocolMajor) {
    requireDisjointInputs(tx, protocolMajor);
  }

  private static void requireDisjointInputs(Transaction tx, int protocolMajor) {
    Set<Transaction.Input> overlap = disjointOverlap(tx, protocolMajor);
    if (!overlap.isEmpty()) {
      DISJOINT_DISAGREEMENTS.increment(); // CN11: counted whether the plan is enforced or not
      throw new ValidationException(
          "input sets overlap (spending/reference): " + overlap + " in tx " + id(tx),
          new ConwayApplyTxErr.BabbageNonDisjointRefInputs(List.copyOf(overlap)));
    }
  }

  /** The spending/reference overlap that {@code disjointRefInputs} rejects; empty if none binds. */
  private static Set<Transaction.Input> disjointOverlap(Transaction tx, int protocolMajor) {
    if (!disjointRefInputsBinds(protocolMajor) || tx.referenceInputs().isEmpty()) {
      return Set.of();
    }
    Set<Transaction.Input> overlap = new LinkedHashSet<>(tx.inputs());
    overlap.retainAll(new HashSet<>(tx.referenceInputs()));
    return overlap;
  }

  /** The {@code disjointRefInputs} window, {@code 8 < pv < 11}; an unknown (negative) pv binds. */
  static boolean disjointRefInputsBinds(int protocolMajor) {
    return protocolMajor < 0 || (protocolMajor > 8 && protocolMajor < 11);
  }

  private static LinkedHashMap<String, Provider> suppliedScripts(
      WitnessSet witnesses,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<Transaction.Input> readInputs,
      Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts) {
    LinkedHashMap<String, Provider> supplied = new LinkedHashMap<>();
    for (WitnessSet.NativeScriptWitness nativeWitness : witnesses.nativeScripts()) {
      byte[] hash = nativeWitness.scriptHash();
      supplied.putIfAbsent(
          HEX.formatHex(hash),
          new Provider(ProviderSource.WITNESS, null, nativeWitness.script(), hash));
    }
    for (WitnessSet.PlutusScript script : plutusWitnesses(witnesses, plutusV4WitnessScripts)) {
      byte[] hash = script.scriptHash();
      supplied.putIfAbsent(
          HEX.formatHex(hash), new Provider(ProviderSource.WITNESS, script, null, hash));
    }
    if (utxo != null) {
      for (Transaction.Input input : readInputs) {
        UtxoEntry entry = utxo.get(input);
        if (entry == null) {
          continue;
        }
        if (entry.referenceNativeScript() != null) {
          WitnessSet.NativeScriptWitness nativeScript = entry.referenceNativeScript();
          byte[] hash = nativeScript.scriptHash();
          supplied.putIfAbsent(
              HEX.formatHex(hash),
              new Provider(ProviderSource.REFERENCE, null, nativeScript.script(), hash));
        }
        if (entry.referenceScript() != null) {
          WitnessSet.PlutusScript script = entry.referenceScript();
          // Prefer the entry's precomputed hash over re-running Blake2b-224 (identical bytes).
          byte[] hash =
              entry.referenceScriptHash() != null
                  ? entry.referenceScriptHash()
                  : script.scriptHash();
          supplied.putIfAbsent(
              HEX.formatHex(hash), new Provider(ProviderSource.REFERENCE, script, null, hash));
        }
      }
    }
    return supplied;
  }

  private static List<WitnessSet.PlutusScript> plutusWitnesses(
      WitnessSet witnesses, Collection<WitnessSet.PlutusScript> plutusV4WitnessScripts) {
    List<WitnessSet.PlutusScript> scripts = new ArrayList<>();
    scripts.addAll(witnesses.plutusV1Scripts());
    scripts.addAll(witnesses.plutusV2Scripts());
    scripts.addAll(witnesses.plutusV3Scripts());
    if (plutusV4WitnessScripts != null) {
      scripts.addAll(plutusV4WitnessScripts);
    }
    return scripts;
  }

  private static Set<String> referenceScriptHashes(
      Map<Transaction.Input, UtxoEntry> utxo, List<Transaction.Input> readInputs) {
    Set<String> hashes = new HashSet<>();
    if (utxo == null) {
      return hashes;
    }
    for (Transaction.Input input : readInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry != null && entry.referenceScriptHash() != null) {
        hashes.add(HEX.formatHex(entry.referenceScriptHash()));
      }
    }
    return hashes;
  }

  private static boolean isExtraneousWitness(
      byte[] hash, Set<String> needed, Set<String> referenceHashes) {
    String encoded = HEX.formatHex(hash);
    // Babbage UTXOW requires received witnesses == needed hashes - reference hashes. A matching
    // reference makes a duplicate witness extraneous; it is not an alternative second provider.
    return !needed.contains(encoded) || referenceHashes.contains(encoded);
  }

  /**
   * The provider of a needed script: supplied (witness or reference), else — DJK23-1 — a native
   * script another hierarchy level provides (evaluated on this level, against its own signers and
   * validity interval). Null when none provides it.
   */
  private static Provider providerFor(
      String hash,
      Need need,
      Map<String, Provider> supplied,
      Map<String, NativeScript> hierarchyNativeScripts) {
    Provider provider = supplied.get(hash);
    if (provider == null && hierarchyNativeScripts != null) {
      NativeScript hierarchyScript = hierarchyNativeScripts.get(hash);
      if (hierarchyScript != null) {
        provider = new Provider(ProviderSource.WITNESS, null, hierarchyScript, need.hash());
      }
    }
    return provider;
  }

  private static List<Need> scriptNeeds(
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<Credential> orderedGuards,
      int eraMajor) {
    List<Need> needs = new ArrayList<>();
    List<Transaction.Input> inputs = ScriptContextBuilder.sortedInputs(tx.inputs());
    for (int i = 0; i < inputs.size(); i++) {
      Transaction.Input input = inputs.get(i);
      UtxoEntry entry = utxo == null ? null : utxo.get(input);
      Credential credential = entry == null ? null : entry.paymentCredential();
      if (credential != null && credential.isScript()) {
        needs.add(
            new Need(new Pointer(WitnessSet.Redeemer.Tag.SPEND, i), credential.hash(), input));
      }
    }

    // PLT6-3: withdrawals come second, immediately after spending, before certifying and
    // minting: SPEND -> REWARD -> CERT -> MINT -> VOTE -> PROPOSE -> GUARD, matching
    // getConwayScriptsNeeded (Conway/UTxO.hs:67-73) and getDijkstraScriptsNeeded
    // (Dijkstra/UTxO.hs:191-198). rdptr indexes the Withdrawals Map; ScriptContextBuilder owns the
    // exact RewardAccount Ord.
    List<Credential> withdrawals = ScriptContextBuilder.sortedWithdrawalCredentials(tx);
    for (int i = 0; i < withdrawals.size(); i++) {
      Credential credential = withdrawals.get(i);
      if (credential.isScript()) {
        needs.add(
            new Need(new Pointer(WitnessSet.Redeemer.Tag.REWARD, i), credential.hash(), null));
      }
    }

    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      Credential credential = certScriptCredential(certs.get(i));
      if (credential != null && credential.isScript()) {
        // PLT37-2: on pre-Conway ledgers upstream's shelleyRedeemerPointer indexes a duplicate
        // certificate by its FIRST equal entry (Map.fromList over zip [0..],
        // Alonzo/UTxO.hs:324-361); from Conway the pointer is the certificate's own index
        // (Conway/UTxO.hs getConwayScriptsNeeded zips positions). The judging era decides: on a
        // Conway-born chain at major 8 duplicates carry their own index.
        int index = i;
        if (eraMajor > 0 && eraMajor < 9) {
          for (int j = 0; j < i; j++) {
            if (certEquals(certs.get(j), certs.get(i))) {
              index = j;
              break;
            }
          }
        }
        needs.add(
            new Need(new Pointer(WitnessSet.Redeemer.Tag.CERT, index), credential.hash(), null));
      }
    }

    // Cardano.Ledger.Alonzo.Tx.rdptr indexes the minted ScriptHash Set. Consume the same shared
    // order that ScriptContextBuilder uses instead of reconstructing it here.
    List<byte[]> policies = ScriptContextBuilder.sortedMintPolicies(tx);
    for (int i = 0; i < policies.size(); i++) {
      needs.add(new Need(new Pointer(WitnessSet.Redeemer.Tag.MINT, i), policies.get(i), null));
    }

    List<Governance.Voter> voters = ScriptContextBuilder.sortedVoters(tx);
    for (int i = 0; i < voters.size(); i++) {
      Governance.Voter voter = voters.get(i);
      if (voterIsScript(voter)) {
        needs.add(new Need(new Pointer(WitnessSet.Redeemer.Tag.VOTE, i), voter.hash(), null));
      }
    }

    List<Governance.ProposalProcedure> proposals = tx.governanceProposals();
    for (int i = 0; i < proposals.size(); i++) {
      byte[] hash = proposalGuardrailHash(proposals.get(i));
      if (hash != null) {
        needs.add(new Need(new Pointer(WitnessSet.Redeemer.Tag.PROPOSE, i), hash, null));
      }
    }

    // PLT-3: the guarding needs (getDijkstraScriptsNeeded = getConwayScriptsNeeded <>
    // guarding, Dijkstra/UTxO.hs:188-199): one GUARD need per script-hash guard, indexed by
    // the credential's position with key-hash guards counted — the same index
    // dijkstraRedeemerPointerInverse assigns GUARD redeemers (DijkstraPhase2 reads the same
    // order). A key-hash guard is a required signer, not a script need. Null (every Conway
    // transaction) adds nothing.
    if (orderedGuards != null) {
      for (int ix = 0; ix < orderedGuards.size(); ix++) {
        Credential guard = orderedGuards.get(ix);
        if (guard != null && guard.isScript()) {
          needs.add(new Need(new Pointer(WitnessSet.Redeemer.Tag.GUARD, ix), guard.hash(), null));
        }
      }
    }
    return needs;
  }

  /**
   * Structural certificate equality for the pre-Conway duplicate fold (PLT37-2): two certificates
   * are equal when every modelled field is equal, with {@code byte[]} fields compared by content.
   * Records alone would compare arrays by reference; historical duplicate certificates decoded from
   * the same bytes would then never fold.
   */
  static boolean certEquals(Cert x, Cert y) {
    if (x.getClass() != y.getClass()) {
      return false;
    }
    return switch (x) {
      case Cert.RegStaking r -> {
        Cert.RegStaking o = (Cert.RegStaking) y;
        yield credentialEquals(r.stake(), o.stake()) && r.deposit().equals(o.deposit());
      }
      case Cert.UnRegStaking u -> {
        Cert.UnRegStaking o = (Cert.UnRegStaking) y;
        yield credentialEquals(u.stake(), o.stake()) && u.refund().equals(o.refund());
      }
      case Cert.DelegStaking d -> {
        Cert.DelegStaking o = (Cert.DelegStaking) y;
        yield credentialEquals(d.stake(), o.stake())
            && delegateeEquals(d.delegatee(), o.delegatee());
      }
      case Cert.RegDeleg r -> {
        Cert.RegDeleg o = (Cert.RegDeleg) y;
        yield credentialEquals(r.stake(), o.stake())
            && delegateeEquals(r.delegatee(), o.delegatee())
            && r.deposit() == o.deposit();
      }
      case Cert.RegDRep r -> {
        Cert.RegDRep o = (Cert.RegDRep) y;
        yield credentialEquals(r.drep(), o.drep())
            && r.deposit() == o.deposit()
            && r.anchor().equals(o.anchor());
      }
      case Cert.UpdateDRep u -> {
        Cert.UpdateDRep o = (Cert.UpdateDRep) y;
        yield credentialEquals(u.drep(), o.drep()) && u.anchor().equals(o.anchor());
      }
      case Cert.UnRegDRep u -> {
        Cert.UnRegDRep o = (Cert.UnRegDRep) y;
        yield credentialEquals(u.drep(), o.drep()) && u.refund() == o.refund();
      }
      case Cert.PoolRegister p -> {
        Cert.PoolRegister o = (Cert.PoolRegister) y;
        yield Arrays.equals(p.poolId(), o.poolId())
            && Arrays.equals(p.vrfKeyHash(), o.vrfKeyHash())
            && metadataEquals(p.metadata(), o.metadata())
            && p.pledge() == o.pledge()
            && p.cost() == o.cost()
            && Double.compare(p.margin(), o.margin()) == 0
            && Arrays.equals(p.rewardAccount(), o.rewardAccount())
            && ownersEquals(p.owners(), o.owners())
            && p.relays().equals(o.relays())
            // marginExact is null on bean-built (non-decoded) registrations.
            && java.util.Objects.equals(p.marginExact(), o.marginExact())
            && relaysEquals(p.wireRelays(), o.wireRelays())
            && leiosSlotEquals(p.leiosKeySlot(), o.leiosKeySlot());
      }
      case Cert.PoolRetire p -> {
        Cert.PoolRetire o = (Cert.PoolRetire) y;
        yield Arrays.equals(p.poolId(), o.poolId()) && p.epoch() == o.epoch();
      }
      case Cert.AuthHotCommittee a -> {
        Cert.AuthHotCommittee o = (Cert.AuthHotCommittee) y;
        yield credentialEquals(a.cold(), o.cold()) && credentialEquals(a.hot(), o.hot());
      }
      case Cert.ResignColdCommittee r -> {
        Cert.ResignColdCommittee o = (Cert.ResignColdCommittee) y;
        yield credentialEquals(r.cold(), o.cold()) && r.anchor().equals(o.anchor());
      }
      case Cert.LeiosKeyRegister k -> {
        Cert.LeiosKeyRegister o = (Cert.LeiosKeyRegister) y;
        yield Arrays.equals(k.poolId(), o.poolId())
            && Arrays.equals(k.blsPubKey(), o.blsPubKey())
            && Arrays.equals(k.blsPop(), o.blsPop());
      }
      // Unit-like historical certificates: equal whenever the variant matches.
      case Cert.GenesisDelegCert ignored -> true;
      case Cert.MirCert ignored -> true;
    };
  }

  private static boolean credentialEquals(Credential a, Credential b) {
    return a.isScript() == b.isScript() && Arrays.equals(a.hash(), b.hash());
  }

  private static boolean delegateeEquals(Cert.Delegatee a, Cert.Delegatee b) {
    if (a.getClass() != b.getClass()) {
      return false;
    }
    return switch (a) {
      case Cert.Delegatee.Stake s -> Arrays.equals(s.poolId(), ((Cert.Delegatee.Stake) b).poolId());
      case Cert.Delegatee.Vote v -> drepEquals(v.drep(), ((Cert.Delegatee.Vote) b).drep());
      case Cert.Delegatee.StakeVote sv -> {
        Cert.Delegatee.StakeVote o = (Cert.Delegatee.StakeVote) b;
        yield Arrays.equals(sv.poolId(), o.poolId()) && drepEquals(sv.drep(), o.drep());
      }
    };
  }

  private static boolean drepEquals(Cert.DRep a, Cert.DRep b) {
    if (a.getClass() != b.getClass()) {
      return false;
    }
    return switch (a) {
      case Cert.DRep.Cred c -> credentialEquals(c.credential(), ((Cert.DRep.Cred) b).credential());
      case Cert.DRep.AlwaysAbstain ignored -> true;
      case Cert.DRep.AlwaysNoConfidence ignored -> true;
    };
  }

  private static boolean metadataEquals(
      Cert.PoolRegister.MetadataRef a, Cert.PoolRegister.MetadataRef b) {
    if (a == null || b == null) {
      return a == null && b == null;
    }
    return a.url().equals(b.url()) && Arrays.equals(a.hash(), b.hash());
  }

  private static boolean ownersEquals(List<byte[]> a, List<byte[]> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean relaysEquals(List<Cert.PoolRelay> a, List<Cert.PoolRelay> b) {
    if (a == null || b == null) {
      return a == null && b == null;
    }
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!relayEquals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean relayEquals(Cert.PoolRelay a, Cert.PoolRelay b) {
    if (a.getClass() != b.getClass()) {
      return false;
    }
    return switch (a) {
      case Cert.PoolRelay.SingleHostAddr s -> {
        Cert.PoolRelay.SingleHostAddr o = (Cert.PoolRelay.SingleHostAddr) b;
        yield s.port().equals(o.port())
            && Arrays.equals(s.ipv4(), o.ipv4())
            && Arrays.equals(s.ipv6(), o.ipv6());
      }
      case Cert.PoolRelay.SingleHostName s ->
          s.port().equals(((Cert.PoolRelay.SingleHostName) b).port())
              && s.dnsName().equals(((Cert.PoolRelay.SingleHostName) b).dnsName());
      case Cert.PoolRelay.MultiHostName m ->
          m.dnsName().equals(((Cert.PoolRelay.MultiHostName) b).dnsName());
    };
  }

  private static boolean leiosSlotEquals(
      java.util.Optional<byte[]> a, java.util.Optional<byte[]> b) {
    if (a.isPresent() != b.isPresent()) {
      return false;
    }
    return a.isEmpty() || Arrays.equals(a.get(), b.get());
  }

  /**
   * The script credential a certificate's Certifying purpose is guarded by, or {@code null} when no
   * script can be (cardano-ledger {@code a8202cd7f3} {@code Conway/TxCert.hs:808-829}). The one
   * copy: {@link Phase2Validator}'s plan-less redeemer resolution reads it too (HC10).
   */
  static Credential certScriptCredential(Cert cert) {
    return switch (cert) {
      // Conway keeps the Shelley-era no-witness exception only for the transitional
      // registration form whose deposit is absent. A registration with an explicit deposit has
      // the normal credential witness requirement (getScriptWitnessConwayTxCert).
      case Cert.RegStaking r -> r.deposit().isPresent() ? r.stake() : null;
      case Cert.UnRegStaking u -> u.stake();
      case Cert.DelegStaking d -> d.stake();
      case Cert.RegDeleg rd -> rd.stake();
      case Cert.RegDRep r -> r.drep();
      case Cert.UpdateDRep u -> u.drep();
      case Cert.UnRegDRep u -> u.drep();
      case Cert.AuthHotCommittee a -> a.cold();
      case Cert.ResignColdCommittee r -> r.cold();
      case Cert.PoolRegister ignored -> null;
      case Cert.PoolRetire ignored -> null;
      // getScriptWitnessDijkstraTxCert returns Nothing for the Leios key registration: the pool
      // cold key is the only witness and a script credential can never authorise one, so it is
      // never a Certifying script purpose.
      case Cert.LeiosKeyRegister ignored -> null;
      // PLT37-1: pre-Conway genesis delegation and MIR are key-only historical certs, never
      // script-guarded, so never a Certifying script purpose.
      case Cert.GenesisDelegCert ignored -> null;
      case Cert.MirCert ignored -> null;
    };
  }

  private static boolean voterIsScript(Governance.Voter voter) {
    return voter.role() == Governance.Role.CC_HOT_SCRIPT
        || voter.role() == Governance.Role.DREP_SCRIPT;
  }

  private static byte[] proposalGuardrailHash(Governance.ProposalProcedure proposal) {
    return switch (proposal.action()) {
      case Governance.GovAction.ParameterChange change -> change.guardrailScriptHash().orElse(null);
      case Governance.GovAction.TreasuryWithdrawals withdrawals ->
          withdrawals.guardrailScriptHash().orElse(null);
      default -> null;
    };
  }

  private static Set<String> allowedDatumHashes(
      Transaction tx, Map<Transaction.Input, UtxoEntry> utxo) {
    Set<String> allowed = new HashSet<>();
    // Babbage/Conway getBabbageSupplementalDataHashes is exactly the datum-hash outputs newly
    // created by the tx (allSizedOutputs includes collateral return) plus datum-hash outputs named
    // by reference inputs. Inline datums are not DataHash values and regular spending-input hashes
    // are required (added separately), not supplemental.
    if (utxo != null) {
      for (Transaction.Input input : tx.referenceInputs()) {
        UtxoEntry entry = utxo.get(input);
        addDatumHash(allowed, entry == null ? null : entry.datum());
      }
    }
    for (Transaction.Output output : tx.outputs()) {
      addDatumHash(allowed, output.datum());
    }
    if (tx.collateral().returnOutput() != null) {
      addDatumHash(allowed, tx.collateral().returnOutput().datum());
    }
    return allowed;
  }

  private static void addDatumHash(Set<String> hashes, Transaction.Output.OutputDatum datum) {
    if (datum != null) {
      if (datum.hash() != null) {
        hashes.add(HEX.formatHex(datum.hash()));
      }
    }
  }

  private static String id(Transaction tx) {
    return HEX.formatHex(tx.txId());
  }
}
