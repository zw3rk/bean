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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * Decoder for Dijkstra-era standalone transactions. The native Dijkstra transaction is the
 * 3-element {@code transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil]} —
 * the top-level {@code is_valid} bool of Conway moved to block level, so a standalone Dijkstra tx
 * is always phase-1 valid ({@code valid = true}). The incoming mempool shape ({@code
 * transaction_mempool}) additionally accepts the backwards-compatible 4-element {@code [body,
 * witness_set, is_valid, auxiliary_data/nil]} form when {@code is_valid == true} (deprecated but
 * still emitted by a Conway-built {@code cardano-cli}); {@code decodeTransaction} normalizes it to
 * the same {@code valid = true} representation. See {@link #decodeTransaction} for the CDDL.
 *
 * <p>The body keys 0-22 are byte-identical to Conway. This decoder therefore <em>reuses</em> the
 * Conway body decode rather than copying it: it splits the Dijkstra-specific keys (14 {@code
 * guards}, 23 {@code sub_transactions}, 24 {@code required_top_level_guards}, 25 {@code
 * direct_deposits}, 26 {@code account_balance_intervals}, 27 {@code
 * starting_account_balance_intervals}) off the body, hands the Conway-shaped remainder to {@link
 * ConwayTx#decodeBody(byte[])}, and preserves the Dijkstra keys as raw CBOR (full sub-tx / guard
 * validation is a later increment). The Dijkstra phase-1 delta this decoder enforces is the
 * <em>removal</em> of certificate tags 0/1: it rejects them before delegating (Conway still accepts
 * them). The transaction id stays over the <em>original</em> body bytes — never the re-projection.
 *
 * <p>CDDL pinned: {@link PinnedCddl#COMMIT}.
 */
public final class DijkstraTx {

  private DijkstraTx() {}

  // Dijkstra-specific transaction_body keys (absent from / re-purposed vs Conway). Conway's strict
  // body decoder rejects 23/24/25/26/27 as unknown and reads 14 as `required_signers`; this decoder
  // owns them and hands Conway only the keys it shares (0-22 minus 14).
  //
  // The Dijkstra body decode is LEVEL-AWARE (cardano-ledger Dijkstra/TxBody.hs @ PinnedCddl#COMMIT:
  // the field picker pattern-matches on sTxLevel). The two bodies have asymmetric key sets:
  //   - transaction_body      (top level, STopTx): keys 0-22, 23 sub_transactions, 25, 26 — NO 24.
  //   - sub_transaction_body  (sub level, SSubTx): keys 0,1,3,4,5,7,8,9,11,14,15,18,19,20,21,22,
  //                                                24 required_top_level_guards, 25, 26 — NO 2
  // (fee),
  //                                                NO 13/16/17 (collateral), NO 23 (nested
  // sub-txs).
  // An out-of-level key hits the upstream sparse decoder's invalidKey path (Coders.hs — an
  // unmatched
  // map key is REJECTED, not skipped), so bean rejects it too, by key PRESENCE (an explicit `2: 0`
  // is still a forbidden fee key). Otherwise bean would accept-what-the-Dijkstra-network-rejects.
  private static final int KEY_FEE = 2; // forbidden in a sub_transaction_body
  private static final int KEY_COLLATERAL = 13; // forbidden in a sub_transaction_body
  private static final int KEY_COLLATERAL_RETURN = 16; // forbidden in a sub_transaction_body
  private static final int KEY_TOTAL_COLLATERAL = 17; // forbidden in a sub_transaction_body
  private static final int KEY_GUARDS =
      14; // nonempty_set<addr_keyhash> / nonempty_oset<credential>
  private static final int KEY_SUB_TRANSACTIONS = 23; // nonempty_oset<sub_transaction> — TOP only
  private static final int KEY_REQUIRED_TOP_LEVEL_GUARDS =
      24; // { + credential => plutus_data/nil } — sub_transaction_body ONLY
  private static final int KEY_DIRECT_DEPOSITS = 25; // { + reward_account => coin }
  private static final int KEY_ACCOUNT_BALANCE_INTERVALS = 26; // { + credential/reward_account => }
  // starting_account_balance_intervals — prototype-2026w36 ONLY, and TOP level only
  private static final int KEY_STARTING_ACCOUNT_BALANCE_INTERVALS = 27;
  private static final int KEY_CERTIFICATES = 4; // certificates — tags 0/1 removed in Dijkstra

  /**
   * A decoded standalone Dijkstra transaction, preserving each part's raw bytes (so a forge / block
   * splice can re-emit it byte-for-byte). {@code rawAuxiliaryData} is {@code null} when the
   * transaction carries none; {@code valid} is always {@code true} (Dijkstra carries no top-level
   * is_valid).
   *
   * <p>{@code witnessSet} is the witness set typed through the single authoritative W42 witness-set
   * decoder ({@link #typeWitnessSet(byte[], LeiosPrototype)}): the Dijkstra novelties — the {@code
   * script_require_guard} native arm, the {@code guarding} redeemer (tag 6), and Plutus V4 scripts
   * (key 8) — are typed, never deferred. The verbatim {@code rawWitnessSet} is always preserved
   * alongside the typed view (so a forge / block splice can re-emit it byte-for-byte, and the V4
   * scripts remain readable from the raw bytes).
   */
  public record DecodedTransaction(
      DijkstraTransaction body,
      Optional<WitnessSet> witnessSet,
      byte[] rawBody,
      byte[] rawWitnessSet,
      byte[] rawAuxiliaryData,
      boolean valid) {}

  /**
   * Decode a standalone Dijkstra transaction, preserving each part's raw bytes. Accepts both
   * incoming mempool shapes the Dijkstra CDDL admits ({@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl} @ {@link PinnedCddl#COMMIT}):
   *
   * <pre>{@code
   * transaction_mempool = transaction
   *                     / [transaction_body, transaction_witness_set, true, auxiliary_data / nil]
   * }</pre>
   *
   * <ul>
   *   <li>the native 3-element {@code transaction = [body, witness_set, auxiliary_data / nil]} —
   *       the top-level {@code is_valid} bool of Conway moved to block level, so a Dijkstra
   *       standalone tx carries none and is always {@code valid = true};
   *   <li>the backwards-compatible 4-element {@code [body, witness_set, is_valid, auxiliary_data /
   *       nil]} mempool form — {@code is_valid} is <em>deprecated</em> but still accepted on the
   *       way in ({@code cardano-cli} built against Conway still emits it), and stripped only at
   *       block inclusion. It is admissible <b>only when {@code is_valid == true}</b>: the {@code
   *       false} shape is not in {@code transaction_mempool} (an invalid tx is carried at block
   *       level via {@code invalid_transactions}, never admitted to the mempool).
   * </ul>
   *
   * <p>{@code is_valid} is normalized away — the returned {@link DecodedTransaction#valid()} is
   * always {@code true}, so every downstream path treats the two arities as the same transaction
   * (same body, same txid). Either may be encoded as a definite or an indefinite array, as {@code
   * decodeRecordNamed} allows; a definite header must equal the record size, an indefinite one must
   * end on the break, and trailing bytes are rejected (the node's {@code decodeFull} does too).
   */
  public static DecodedTransaction decodeTransaction(byte[] txCbor) {
    return decodeTransaction(txCbor, LeiosPrototype.active());
  }

  /**
   * {@link #decodeTransaction(byte[])} under an explicit prototype generation, which decides the
   * admissibility of body keys 24 and 27 — see {@link #decodeBody(byte[], LeiosPrototype)}. The
   * transaction ENVELOPE is unchanged between the two generations: {@code mempool_transaction} is
   * still the 3-element form plus the deprecated 4-element {@code is_valid == true} form
   * (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl:11-24}). The w36 4-element {@code block_transaction}
   * is a BLOCK shape, never a mempool one, and is read by {@link
   * ConwayBlockBody#decodeBlockTransaction}. A closure entry uses {@link #decodeClosureEntry}.
   */
  public static DecodedTransaction decodeTransaction(byte[] txCbor, LeiosPrototype prototype) {
    TxEnvelope.Parts envelope = envelope(txCbor);
    if (!envelope.valid()) {
      // transaction_mempool admits only the `true` shape: decodeDijkstraTopTx fails "Value `false`
      // not allowed for `isPhase2Valid`" (cardano-ledger a8202cd7f3 Dijkstra/Tx.hs:154; d93c6546
      // :156). An invalid tx is carried only at block level. Otherwise the flag is normalized to
      // true (Dijkstra strips it at block inclusion).
      throw new IllegalStateException(
          "Dijkstra 4-element mempool transaction requires is_valid == true; an is_valid == false"
              + " transaction is not admissible (invalid transactions are carried only at block"
              + " level, never in transaction_mempool)");
    }
    return decodeRawParts(
        envelope.body(), envelope.witnessSet(), envelope.auxiliaryData(), prototype);
  }

  /**
   * Type already-split envelope parts: the body through {@link #decodeBody} and the witness set
   * through {@link #typeWitnessSet(byte[], LeiosPrototype)}, carrying the raw parts through. The
   * {@code is_valid} flag is normalized to {@code true} (Dijkstra strips it at block inclusion) —
   * callers with a block-level flag they must preserve (a {@code false} closure entry is the
   * collateral-only arm) construct the {@link DecodedTransaction} themselves instead.
   */
  static DecodedTransaction decodeRawParts(
      byte[] rawBody, byte[] rawWitnessSet, byte[] rawAuxiliaryData, LeiosPrototype prototype) {
    return new DecodedTransaction(
        decodeBody(rawBody, prototype),
        typeWitnessSet(rawWitnessSet, prototype),
        rawBody,
        rawWitnessSet,
        rawAuxiliaryData,
        true); // is_valid normalized to true (Dijkstra strips it at block inclusion)
  }

  /**
   * One Endorser-Block closure entry. Under W42 the entry is a 4-element {@code block_transaction}
   * and {@link ConwayBlockBody#decodeBlockTransaction} reads it; {@link DecodedTransaction#valid()}
   * is that entry's {@code is_valid}, so a {@code false} entry is the collateral-only arm. Below
   * W42 the entry is still the mempool envelope and {@link #decodeTransaction} reads it.
   */
  public static DecodedTransaction decodeClosureEntry(byte[] txCbor) {
    return decodeClosureEntry(txCbor, LeiosPrototype.active());
  }

  /**
   * {@link #decodeClosureEntry(byte[])} under an explicit generation. The generation selects the
   * body keys and, at W42, the block-transaction reader. It does not admit a block transaction into
   * the mempool.
   */
  public static DecodedTransaction decodeClosureEntry(byte[] txCbor, LeiosPrototype prototype) {
    if (prototype.atLeast(LeiosPrototype.W42)) {
      // Open the parts without the Conway body/witness decode, which this entry discards (the
      // levels decode themselves): only the raw parts and the preserved is_valid flag are kept.
      TxEnvelope.Parts parts = ConwayBlockBody.openBlockTransaction(txCbor);
      return new DecodedTransaction(
          decodeBody(parts.body(), prototype),
          typeWitnessSet(parts.witnessSet(), prototype),
          parts.body(),
          parts.witnessSet(),
          parts.auxiliaryData(),
          parts.valid());
    }
    return decodeTransaction(txCbor, prototype);
  }

  /**
   * The envelope through {@link TxEnvelope#read}, the grammar every bean envelope reader shares
   * (WS71): the same {@code decodeRecordNamed} shape as Conway ({@code decodeDijkstraTopTx},
   * cardano-ledger {@code a8202cd7f3} {@code Dijkstra/Tx.hs:144-161}; {@code d93c6546} {@code
   * :146-163}), so an indefinite record that ends on the break decodes here exactly as upstream
   * voters decode an EB closure entry. A size mismatch and trailing bytes keep this decoder's
   * {@link IllegalStateException} contract (Gate B and the mempool tests name it); every other
   * grammar refusal is the reader's {@link com.zw3rk.bean.cbor.CborException}.
   */
  private static TxEnvelope.Parts envelope(byte[] txCbor) {
    try {
      // The aux slot at decoder version 12, the Dijkstra era's (WS73): Gate B must type an EB
      // closure entry's auxiliary data exactly as the upstream voters' decodeDijkstraTopTx does.
      return TxEnvelope.read(txCbor, TxEnvelope.DIJKSTRA_DECODER_VERSION);
    } catch (TxEnvelope.Malformed malformed) {
      throw switch (malformed.defect()) {
        case SIZE_MISMATCH ->
            new IllegalStateException(
                "Dijkstra transaction must be a 3-element [body, witness_set, auxiliary_data/nil]"
                    + " or the backwards-compatible 4-element mempool form [body, witness_set,"
                    + " true, auxiliary_data/nil]: "
                    + malformed.getMessage(),
                malformed);
        case TRAILING_BYTES ->
            new IllegalStateException("trailing bytes after transaction", malformed);
        default -> malformed;
      };
    }
  }

  /**
   * Type the witness set through the single authoritative W42 witness-set decoder: the W42
   * novelties (the {@code script_require_guard} native arm, the {@code guarding} redeemer tag 6,
   * and witness-set key 8 {@code plutus_v4_script}) are typed, never deferred. The raw bytes are
   * preserved separately alongside the typed view.
   *
   * <p>A malformed witness set — an unknown witness-set key, a wrong-length vkey, a duplicate
   * witness key or witness-map key, trailing bytes — throws ({@link IllegalStateException} or
   * {@link CborException}); it is never reported as an empty (deferred) witness set.
   *
   * <p>Duplicate {@code (tag, index)} redeemer pointers keep last-wins semantics (cardano-ledger
   * {@code Alonzo/TxWits.hs:570/584} {@code Map.fromList}, mirrored by {@code
   * ConwayTx.decodeWitnessSet}); only duplicate witness-map field keys ({@code 0..8}) are rejected.
   * {@code ExUnits} stay bounded to {@code 0 .. 2^63 - 1} ({@code Int64}).
   *
   * <p>Under the process's {@link LeiosPrototype#active()} generation; see {@link
   * #typeWitnessSet(byte[], LeiosPrototype)}.
   */
  static Optional<WitnessSet> typeWitnessSet(byte[] rawWitnessSet) {
    return typeWitnessSet(rawWitnessSet, LeiosPrototype.active());
  }

  /**
   * {@link #typeWitnessSet(byte[])} for a transaction of the generation {@code prototype}. From
   * {@link LeiosPrototype#W42} the witness set is typed by {@link
   * DijkstraPhase2.Witnesses#of(byte[], LeiosPrototype)}: witness-set key 8, {@code
   * plutus_v4_script} (cardano-ledger {@code 505fa722}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}), is split off and typed as {@code
   * V4} scripts while keys {@code 0..7} go through {@link ConwayTx#decodeWitnessSet(byte[], int,
   * LeiosPrototype)} at decoder version 12 (which types the {@code script_require_guard} native arm
   * and the {@code guarding} redeemer tag 6). Every structural rule — definite/indefinite witness
   * map, no duplicate map keys {@code 0..8}, non-empty sets, tag-258 rules,
   * vkey/bootstrap/native/Plutus V1–V4/datum/redeemer rules, the PV12 redeemer-map requirement — is
   * enforced there; a violation throws and propagates.
   *
   * <p>Before W42 key 8 stays an unknown key and is refused, as at the pin {@code a8202cd7f3} and
   * at {@code d93c6546} ({@code TxWits.hs:649-650}, {@code _ -> Nothing}) and at the relays' {@code
   * cardano-ledger-conway-1.22.1.0} ({@code :652}, {@code invalidField}).
   */
  static Optional<WitnessSet> typeWitnessSet(byte[] rawWitnessSet, LeiosPrototype prototype) {
    if (prototype.atLeast(LeiosPrototype.W42)) {
      return Optional.of(DijkstraPhase2.Witnesses.of(rawWitnessSet, prototype).typed());
    }
    return Optional.of(
        ConwayTx.decodeWitnessSet(rawWitnessSet, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  /**
   * Scan {@code body}'s top-level map keys, answering whether any satisfies {@code keyPredicate}.
   * Never throws: a body that is not a well-formed CBOR map simply has no matching key.
   */
  private static boolean hasBodyKey(byte[] body, LongPredicate keyPredicate) {
    try {
      CborReader r =
          new CborReader(
              MemorySegment.ofArray(TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY)));
      long n = r.readMapHeader();
      boolean indef = n < 0;
      long i = 0;
      while (indef ? !r.tryReadBreak() : i < n) {
        i++;
        if (keyPredicate.test(r.readUInt())) {
          return true;
        }
        r.skipValue();
      }
      return false;
    } catch (RuntimeException notAWellFormedBody) {
      return false;
    }
  }

  /**
   * Does {@code body} carry {@code sub_transactions} (top-level body key 23) — i.e. is it a
   * multi-level hierarchy whose fold differs from a single Conway transaction's?
   *
   * <p>A top-level map-key scan and nothing more: it reads each key and skips its value, so it is
   * cheap enough for a fold site to ask on every transaction, and it is indifferent to every other
   * key the body carries (Dijkstra's 14/24/25/26/27 included).
   *
   * <p><b>Never throws.</b> This is the predicate half of {@link
   * com.zw3rk.bean.ledger.conway.TxLevelProjection}, whose contract reserves refusal for
   * {@code levelsOf} — the one place a caller has a containment path for it. A body that is not a
   * well-formed CBOR map is simply "not a hierarchy", and takes whatever path the caller already
   * has for a body it cannot decode.
   */
  public static boolean hasSubTransactions(byte[] body) {
    return hasBodyKey(body, key -> key == KEY_SUB_TRANSACTIONS);
  }

  /**
   * Does {@code body} carry a top-level key the Conway decoder refuses and the Dijkstra fold must
   * apply — {@code sub_transactions} (23), {@code required_top_level_guards} (24), {@code
   * direct_deposits} (25), {@code account_balance_intervals} (26), or {@code
   * starting_account_balance_intervals} (27)?
   *
   * <p>The same never-throwing key scan as {@link #hasSubTransactions}. Key 14 is not in this set:
   * Conway already reads it as {@code required_signers}, and sending every guarded body through the
   * Dijkstra decoder would reject certificate tags 0/1 that Conway history accepts. A key at 28 or
   * above is not claimed either: an unknown key stays a refusal, never a skip.
   */
  public static boolean hasDijkstraFoldKey(byte[] body) {
    return hasBodyKey(
        body,
        key ->
            key == KEY_SUB_TRANSACTIONS
                || key == KEY_REQUIRED_TOP_LEVEL_GUARDS
                || key == KEY_DIRECT_DEPOSITS
                || key == KEY_ACCOUNT_BALANCE_INTERVALS
                || key == KEY_STARTING_ACCOUNT_BALANCE_INTERVALS);
  }

  /**
   * Does {@code body} carry a script guard — a {@code guards} (key 14) element {@code [1,
   * scriptHash]}? The Conway reader accepts such an element and drops it (it is "script-authorized"
   * and no vkey need), so a body whose only Dijkstra novelty is this guard decodes on the Conway
   * path with the guard script neither required nor run. Upstream requires and runs it:
   * cardano-ledger {@code 9df9f98c} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs}
   * {@code :186-198} ({@code GuardingPurpose}) and {@code Dijkstra/Rules/Utxow.hs:260, :277, :290,
   * :313-321}. {@link DijkstraTxLevels#claimsRawParts} therefore claims such a body for the
   * Dijkstra judge. A key guard ({@code [0, keyHash]}) and a bare key hash stay on the Conway path,
   * whose reader already requires the vkey witness.
   *
   * <p><b>Never throws</b>, as {@link #hasSubTransactions}: a body that is not a well-formed map,
   * or a key 14 the scan cannot type, is simply "no script guard" and takes the path it already
   * has.
   */
  public static boolean hasScriptGuard(byte[] body) {
    try {
      CborReader r =
          new CborReader(
              MemorySegment.ofArray(TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY)));
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        if (r.readUInt() != KEY_GUARDS) {
          r.skipValue();
          continue;
        }
        if (r.peekMajorType() == 6) {
          r.readTag();
        }
        long m = r.readArrayHeader();
        for (long j = 0; m < 0 ? !r.tryReadBreak() : j < m; j++) {
          if (r.peekMajorType() != 4) {
            r.skipValue(); // a bare key hash
            continue;
          }
          long items = r.readArrayHeader();
          if (r.readUInt() == 1) {
            return true;
          }
          for (long k = 1; items < 0 ? !r.tryReadBreak() : k < items; k++) {
            r.skipValue();
          }
        }
        return false; // key 14 appears once in a well-formed body
      }
      return false;
    } catch (RuntimeException notAWellFormedBody) {
      return false;
    }
  }

  /**
   * Decode one top-level Dijkstra {@code transaction_body}. Splits the Dijkstra-specific keys
   * (14/23/25/26) off, rejects certificate tags 0/1, rejects the sub-tx-only key 24 ({@code
   * required_top_level_guards}, valid only in a {@code sub_transaction_body}), and delegates the
   * Conway-shaped remainder to {@link ConwayTx#decodeBody(byte[])} (full reuse — no copy). The
   * transaction id is Blake2b-256 of the <em>original</em> body bytes (never the re-projection
   * handed to Conway).
   */
  public static DijkstraTransaction decodeBody(byte[] body) {
    return decodeBody(body, LeiosPrototype.active());
  }

  /**
   * Decode one top-level Dijkstra {@code transaction_body} under an explicit prototype generation.
   * Two body keys have no wire signal for which generation wrote them, so the generation decides
   * whether they are admissible at all (cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:433-461}):
   *
   * <ul>
   *   <li><b>key 24</b> {@code required_top_level_guards} — {@code prototype-2026w35} admits it in
   *       a {@code sub_transaction_body} only; w36 removed that level guard, so it is legal at both
   *       levels.
   *   <li><b>key 27</b> {@code starting_account_balance_intervals} — w36 only, and top level only
   *       ({@code | STopTx <- sTxLevel}). Under w35 there is no such key at all.
   * </ul>
   */
  public static DijkstraTransaction decodeBody(byte[] body, LeiosPrototype prototype) {
    return decodeBody(body, false, prototype);
  }

  /**
   * Decode one Dijkstra body, level-aware. {@code isSubTransactionBody=false} decodes a top-level
   * {@code transaction_body} ({@code STopTx}); {@code true} decodes a {@code sub_transaction_body}
   * ({@code SSubTx}) — a strict subset that forbids the fee (key 2), collateral (keys 13/16/17) and
   * nested sub-transactions (key 23), and instead permits {@code required_top_level_guards} (key
   * 24). An out-of-level key is rejected by <em>presence</em>, matching the upstream level-aware
   * sparse decoder ({@code Dijkstra/TxBody.hs} @ {@link PinnedCddl#COMMIT}; an unmatched key raises
   * {@code invalidKey}, never silently skipped). The transaction id is Blake2b-256 of the original
   * bytes.
   */
  static DijkstraTransaction decodeBody(byte[] body, boolean isSubTransactionBody) {
    return decodeBody(body, isSubTransactionBody, LeiosPrototype.active());
  }

  /** {@link #decodeBody(byte[], boolean)} under an explicit prototype generation. */
  /**
   * HC1 (the Dijkstra-only keys): a supplied key 23 to 27 must not be empty, as the body decoder
   * refuses it at every Leios pin. cardano-ledger {@code eras/dijkstra/impl/src/Cardano/Ledger/
   * Dijkstra/TxBody.hs} at {@code d93c6546} and {@code 505fa722}: 23 {@code
   * decodeNonEmptySetLikeEnforceNoDuplicatesAnn} ({@code :473-476} at 505fa722), 24/25/26/27 {@code
   * failOnNull … "non-empty"}; at {@code 9df9f98c} (W42) the same, except that 24 is {@code
   * decodeNonEmptyMapNoDuplicatesAnn} ({@code :472-475}); at {@code a8202cd7f3} as at d93c6546. The
   * keys are kept raw here and typed later ({@link DirectDeposits#decode} and its siblings refuse
   * an empty map too, but only when a rule reads them), so the emptiness is judged where the
   * decoder judges it. A container is empty when its definite count is 0 or an indefinite one breaks at
   * once; a tag 258 before it is looked through. Any other shape is left to the typed decoder.
   */
  private static void requireSuppliedNonEmpty(byte[] raw, String field) {
    CborReader v = new CborReader(MemorySegment.ofArray(raw));
    if (v.peekMajorType() == 6) {
      if (v.readTag() != 258) {
        return;
      }
    }
    int major = v.peekMajorType();
    if (major != 4 && major != 5) {
      return;
    }
    long n = major == 4 ? v.readArrayHeader() : v.readMapHeader();
    if (n == 0 || (n < 0 && v.atBreak())) {
      throw new IllegalStateException(
          "DijkstraTxBodyRaw: TxBody: '" + field + "' must be non-empty when supplied");
    }
  }

  static DijkstraTransaction decodeBody(
      byte[] body, boolean isSubTransactionBody, LeiosPrototype prototype) {
    byte[] txId = Blake2b.hash256(body); // over the ORIGINAL bytes — the canonical id

    // WS75: read the normalized body (TxPartGrammar: an indefinite record — `9f f1 … fk ff`, which
    // the version-12 decoder accepts — becomes a definite one of the same length). The
    // sub-transactions are cut from the ORIGINAL bytes at the same offsets, since each one's id is
    // the hash of its own verbatim body.
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY)));
    long n = r.readMapHeader();
    boolean indef = n < 0;

    // Re-emit the Conway-shared keys verbatim into a new body so ConwayTx (strict on unknown keys)
    // can decode them; capture the Dijkstra-specific keys' raw value CBOR for preservation.
    // (conwayBody is built after the loop, pre-sized from the buffered pairs.)
    Optional<byte[]> guards = Optional.empty();
    Optional<byte[]> subTransactions = Optional.empty();
    Optional<byte[]> requiredTopLevelGuards = Optional.empty();
    Optional<byte[]> directDeposits = Optional.empty();
    Optional<byte[]> accountBalanceIntervals = Optional.empty();
    Optional<byte[]> startingAccountBalanceIntervals = Optional.empty();

    // Two passes are avoided: we buffer the shared (key, value) pairs and count them, then write a
    // definite-length map header followed by the buffered pairs. Buffering keeps the original value
    // bytes verbatim (readRawItem), so the Conway field decode is byte-faithful. The buffer is
    // pre-sized from the body: re-encoded keys are never longer than their wire form, values are
    // verbatim, so it never resizes.
    CborWriter sharedPairs = new CborWriter(body.length);
    int sharedCount = 0;

    // A-HIGH-10: the node's transaction_body is a SparseKeyed map — a key it has already consumed
    // is
    // NOT overwritten, it is a decode failure (cardano-ledger Coders.hs). The Conway-shared keys
    // inherit that from ConwayTx.decodeBody (whose loop uses forEachMapEntryNoDuplicateKeys), but
    // the five Dijkstra-owned keys are decoded here and were last-wins: `{…,14:guardsA,14:guardsB}`
    // silently dropped guardsA's witness obligations, and `{…,23:subsA,23:subsB}` dropped subsA's
    // sub-transactions from validation entirely — while the txid still covers the ORIGINAL bytes,
    // so
    // bean validated and accepted a transaction the network rejects as malformed. Reject a repeat
    // of
    // ANY key here (the shared ones would be rejected a step later by ConwayTx; failing at the same
    // place for every key keeps the level-aware decode's rule set uniform).
    long seenLow = 0L;
    Set<Integer> seenHigh = null;

    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      long wireKey = r.readUInt();
      if (wireKey < 0 || wireKey > Integer.MAX_VALUE) {
        throw new IllegalStateException(
            "Dijkstra transaction body key out of range: " + Long.toUnsignedString(wireKey));
      }
      int key = (int) wireKey;
      if (key < 64) {
        long bit = 1L << key;
        if ((seenLow & bit) != 0) {
          throw new IllegalStateException(
              "duplicate key " + key + " in a Dijkstra transaction body (SparseKeyed: no repeats)");
        }
        seenLow |= bit;
      } else {
        if (seenHigh == null) {
          seenHigh = new HashSet<>();
        }
        if (!seenHigh.add(key)) {
          throw new IllegalStateException(
              "duplicate key " + key + " in a Dijkstra transaction body (SparseKeyed: no repeats)");
        }
      }
      // A sub_transaction_body forbids the fee + collateral keys (their single instance is the
      // parent's) by PRESENCE — an explicit `2: 0` is still a forbidden fee key. Reject before
      // reading the value so the level asymmetry is enforced exactly where upstream's picker does.
      if (isSubTransactionBody
          && (key == KEY_FEE
              || key == KEY_COLLATERAL
              || key == KEY_COLLATERAL_RETURN
              || key == KEY_TOTAL_COLLATERAL)) {
        throw new IllegalStateException(
            "sub_transaction_body must not carry key "
                + key
                + " (fee/collateral are the parent's)");
      }
      switch (key) {
        case KEY_GUARDS -> guards = Optional.of(CborSegments.bytes(r.readRawItem()));
        case KEY_SUB_TRANSACTIONS -> {
          // sub_transactions (key 23) is valid ONLY at the top level; a sub-tx must not nest.
          if (isSubTransactionBody) {
            throw new IllegalStateException(
                "sub_transaction_body must not carry nested sub_transactions (key 23)");
          }
          long start = r.position();
          r.skipValue();
          subTransactions = Optional.of(Arrays.copyOfRange(body, (int) start, (int) r.position()));
          requireSuppliedNonEmpty(subTransactions.get(), "SubTransactions");
        }
        case KEY_REQUIRED_TOP_LEVEL_GUARDS -> {
          // required_top_level_guards (key 24): a sub_transaction_body-only key under
          // prototype-2026w35 (TxBody.hs @ 9edd1c664 matched it only under `SSubTx <- sTxLevel`),
          // legal at BOTH levels from prototype-2026w36 (TxBody.hs:433 @ 1587f21a7 has no level
          // guard on 24). No wire signal tells the two apart, so the generation decides.
          if (!isSubTransactionBody && !prototype.atLeast(LeiosPrototype.W42)) {
            throw new IllegalStateException(
                "transaction_body must not carry required_top_level_guards (key 24) under"
                    + " prototype-2026w35 — it is a sub_transaction_body-only key there (it became"
                    + " legal at the top level in prototype-2026w36)");
          }
          requiredTopLevelGuards = Optional.of(CborSegments.bytes(r.readRawItem()));
          requireSuppliedNonEmpty(requiredTopLevelGuards.get(), "RequiredTopLevelGuards");
        }
        case KEY_STARTING_ACCOUNT_BALANCE_INTERVALS -> {
          // starting_account_balance_intervals (key 27) exists only from prototype-2026w36, and
          // only at the top level (TxBody.hs:454-461 @ 1587f21a7, guarded `| STopTx <- sTxLevel`).
          // Under w35 it would otherwise fall through to Conway's unknown-key rejection, whose
          // message says nothing about which generation defines it.
          if (!prototype.atLeast(LeiosPrototype.W42)) {
            throw new IllegalStateException(
                "transaction_body must not carry starting_account_balance_intervals (key 27) under"
                    + " prototype-2026w35 — the key was introduced in prototype-2026w36");
          }
          if (isSubTransactionBody) {
            throw new IllegalStateException(
                "sub_transaction_body must not carry starting_account_balance_intervals (key 27)"
                    + " — it is a top-level-only key");
          }
          startingAccountBalanceIntervals = Optional.of(CborSegments.bytes(r.readRawItem()));
          requireSuppliedNonEmpty(
              startingAccountBalanceIntervals.get(), "StartingAccountBalanceIntervals");
        }
        case KEY_DIRECT_DEPOSITS -> {
          directDeposits = Optional.of(CborSegments.bytes(r.readRawItem()));
          requireSuppliedNonEmpty(directDeposits.get(), "DirectDeposits");
        }
        case KEY_ACCOUNT_BALANCE_INTERVALS -> {
          accountBalanceIntervals = Optional.of(CborSegments.bytes(r.readRawItem()));
          requireSuppliedNonEmpty(accountBalanceIntervals.get(), "AccountBalanceIntervals");
        }
        case KEY_CERTIFICATES -> {
          byte[] certs = CborSegments.bytes(r.readRawItem());
          sharedPairs.writeUInt(key).writeEncoded(certs);
          sharedCount++;
        }
        default -> {
          // Any other key (0-22) is Conway-shared (or Conway's strict decoder will reject it as
          // unknown — the same behaviour we want for an out-of-range Dijkstra body key).
          sharedPairs.writeUInt(key).writeEncoded(CborSegments.bytes(r.readRawItem()));
          sharedCount++;
        }
      }
    }
    // Pre-sized: the pairs plus the map header (at most 9 bytes), so this never resizes either.
    // The pairs are spliced into the body writer directly — no intermediate byte[] copy.
    CborWriter conwayBody = new CborWriter(sharedPairs.size() + 9);
    conwayBody.writeMapHeader(sharedCount);
    sharedPairs.writeTo(conwayBody);

    // Reuse the Conway body decode for every shared field (inputs/outputs/fee/certs/…). Its own
    // txid
    // is over this re-projection and is NOT authoritative — DijkstraTransaction.txId() overrides
    // it.
    // D-BODYREQ: the required-field list is level-aware upstream —
    // `STopTx -> [(0,"inputs"),(1,"outputs"),(2,"fee")]`, `SSubTx -> [(0,"inputs"),(1,"outputs")]`
    // (cardano-ledger a8202cd7f3,
    // eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:469-471).
    // A sub_transaction_body is forbidden the fee key by presence a few lines above, so it must not
    // be held to it here either. The re-projected bytes are materialised once and shared by every
    // consumer of this body (no second toByteArray on the hot decode path).
    byte[] conwayBodyBytes = conwayBody.toByteArray();
    Transaction conway =
        ConwayTx.decodeBody(
            conwayBodyBytes,
            false,
            isSubTransactionBody
                ? ConwayTx.BodyLevel.SUB_TRANSACTION
                : ConwayTx.BodyLevel.TOP_LEVEL,
            TxEnvelope.DIJKSTRA_DECODER_VERSION);

    return new DijkstraTransaction(
        txId,
        conway,
        guards,
        subTransactions,
        requiredTopLevelGuards,
        directDeposits,
        accountBalanceIntervals,
        startingAccountBalanceIntervals,
        prototype);
  }
}
