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
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Conway {@code script_data_hash} (the ledger's {@code scriptIntegrityHash} / WitnessPPData hash,
 * HE-C3, {@code lode/plan/honest-enforcing-node.md}). The hash binds a transaction's redeemers,
 * datums, and the cost-model "language views" of the languages its scripts use, so a script cannot
 * be evaluated against tampered cost parameters:
 *
 * <pre>
 *   script_data_hash = Blake2b_256( originalBytes(redeemers) ‖ datums_bytes ‖ langview_bytes )
 * </pre>
 *
 * with the field <b>absent</b> (the ledger's {@code SNothing}) iff redeemers, datums, and the
 * language-view set are all empty. The pieces, in this exact order, no separators (cardano-ledger
 * {@code Cardano.Ledger.Alonzo.Tx.ScriptIntegrity}'s {@code originalBytes}):
 *
 * <ol>
 *   <li>the redeemers' <b>original wire CBOR</b> (Conway: a map {@code {[tag,index] => [data,
 *       exunits]}}) — re-use the bytes as received, never a re-encode;
 *   <li>the datums' original wire CBOR (values-only array; <b>empty datums contribute zero
 *       bytes</b>, not {@code 0x80});
 *   <li>{@link #languageViews}: the {@code encodeLangViews} CBOR map (this class encodes it fresh).
 * </ol>
 *
 * <p><b>Language views.</b> {@code getLanguageView} differs by language ({@code
 * Cardano.Ledger.Alonzo.PParams}): PlutusV2/V3/V4 are direct — key = the bare language tag ({@code
 * 0x01}/{@code 0x02}/{@code 0x03}), value = the cost-model parameters as a <em>definite</em> CBOR
 * array. PlutusV1 is "double-bagged" for bug-compatibility — key = the tag wrapped in a CBOR
 * byte-string ({@code 0x41 0x00}), value = an <em>indefinite</em> cost-model array wrapped again in
 * a CBOR byte-string. The map is sorted by key bytes <b>shortLex</b> (shorter first, then
 * lexicographic), so V2/V3/V4's 1-byte keys precede V1's 2-byte key.
 *
 * <p><b>Status (HE-C3, L-SDH).</b> {@link #scriptDataHash(byte[], Set, CostModels, int)} computes
 * the hash straight from a transaction's original witness-set bytes, the language set its needed
 * Plutus scripts use, and the deployed cost models. It is the rule upstream's UTXOW runs ({@code
 * checkScriptIntegrityHash}, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:278-298}): the mempool enforces it, the
 * block path counts a mismatch and enforces only on an explicit opt-in.
 */
public final class ScriptIntegrity {

  private ScriptIntegrity() {}

  /**
   * The CBOR language tag: PlutusV1=0, PlutusV2=1, PlutusV3=2, PlutusV4=3 (cardano-ledger {@code
   * Language}). PlutusV4's view is {@code latestLangDepView} like V2 and V3: the bare tag {@code
   * 0x03} and the cost model as a definite list (cardano-ledger {@code 505fa722}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:553, :568}; the same lines at the pin
   * {@code a8202cd7f3}, {@code :564, :579} in the relays' {@code cardano-ledger-conway-1.22.1.0}).
   */
  private static long langTag(Language lang) {
    return switch (lang) {
      case V1 -> CostModels.PLUTUS_V1;
      case V2 -> CostModels.PLUTUS_V2;
      case V3 -> CostModels.PLUTUS_V3;
      case V4 -> CostModels.PLUTUS_V4;
    };
  }

  /**
   * Encode the {@code encodeLangViews} CBOR map for the cost models of the languages a
   * transaction's scripts use. {@code costModels} maps each present language to its cost-model
   * parameter vector (the flat signed-int64 list from the protocol parameters); a {@code null}
   * value means the language has no cost model (encoded as CBOR {@code null}). An empty map yields
   * the empty CBOR map {@code 0xA0}.
   */
  public static byte[] languageViews(Map<Language, long[]> costModels) {
    // Build (keyBytes, valueBytes) per language, then sort by key bytes shortLex.
    List<byte[][]> entries = new ArrayList<>();
    for (Map.Entry<Language, long[]> e : costModels.entrySet()) {
      Language lang = e.getKey();
      long[] params = e.getValue();
      byte[] cm =
          params == null ? new byte[] {(byte) 0xF6} : costModelArray(params, lang == Language.V1);
      byte[] key;
      byte[] value;
      if (lang == Language.V1) {
        key = bstr(cborUInt(langTag(lang))); // double-bag the tag: 0x41 0x00
        value = bstr(cm); // double-bag the (indefinite) cost-model array
      } else {
        key = cborUInt(langTag(lang)); // bare tag 0x01 / 0x02
        value = cm; // bare definite array
      }
      entries.add(new byte[][] {key, value});
    }
    entries.sort(Comparator.comparing(kv -> kv[0], ScriptIntegrity::shortLex));

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeAll(out, majorHeader(5, entries.size())); // definite map header (encodeMapLen)
    for (byte[][] kv : entries) {
      writeAll(out, kv[0]);
      writeAll(out, kv[1]);
    }
    return out.toByteArray();
  }

  /**
   * The {@code script_data_hash} of a transaction, or {@link Optional#empty()} (the ledger's {@code
   * SNothing}) when there is nothing to bind. {@code redeemers} and {@code datums} are the
   * <b>original wire bytes</b> (empty/absent ⇒ pass {@code null} or a zero-length array); {@code
   * languageViews} is from {@link #languageViews}. An empty/absent triple yields {@code
   * Optional.empty()}; otherwise Blake2b-256 of the concatenation.
   */
  public static Optional<byte[]> scriptDataHash(
      byte[] redeemers, byte[] datums, byte[] languageViews) {
    boolean noRedeemers = redeemers == null || redeemers.length == 0;
    boolean noDatums = datums == null || datums.length == 0;
    boolean noViews = isEmptyMap(languageViews);
    if (noRedeemers && noDatums && noViews) {
      return Optional.empty();
    }
    return Optional.of(Blake2b.hash256(preimage(redeemers, datums, languageViews)));
  }

  /**
   * The exact byte preimage the hash is taken over: {@code redeemers ‖ datums ‖ languageViews}
   * (each piece omitted when {@code null}). Exposed so the concatenation order is directly
   * testable.
   */
  public static byte[] preimage(byte[] redeemers, byte[] datums, byte[] languageViews) {
    int total =
        (redeemers != null ? redeemers.length : 0)
            + (datums != null ? datums.length : 0)
            + (languageViews != null ? languageViews.length : 0);
    byte[] out = new byte[total];
    int pos = 0;
    if (redeemers != null) {
      System.arraycopy(redeemers, 0, out, pos, redeemers.length);
      pos += redeemers.length;
    }
    if (datums != null) {
      System.arraycopy(datums, 0, out, pos, datums.length);
      pos += datums.length;
    }
    if (languageViews != null) {
      System.arraycopy(languageViews, 0, out, pos, languageViews.length);
    }
    return out;
  }

  /**
   * The {@code script_data_hash} a transaction must declare, computed from its <b>original</b>
   * witness-set bytes — upstream's {@code hashScriptIntegrity <$> mkScriptIntegrity pp tx langs}
   * (cardano-ledger {@code a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:
   * 391-418}). {@link Optional#empty()} is {@code SNothing}: no redeemers, no datums and no
   * languages.
   *
   * <p>Each piece is taken the way upstream takes it:
   *
   * <ul>
   *   <li><b>Redeemers</b> — the witness-set key-5 value exactly as it arrived ({@code
   *       originalBytes}). When key 5 is absent the witness decoder's default {@code Redeemers
   *       mempty} applies, memoised at the era's lowest version: the empty map {@code 0xA0} from
   *       protocol 9 (Conway) on, the empty list {@code 0x80} before ({@code
   *       Alonzo/TxWits.hs:160-171}). That default reaches the preimage whenever the transaction
   *       carries datums but no redeemers.
   *   <li><b>Datums</b> — the key-4 value exactly as it arrived, or <b>no bytes at all</b> when the
   *       datum set is empty or absent ({@code if null d then mempty}).
   *   <li><b>Language views</b> — {@link #languageViews} over {@code languages}, each with its
   *       cost-model vector from {@code costModels} (CBOR {@code null} when the parameters carry
   *       none). The empty set still contributes the empty map {@code 0xA0}.
   * </ul>
   *
   * @param rawWitnessSet the transaction's {@code transaction_witness_set} as it arrived
   * @param languages the languages of the Plutus scripts the transaction needs and supplies
   *     (upstream's {@code plutusLanguagesUsed})
   * @param costModels the deployed cost models of the protocol parameters in force
   * @param eraMajor the judging era's major, which selects the empty-redeemers default (Conway and
   *     later: {@code 0xA0}; pre-Conway: {@code 0x80}). This is the decoder/era major, not the
   *     enacted ledger major: on a Conway-born chain at major 8 the default is {@code 0xA0}.
   */
  public static Optional<byte[]> scriptDataHash(
      byte[] rawWitnessSet, Set<Language> languages, CostModels costModels, int eraMajor) {
    return scriptDataPreimage(rawWitnessSet, languages, costModels, eraMajor)
        .map(Blake2b::hash256);
  }

  /**
   * The byte preimage {@link #scriptDataHash(byte[], Set, CostModels, int)} hashes — upstream's
   * {@code originalBytes} of the computed {@code ScriptIntegrity} (CN104: the expected-integrity
   * field of {@code ScriptIntegrityHashMismatch}) — or {@link Optional#empty()} when there is
   * nothing to bind.
   */
  public static Optional<byte[]> scriptDataPreimage(
      byte[] rawWitnessSet, Set<Language> languages, CostModels costModels, int eraMajor) {
    byte[][] pieces = witnessPieces(rawWitnessSet);
    byte[] redeemers = pieces[0];
    byte[] datums = pieces[1];
    // Upstream tests the DECODED redeemer map, not the key: `null (txRedeemers ^. unRedeemersL)`
    // (Alonzo/Tx.hs:413-423 at a8202cd7f3). Before PV 9 the decoder accepts a present but empty
    // list, which binds nothing (WS74: 11,530 such real preprod transactions declare no hash).
    // From PV 9 the decoder refuses an empty container, so this only ever changes pre-Conway.
    if ((redeemers == null || isEmptyContainer(redeemers))
        && datums == null
        && languages.isEmpty()) {
      return Optional.empty();
    }
    Map<Integer, long[]> byLang = costModels.byLanguage();
    Map<Language, long[]> views = new java.util.EnumMap<>(Language.class);
    for (Language lang : languages) {
      views.put(lang, byLang.get((int) langTag(lang)));
    }
    byte[] redeemerBytes =
        redeemers != null ? redeemers : new byte[] {(byte) (eraMajor >= 9 ? 0xA0 : 0x80)};
    return Optional.of(preimage(redeemerBytes, datums, languageViews(views)));
  }

  /**
   * The original bytes of the witness set's redeemers (key 5) and datums (key 4): {@code
   * {redeemers, datums}}, each {@code null} when absent; {@code datums} is also {@code null} when
   * the set is empty, since an empty datum set contributes nothing to the preimage.
   */
  static byte[][] witnessPieces(byte[] rawWitnessSet) {
    // WS75: walk the normalized witness set (a redeemer's ex_units framed header-first, valid below
    // decoder version 12, reads as a definite record) but cut each piece from the VERBATIM bytes:
    // the node hashes the original bytes (MemoBytes), and normalization keeps the offsets of the
    // redeemers and datums items (TxPartGrammar).
    byte[] walked = TxPartGrammar.normalize(rawWitnessSet, TxPartGrammar.Part.WITNESS_SET);
    CborReader r = new CborReader(MemorySegment.ofArray(walked));
    byte[][] pieces = new byte[2][];
    ConwayCbor.forEachMapEntryNoDuplicateKeys(
        r,
        key -> {
          if (key == 5 || key == 4) {
            long start = r.position();
            r.skipValue();
            byte[] raw = Arrays.copyOfRange(rawWitnessSet, (int) start, (int) r.position());
            if (key == 5) {
              pieces[0] = raw;
            } else {
              pieces[1] = isEmptySet(raw) ? null : raw;
            }
          } else {
            r.skipValue();
          }
        });
    return pieces;
  }

  /** Whether {@code raw} is an empty {@code set<plutus_data>}, tagged 258 or not. */
  private static boolean isEmptySet(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    int[] count = {0};
    ConwayCbor.forEachSetItem(
        r,
        () -> {
          count[0]++;
          r.skipValue();
        });
    return count[0] == 0;
  }

  // ---- CBOR primitives (a minimal, byte-exact emitter for the shapes langViews needs) ----------

  /** A cost-model parameter array: indefinite (PlutusV1 legacy quirk) or definite (V2/V3). */
  private static byte[] costModelArray(long[] params, boolean indefinite) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(params.length * 5 + 16);
    if (indefinite) {
      out.write(0x9F); // indefinite-length array start
      for (long p : params) {
        writeCborInt(out, p);
      }
      out.write(0xFF); // break
    } else {
      writeMajorHeader(out, 4, params.length); // definite array header
      for (long p : params) {
        writeCborInt(out, p);
      }
    }
    return out.toByteArray();
  }

  /**
   * Write a CBOR signed integer directly: non-negative ⇒ major 0, negative ⇒ major 1 ({@code
   * -1-v}), both in minimal-length form — so cost-model parameters encode with no per-element
   * array.
   */
  private static void writeCborInt(ByteArrayOutputStream out, long v) {
    if (v >= 0) {
      writeMajorHeader(out, 0, v);
    } else {
      writeMajorHeader(out, 1, -1 - v);
    }
  }

  /** Wrap {@code bytes} in a CBOR byte-string (major type 2). */
  private static byte[] bstr(byte[] bytes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length + 5);
    writeMajorHeader(out, 2, bytes.length);
    writeAll(out, bytes);
    return out.toByteArray();
  }

  /** A CBOR unsigned integer (major type 0). */
  private static byte[] cborUInt(long v) {
    return majorHeader(0, v);
  }

  /** A CBOR head for {@code major} with argument {@code n} (canonical minimal-length encoding). */
  private static byte[] majorHeader(int major, long n) {
    int mt = major << 5;
    if (n < 24) {
      return new byte[] {(byte) (mt | (int) n)};
    } else if (n < 0x100L) {
      return new byte[] {(byte) (mt | 24), (byte) n};
    } else if (n < 0x10000L) {
      return new byte[] {(byte) (mt | 25), (byte) (n >> 8), (byte) n};
    } else if (n < 0x100000000L) {
      return new byte[] {
        (byte) (mt | 26), (byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n
      };
    } else {
      return new byte[] {
        (byte) (mt | 27),
        (byte) (n >> 56),
        (byte) (n >> 48),
        (byte) (n >> 40),
        (byte) (n >> 32),
        (byte) (n >> 24),
        (byte) (n >> 16),
        (byte) (n >> 8),
        (byte) n
      };
    }
  }

  /**
   * Write a CBOR head for {@code major} with argument {@code n} directly (canonical minimal-length
   * encoding) — the streaming form of {@link #majorHeader}.
   */
  private static void writeMajorHeader(ByteArrayOutputStream out, int major, long n) {
    int mt = major << 5;
    if (n < 24) {
      out.write(mt | (int) n);
    } else if (n < 0x100L) {
      out.write(mt | 24);
      out.write((int) n);
    } else if (n < 0x10000L) {
      out.write(mt | 25);
      out.write((int) (n >> 8));
      out.write((int) n);
    } else if (n < 0x100000000L) {
      out.write(mt | 26);
      out.write((int) (n >> 24));
      out.write((int) (n >> 16));
      out.write((int) (n >> 8));
      out.write((int) n);
    } else {
      out.write(mt | 27);
      out.write((int) (n >> 56));
      out.write((int) (n >> 48));
      out.write((int) (n >> 40));
      out.write((int) (n >> 32));
      out.write((int) (n >> 24));
      out.write((int) (n >> 16));
      out.write((int) (n >> 8));
      out.write((int) n);
    }
  }

  /** shortLex over byte strings: shorter first, then unsigned lexicographic (cardano-ledger). */
  private static int shortLex(byte[] a, byte[] b) {
    if (a.length != b.length) {
      return Integer.compare(a.length, b.length);
    }
    return Arrays.compareUnsigned(a, b);
  }

  /**
   * Whether {@code bytes} is an empty CBOR list or map: definite ({@code 0x80}, {@code 0xA0}),
   * indefinite ({@code 0x9F 0xFF}, {@code 0xBF 0xFF}), or a definite-length empty array/map with a
   * non-canonical 1/2/4/8-byte length argument ({@code 0x98 0x00}, {@code 0x99 0x00 0x00}, {@code
   * 0x9A 0x00 0x00 0x00 0x00}, {@code 0x9B 0x00 x6}, {@code 0xB8 0x00} .. {@code 0xBB 0x00 x6}) — a
   * redeemer container with no entry. The long forms were legal on pre-Conway historical
   * transactions (SDH30-1; {@code Alonzo/Tx.hs:302-329}).
   */
  static boolean isEmptyContainer(byte[] bytes) {
    if (bytes.length == 1) {
      return bytes[0] == (byte) 0x80 || bytes[0] == (byte) 0xA0;
    }
    if (bytes.length == 2
        && (bytes[0] == (byte) 0x9F || bytes[0] == (byte) 0xBF)
        && bytes[1] == (byte) 0xFF) {
      return true;
    }
    if (bytes.length < 2 || bytes.length > 9) {
      return false;
    }
    int b0 = bytes[0] & 0xFF;
    int major = b0 >>> 5;
    int ai = b0 & 0x1F;
    if ((major != 4 && major != 5) || ai < 24 || ai > 27) {
      return false;
    }
    if (bytes.length != 1 + (1 << (ai - 24))) {
      return false;
    }
    for (int i = 1; i < bytes.length; i++) {
      if (bytes[i] != 0x00) {
        return false;
      }
    }
    return true;
  }

  /** Whether {@code bytes} is the empty CBOR map {@code 0xA0} (the empty language-view set). */
  private static boolean isEmptyMap(byte[] bytes) {
    return bytes == null || bytes.length == 0 || (bytes.length == 1 && bytes[0] == (byte) 0xA0);
  }

  private static void writeAll(ByteArrayOutputStream out, byte[] bytes) {
    out.writeBytes(bytes);
  }
}
