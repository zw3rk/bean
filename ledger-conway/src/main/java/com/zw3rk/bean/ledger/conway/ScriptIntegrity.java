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
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
 * Cardano.Ledger.Alonzo.PParams}): PlutusV2/V3 are direct — key = the bare language tag ({@code
 * 0x01}/{@code 0x02}), value = the cost-model parameters as a <em>definite</em> CBOR array.
 * PlutusV1 is "double-bagged" for bug-compatibility — key = the tag wrapped in a CBOR byte-string
 * ({@code 0x41 0x00}), value = an <em>indefinite</em> cost-model array wrapped again in a CBOR
 * byte-string. The map is sorted by key bytes <b>shortLex</b> (shorter first, then lexicographic),
 * so V2/V3's 1-byte keys precede V1's 2-byte key.
 *
 * <p><b>Status (HE-C3).</b> This <em>compute</em> path is implemented and byte-exact-tested against
 * the spec ({@code ScriptIntegrityTest}). The execution-budget half of HE-C3 — bit-exact CPU/mem —
 * is already conformance-green (999/999, {@code ConformanceTest} asserts the budget goldens). The
 * live <em>match</em> (recompute a followed tx's hash and reject on mismatch) is the gated flip: it
 * needs the original-wire redeemer/datum bytes retained through decode and the live cost-model
 * vectors (skipped today in {@code SnapshotLoader}), then runs monitor-only before the enforce flip
 * — the same monitor→enforce discipline as the phase-2 {@code is_valid} recompute (HE-C6).
 */
public final class ScriptIntegrity {

  private ScriptIntegrity() {}

  /**
   * The CBOR language tag: PlutusV1=0, PlutusV2=1, PlutusV3=2 (cardano-ledger {@code Language}).
   */
  private static long langTag(Language lang) {
    return switch (lang) {
      case V1 -> 0;
      case V2 -> 1;
      case V3 -> 2;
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
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (redeemers != null) {
      writeAll(out, redeemers);
    }
    if (datums != null) {
      writeAll(out, datums);
    }
    if (languageViews != null) {
      writeAll(out, languageViews);
    }
    return out.toByteArray();
  }

  // ---- CBOR primitives (a minimal, byte-exact emitter for the shapes langViews needs) ----------

  /** A cost-model parameter array: indefinite (PlutusV1 legacy quirk) or definite (V2/V3). */
  private static byte[] costModelArray(long[] params, boolean indefinite) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (indefinite) {
      out.write(0x9F); // indefinite-length array start
      for (long p : params) {
        writeAll(out, cborInt(p));
      }
      out.write(0xFF); // break
    } else {
      writeAll(out, majorHeader(4, params.length)); // definite array header
      for (long p : params) {
        writeAll(out, cborInt(p));
      }
    }
    return out.toByteArray();
  }

  /** Wrap {@code bytes} in a CBOR byte-string (major type 2). */
  private static byte[] bstr(byte[] bytes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeAll(out, majorHeader(2, bytes.length));
    writeAll(out, bytes);
    return out.toByteArray();
  }

  /** A CBOR unsigned integer (major type 0). */
  private static byte[] cborUInt(long v) {
    return majorHeader(0, v);
  }

  /** A CBOR signed integer: non-negative ⇒ major 0, negative ⇒ major 1 ({@code -1-v}). */
  private static byte[] cborInt(long v) {
    return v >= 0 ? majorHeader(0, v) : majorHeader(1, -1 - v);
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

  /** shortLex over byte strings: shorter first, then unsigned lexicographic (cardano-ledger). */
  private static int shortLex(byte[] a, byte[] b) {
    if (a.length != b.length) {
      return Integer.compare(a.length, b.length);
    }
    return Arrays.compareUnsigned(a, b);
  }

  /** Whether {@code bytes} is the empty CBOR map {@code 0xA0} (the empty language-view set). */
  private static boolean isEmptyMap(byte[] bytes) {
    return bytes == null || bytes.length == 0 || (bytes.length == 1 && bytes[0] == (byte) 0xA0);
  }

  private static void writeAll(ByteArrayOutputStream out, byte[] bytes) {
    out.writeBytes(bytes);
  }
}
