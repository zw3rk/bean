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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxFieldRefused;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Recognition of the Dijkstra witness-set novelties the reused Conway witness decoder cannot type
 * (per the pinned CDDL @ {@link PinnedCddl#COMMIT}, and from rc-2026w41 @ {@link
 * PinnedCddl#W41_COMMIT}):
 *
 * <ul>
 *   <li>the {@code script_require_guard} native-script arm {@code [6, credential]} — a 7th {@code
 *       native_script} variant, which Conway's {@code NativeScriptDecoder} types from decoder
 *       version 12 (T14) and still rejects below it;
 *   <li>the {@code guarding} redeemer ({@code redeemer_tag} 6) — a 7th redeemer purpose Conway's
 *       redeemer decoder rejects (it knows tags 0-5);
 *   <li>from {@link LeiosPrototype#W42}, witness-set key 8 ({@code plutus_v4_script}) — a key
 *       Conway's witness decoder rejects (it knows keys 0-7).
 * </ul>
 *
 * <p>When Conway's witness decode <em>throws</em> beside one of them, {@link
 * DijkstraTx#decodeTransaction} turns that into an empty typed witness set (the verbatim bytes are
 * always preserved). This scanner lets the validator <em>recognise</em> which novelty is present —
 * so the deferral is an explicit, documented decision (full native guard-script evaluation against
 * the body {@code guards} set, and Plutus guard evaluation, are phase-2) rather than an opaque
 * decode failure. The scan is read-only: it inspects only the native-script tags (witness-set key
 * 1), the redeemer tags (key 5) and, from W41, whether key 8 is present, skipping every value it
 * does not need.
 *
 * <p><b>Plutus V4 — no witness-set key at the w36 CDDL.</b> At {@link PinnedCddl#COMMIT} the {@code
 * transaction_witness_set} carries the <em>same</em> keys as Conway (0-7: vkey, native, bootstrap,
 * plutus_v1, plutus_data, redeemers, plutus_v2, plutus_v3) — there is <em>no</em> key 8 for {@code
 * plutus_v4_script}. A {@code plutus_v4_script} appears only in the {@code script} rule's arm 4 (a
 * reference script in a {@code TxOut} or an auxiliary-data script), both of which phase-1 already
 * defers (reference scripts are not eval'd; auxiliary data is preserved raw, never deeply decoded).
 * So the reused Conway witness decode (keys 0-7) is byte-correct for the w35 and w36 witness set,
 * and no V4 witness-set arm needs handling for them.
 *
 * <p><b>Plutus V4 — witness-set key 8 from rc-2026w41.</b> The rc-2026w41 CDDL ({@link
 * PinnedCddl#W41_COMMIT}, {@code dijkstra.cddl:871}) adds {@code ? 8 :
 * nonempty_set<plutus_v4_script>}, and that ledger makes PlutusV4 the era's highest language
 * ({@code eraMaxLanguage}, {@code Dijkstra/Scripts.hs:485}). Under {@link LeiosPrototype#W42}
 * {@link #recognise(byte[], LeiosPrototype)} reports key 8 as {@link Novelty#PLUTUS_V4_SCRIPTS},
 * which the validator judges under W41 like a guarding redeemer (J4), {@link
 * #requireFixedSizes(byte[], LeiosPrototype)} reads key 8 as that decoder does, and {@link
 * #plutusV4Scripts} types its items as {@link WitnessSet.PlutusScript.Language#V4} scripts. The
 * reference-script and auxiliary-data V4 readers are the same at both revisions ({@code
 * Alonzo/Scripts.hs}, {@code Alonzo/TxAuxData.hs}, {@code Babbage/TxOut.hs} have no diff between
 * {@code d93c6546} and {@code 505fa722}).
 */
public final class DijkstraWitnessSet {

  private DijkstraWitnessSet() {}

  /** Which Dijkstra witness-set novelty a raw witness set carries (if any). */
  public enum Novelty {
    /** No Dijkstra-only witness construct — a Conway-typeable witness set. */
    NONE,
    /** A {@code script_require_guard} native-script arm (tag 6) — a native guard obligation. */
    SCRIPT_REQUIRE_GUARD,
    /** A {@code guarding} redeemer (redeemer_tag 6) — a Plutus guard (phase-2). */
    GUARDING_REDEEMER,
    /**
     * Plutus V4 scripts in witness-set key 8, from {@link LeiosPrototype#W42} only — Plutus V4 is
     * phase-2 (M5). Before W41 key 8 is an unknown key and is not recognised.
     */
    PLUTUS_V4_SCRIPTS
  }

  // The keys/tags are compared as `long`, exactly as `readUInt` returns them: a `(int)` narrowing
  // truncated the high half, so a huge wire value congruent to a Dijkstra tag mod 2^32 (e.g.
  // 2^32+6)
  // was misclassified as the guard arm / guarding redeemer — a malformed witness set reported as a
  // recognised novelty, which would let it borrow that novelty's deferral wording.
  private static final long KEY_NATIVE_SCRIPTS = 1;
  private static final long KEY_PLUTUS_DATA = 4;
  private static final long KEY_REDEEMERS = 5;
  private static final long KEY_PLUTUS_V4_SCRIPTS = 8;
  private static final long NATIVE_SCRIPT_REQUIRE_GUARD_TAG = 6;
  private static final long REDEEMER_TAG_GUARDING = 6;

  /**
   * Recognise the Dijkstra novelty (if any) in a raw witness set, under the process's {@link
   * LeiosPrototype#active()} generation. See {@link #recognise(byte[], LeiosPrototype)}.
   */
  public static Novelty recognise(byte[] rawWitnessSet) {
    return recognise(rawWitnessSet, LeiosPrototype.active());
  }

  /**
   * Recognise the Dijkstra novelty (if any) in a raw witness set of the generation {@code
   * prototype}. Returns {@link Novelty#GUARDING_REDEEMER} when any redeemer carries tag 6 (checked
   * first — a guarding redeemer implies Plutus, the stronger deferral), else {@link
   * Novelty#PLUTUS_V4_SCRIPTS} when the witness set has key 8 and {@code prototype} reads it
   * ({@link #hasPlutusV4WitnessKey}; Plutus too), else {@link Novelty#SCRIPT_REQUIRE_GUARD} when
   * any native script carries the {@code [6, credential]} arm, else {@link Novelty#NONE}. A
   * malformed witness set is reported as {@link Novelty#NONE} (the reused Conway decode will reject
   * it for the right reason); this scanner only classifies the Dijkstra extensions. Whether key 8
   * itself is well formed is {@link #requireFixedSizes(byte[], LeiosPrototype)}'s question.
   */
  public static Novelty recognise(byte[] rawWitnessSet, LeiosPrototype prototype) {
    boolean plutusV4Key = hasPlutusV4WitnessKey(prototype);
    boolean plutusV4 = false;
    boolean requireGuard = false;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
      long n = r.readMapHeader();
      boolean indef = n < 0;
      long i = 0;
      while (indef ? !r.tryReadBreak() : i < n) {
        i++;
        long key = r.readUInt();
        if (key == KEY_NATIVE_SCRIPTS) {
          requireGuard |= scanNativeScripts(r, false);
        } else if (key == KEY_REDEEMERS) {
          if (scanRedeemers(r)) {
            return Novelty.GUARDING_REDEEMER; // Plutus guard — the stronger (phase-2) deferral
          }
        } else if (key == KEY_PLUTUS_V4_SCRIPTS && plutusV4Key) {
          plutusV4 = true;
          r.skipValue(); // read by requireFixedSizes, not here
        } else {
          r.skipValue(); // any other witness key is irrelevant to recognition
        }
      }
    } catch (RuntimeException malformed) {
      return Novelty.NONE; // not our concern — the Conway decode reports the real error
    }
    if (plutusV4) {
      return Novelty.PLUTUS_V4_SCRIPTS;
    }
    return requireGuard ? Novelty.SCRIPT_REQUIRE_GUARD : Novelty.NONE;
  }

  /**
   * Scan the {@code native_scripts} array (witness-set key 1) for a {@code script_require_guard}
   * (tag 6) anywhere in the script forest. Reads each script head; descends {@code script_all/any}
   * ({@code 1}/{@code 2}) and {@code script_n_of_k} ({@code 3}) with an explicit work-stack
   * (CBOR-DEPTH: no recursion), skips leaf payloads, and reports tag 6.
   */
  private static boolean scanNativeScripts(CborReader r, boolean checkSizes) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional 258 set tag
    }
    long count = r.readArrayHeader();
    boolean indef = count < 0;
    long i = 0;
    boolean found = false;
    // Read EVERY script in full (never early-return), so the reader ends aligned for the witness
    // set's remaining keys (e.g. a following redeemers key 5). We only OR the per-script result.
    while (indef ? !r.tryReadBreak() : i < count) {
      i++;
      found |= scanOneNativeScript(r, checkSizes);
    }
    return found;
  }

  /**
   * Read one native script in full (iteratively, CBOR-DEPTH) and report whether it contains a tag-6
   * {@code script_require_guard} arm. Always consumes the whole script — including the credential
   * of any guard arm — so the reader stays aligned.
   *
   * <p>Each script head, and each sub-script list, is read in either spelling: {@code
   * decodeRecordSum "DijkstraNativeScriptRaw"} accepts an indefinite array and needs its break
   * right after the fields ({@code Dijkstra/Scripts.hs:292-315}, {@code d93c6546}). A frame on the
   * work stack is one open container: {@code {sub-scripts still to read (-1: indefinite), head
   * indefinite}}.
   */
  private static boolean scanOneNativeScript(CborReader r, boolean checkSizes) {
    boolean found = false;
    Deque<long[]> open = new ArrayDeque<>();
    boolean readHead = true;
    while (readHead) {
      if (r.peekMajorType() == 6) {
        r.readTag(); // tolerate an optional set tag before a sub-script list
      }
      boolean headIndef = r.readArrayHeader() < 0; // native_script = [tag, ...]
      long tag = r.readUInt();
      boolean container = false;
      if (tag == NATIVE_SCRIPT_REQUIRE_GUARD_TAG) {
        if (checkSizes) {
          readCredential(r);
        } else {
          r.skipValue(); // script_require_guard = [6, credential] — consume the credential
        }
        found = true;
      } else if (tag == 0) {
        if (checkSizes) {
          requireSize(r, 28, "native script key hash");
        } else {
          r.skipValue(); // script_pubkey = [0, addr_keyhash]
        }
      } else if (tag == 1 || tag == 2 || tag == 3) {
        if (tag == 3) {
          r.readInt(); // threshold n is int64 (script_n_of_k CDDL); readUInt would reject a legal
          // negative m (major 1) -> reject-valid. Value discarded here (scan only); Conway
          // evaluates it.
        }
        if (r.peekMajorType() == 6) {
          r.readTag(); // optional 258 set tag on the sub-script list
        }
        open.push(new long[] {r.readArrayHeader(), headIndef ? 1 : 0});
        container = true;
      } else if (tag == 4 || tag == 5) {
        r.readUInt(); // invalid_before / invalid_hereafter = [t, slot]
      }
      // Any other tag (including a huge uint that is NOT the guard arm) is malformed; let the
      // Conway
      // decode report it. Not consuming it here keeps the scan total — recognition never throws on
      // a
      // shape it does not own, it just reports NONE.
      if (!container && headIndef) {
        requireBreak(r); // a leaf's own break follows its fields at once
      }
      // Unwind the finished sub-script lists, then open the next sub-script, if any.
      readHead = false;
      while (!open.isEmpty()) {
        long[] frame = open.peek();
        if (frame[0] < 0 ? r.tryReadBreak() : frame[0] == 0) {
          open.pop(); // this container's list is done: its own break (if indefinite) is next
          if (frame[1] == 1) {
            requireBreak(r);
          }
          continue;
        }
        if (frame[0] > 0) {
          frame[0]--;
        }
        readHead = true;
        break;
      }
    }
    return found;
  }

  /**
   * The fixed sizes of a witness set that carries a Dijkstra novelty, which the typed Conway decode
   * cannot read and the validator defers: a vkey witness key of 32 bytes and signature of 64
   * ({@code WitVKey.hs:106-109}), a native script key hash of 28 ({@code Allegra/Scripts.hs:
   * 236-245}) and a guard credential {@code [0 / 1, hash28]} ({@code Dijkstra/Scripts.hs:291-315},
   * {@code Credential.hs:327-339}); the sizes are those of {@code PackedBytes n}, {@code
   * DecCBOR.hs:547-553}, at {@code d93c6546}. Throws {@link TxFieldRefused} on the first wrong
   * size, so the deferral cannot hide a witness set the Haskell decoder fails.
   *
   * <p>Every native script is also read whole as the Dijkstra decoder reads it ({@link
   * #requireNativeScriptRecords}): the typed Conway decode stops at the first guard arm, so beside
   * one it never saw the scripts after it, nor the arm's own record. And the witness set must end
   * where its map ends. A violation of either throws {@link CborException}.
   *
   * <p>From {@link LeiosPrototype#W42} the Plutus V4 scripts of key 8 are read too ({@link
   * #requirePlutusV4Scripts}). The one-argument form reads under the process's {@link
   * LeiosPrototype#active()} generation.
   *
   * <p>What this still does not read beside a novelty: the other witness-set keys (bootstrap
   * witnesses, Plutus V1 to V3 scripts, the redeemers' tags and indices, an unknown or repeated
   * key, and key 8 before W41). The typed Dijkstra witness decoder is the increment that closes
   * that.
   */
  public static void requireFixedSizes(byte[] rawWitnessSet) {
    requireFixedSizes(rawWitnessSet, LeiosPrototype.active());
  }

  /**
   * {@link #requireFixedSizes(byte[])} under the generation {@code prototype}. From {@link
   * LeiosPrototype#W42} it also reads witness-set key 8 ({@link #requirePlutusV4Scripts}); before
   * it, key 8 is skipped as before.
   */
  public static void requireFixedSizes(byte[] rawWitnessSet, LeiosPrototype prototype) {
    boolean plutusV4Key = hasPlutusV4WitnessKey(prototype);
    CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
    long n = r.readMapHeader();
    boolean indef = n < 0;
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      long key = r.readUInt();
      if (key == 0) {
        if (r.peekMajorType() == 6) {
          r.readTag(); // optional 258 set tag
        }
        long count = r.readArrayHeader();
        for (long j = 0; count < 0 ? !r.tryReadBreak() : j < count; j++) {
          StrictCborReader sr = new StrictCborReader(r);
          boolean witnessIndef = sr.readRecordHeader(2); // [vkey, signature]
          requireSize(r, 32, "vkey witness key");
          requireSize(r, 64, "vkey witness signature");
          sr.readRecordEnd(witnessIndef);
        }
      } else if (key == KEY_NATIVE_SCRIPTS) {
        // Both readers run over the list's own bytes, so neither can leave this map misaligned.
        byte[] scripts = CborSegments.bytes(r.readRawItem());
        scanNativeScripts(new CborReader(MemorySegment.ofArray(scripts)), true);
        requireNativeScriptRecords(scripts);
      } else if (key == KEY_PLUTUS_DATA) {
        requirePlutusData(r);
      } else if (key == KEY_PLUTUS_V4_SCRIPTS && plutusV4Key) {
        requirePlutusV4Scripts(r);
      } else {
        r.skipValue();
      }
    }
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after transaction_witness_set");
    }
  }

  private static void requirePlutusData(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 258) {
        throw new CborException(
            "plutus_data set tag must be 258, was " + Long.toUnsignedString(tag));
      }
    }
    long count = r.readArrayHeader();
    Set<BytesKey> seen = new HashSet<>();
    for (long i = 0; count < 0 ? !r.tryReadBreak() : i < count; i++) {
      byte[] rawDatum = CborSegments.bytes(r.readRawItem());
      if (!seen.add(BytesKey.of(Blake2b.hash256(rawDatum)))) {
        throw new CborException("duplicate plutus_data hash in witness_set key 4");
      }
    }
    if (seen.isEmpty()) {
      throw new IllegalStateException(
          "the Plutus data field is present and empty (not allowed from PV 9)");
    }
  }

  /**
   * Whether the witness set of {@code prototype} has key 8, {@code plutus_v4_script}: from {@link
   * LeiosPrototype#W42}. cardano-ledger {@code 505fa722} added it ({@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}); at {@code d93c6546} and at the pin
   * {@code a8202cd7f3} key 8 is {@code _ -> Nothing} ({@code :649-650}) and at the relays' {@code
   * cardano-ledger-conway-1.22.1.0} {@code invalidField} ({@code :652}), an unknown key.
   */
  public static boolean hasPlutusV4WitnessKey(LeiosPrototype prototype) {
    return prototype.atLeast(LeiosPrototype.W42);
  }

  /**
   * Witness-set key 8 as cardano-ledger {@code 505fa722} reads it at decoder version 12: {@code
   * alonzoPlutusScriptDecoder SPlutusV4} ({@code Alonzo/TxWits.hs:664, :748-757}), that is {@code
   * scriptDecoderV9} ({@code :759-769}). An optional tag 258 and no other ({@code allowTag setTag},
   * {@code Decoding/Decoder.hs:1338-1345}); a definite or indefinite list ({@code
   * decodeListLenOrIndef}); each element a {@code PlutusBinary}, a byte string, definite or chunked
   * ({@code decodeByteArray}, {@code Decoding/DecCBOR.hs:428-431}, {@code Decoder.hs:1379-1385});
   * no script twice ({@code decodeMapLikeEnforceNoDuplicates} keyed by the script hash, {@code
   * Decoder.hs:824-846}: within the field two V4 scripts have one hash exactly when their bytes are
   * equal); and not empty ({@code "Empty list of scripts is not allowed"}, {@code TxWits.hs:767}).
   * The Dijkstra era makes a V4 script of any bytes ({@code Dijkstra/Scripts.hs:487-492}).
   */
  private static List<WitnessSet.PlutusScript> requirePlutusV4Scripts(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 258) {
        throw new CborException(
            "plutus_v4_script set tag must be 258, was " + Long.toUnsignedString(tag));
      }
    }
    long count = r.readArrayHeader();
    Set<ByteBuffer> seen = new HashSet<>();
    List<WitnessSet.PlutusScript> scripts = new ArrayList<>();
    for (long i = 0; count < 0 ? !r.tryReadBreak() : i < count; i++) {
      byte[] script = CborSegments.bytes(r.readByteString());
      if (!seen.add(ByteBuffer.wrap(script))) {
        throw new IllegalStateException(
            "Plutus V4 script held twice in the witness set (key 8 enforces no duplicates)");
      }
      scripts.add(new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V4, script));
    }
    if (scripts.isEmpty()) {
      throw new IllegalStateException(
          "Empty list of scripts is not allowed (witness-set key 8, plutus_v4_script)");
    }
    return List.copyOf(scripts);
  }

  /**
   * The Plutus V4 scripts of a witness set of the generation {@code prototype}, typed: each item of
   * key 8 as a {@link WitnessSet.PlutusScript.Language#V4} script, its bytes the {@code
   * PlutusBinary} the item carries, so its hash is {@code Blake2b-224(0x04 ‖ bytes)}
   * (cardano-ledger {@code 505fa722} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:586}, {@code :201-205}). Key 8
   * is read as {@link #requireFixedSizes(byte[], LeiosPrototype)} reads it, and the same refusals
   * apply (a tag other than 258, an item that is not a byte string, a script twice, an empty list).
   * In wire order.
   *
   * <p>Empty when the witness set has no key 8, and before {@link LeiosPrototype#W42}, where key 8
   * is not a field ({@link #hasPlutusV4WitnessKey}). The validator counts them as witness scripts
   * and the block path's phase 2 runs them (J4, Plutus V4 step L6).
   *
   * @throws CborException or {@link IllegalStateException} when key 8 is malformed, or the witness
   *     set is not a map
   */
  public static List<WitnessSet.PlutusScript> plutusV4Scripts(
      byte[] rawWitnessSet, LeiosPrototype prototype) {
    if (!hasPlutusV4WitnessKey(prototype)) {
      return List.of();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (r.readUInt() == KEY_PLUTUS_V4_SCRIPTS) {
        return requirePlutusV4Scripts(r);
      }
      r.skipValue();
    }
    return List.of();
  }

  /**
   * The Plutus V4 scripts of an already-captured witness-set key-8 value: the same read as {@link
   * #plutusV4Scripts} performs at the key, without re-scanning the witness map. {@code key8Value}
   * is the raw key-8 item slice ({@link CborReader#readRawItem}); {@code null} (no key 8) reads as
   * empty. The same refusals apply.
   *
   * @throws CborException or {@link IllegalStateException} when key 8 is malformed
   */
  static List<WitnessSet.PlutusScript> plutusV4ScriptsOfValue(
      MemorySegment key8Value, LeiosPrototype prototype) {
    if (!hasPlutusV4WitnessKey(prototype)) {
      return List.of();
    }
    if (key8Value == null) {
      return List.of();
    }
    return requirePlutusV4Scripts(new CborReader(key8Value));
  }

  /**
   * Every element of a witness set's {@code native_scripts} as {@code decodeRecordSum
   * "DijkstraNativeScriptRaw"} reads it ({@code Dijkstra/Scripts.hs:291-315} at {@code d93c6546};
   * tags 0 to 5 are {@code Allegra/Scripts.hs:235-245} at {@code a8202cd7f3}): a known tag, a
   * definite header equal to the record size or an indefinite one ending on its break ({@code
   * Decoding/Decoder.hs:660-664, :690-698}), a sub-script list with no tag, an m-of-n count that is
   * an {@code Int}, a slot that is an unsigned integer, a guard credential {@code [0 / 1, hash28]}.
   * The set may carry tag 258 and no other. {@link #scanOneNativeScript} reads the tags and sizes
   * only and skips a script whose tag it does not know.
   */
  private static void requireNativeScriptRecords(byte[] rawList) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawList));
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 258) {
        throw new CborException("native_scripts set tag must be 258, was " + tag);
      }
    }
    long count = r.readArrayHeader();
    for (long i = 0; count < 0 ? !r.tryReadBreak() : i < count; i++) {
      TxPartGrammar.checkNativeScript(
          CborSegments.bytes(r.readRawItem()), TxEnvelope.DIJKSTRA_DECODER_VERSION);
    }
  }

  /** {@code credential = [0 / 1, hash28]}, either spelling. */
  private static void readCredential(CborReader r) {
    StrictCborReader sr = new StrictCborReader(r);
    boolean indef = sr.readRecordHeader(2);
    long kind = r.readUInt();
    if (kind != 0 && kind != 1) {
      throw new TxFieldRefused("guard credential type must be 0 or 1 (got " + kind + ")");
    }
    requireSize(r, 28, "guard credential hash");
    sr.readRecordEnd(indef);
  }

  private static void requireSize(CborReader r, int size, String what) {
    int got = (int) r.readByteString().byteSize();
    if (got != size) {
      throw new TxFieldRefused(what + " must be " + size + " bytes (got " + got + ")");
    }
  }

  private static void requireBreak(CborReader r) {
    if (!r.tryReadBreak()) {
      throw new CborException("excess terms in an indefinite-length record");
    }
  }

  /**
   * Scan the {@code redeemers} witness (key 5) — Conway map form {@code { [tag, index] => [data,
   * ex_units] }} or the legacy array form — for a guarding redeemer (tag 6). Returns true on the
   * first tag-6 key; skips every redeemer value.
   */
  private static boolean scanRedeemers(CborReader r) {
    if (r.peekMajorType() == 5) { // Conway map form
      long n = r.readMapHeader();
      boolean indef = n < 0;
      long i = 0;
      while (indef ? !r.tryReadBreak() : i < n) {
        i++;
        StrictCborReader sr = new StrictCborReader(r);
        // the key is a CBORGroup, decodeRecordNamed (Group.hs:33-35, Conway/Scripts.hs:292,
        // d93c6546)
        boolean keyIndef = sr.readRecordHeader(2); // key: [tag, index], either spelling
        long tag = r.readUInt();
        r.readUInt(); // index
        sr.readRecordEnd(keyIndef);
        r.skipValue(); // value: [data, ex_units]
        if (tag == REDEEMER_TAG_GUARDING) {
          return true;
        }
      }
      return false;
    }
    // legacy array form: [ [tag, index, data, ex_units], ... ]
    if (r.peekMajorType() == 6) {
      r.readTag();
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      StrictCborReader sr = new StrictCborReader(r);
      // list form: decodeRecordNamed "Redeemer" (const 4) (Alonzo/TxWits.hs:591-599, d93c6546)
      boolean indefRedeemer = sr.readRecordHeader(4); // [tag, index, data, ex_units]
      long tag = r.readUInt();
      r.readUInt(); // index
      r.skipValue(); // data
      r.skipValue(); // ex_units
      sr.readRecordEnd(indefRedeemer);
      if (tag == REDEEMER_TAG_GUARDING) {
        return true;
      }
    }
    return false;
  }
}
