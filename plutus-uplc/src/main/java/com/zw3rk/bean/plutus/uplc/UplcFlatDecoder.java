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
package com.zw3rk.bean.plutus.uplc;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decodes UPLC programs from the binary "flat" format used on-chain.
 *
 * <p>The flat format encodes terms as a bitstream with 4-bit tags:
 *
 * <pre>
 *   VAR(0)     = tag 4b ‖ deBruijnIndex (natural)
 *   DELAY(1)   = tag 4b ‖ term
 *   LAMBDA(2)  = tag 4b ‖ term
 *   APPLY(3)   = tag 4b ‖ term ‖ term
 *   CONST(4)   = tag 4b ‖ constant
 *   FORCE(5)   = tag 4b ‖ term
 *   ERROR(6)   = tag 4b
 *   BUILTIN(7) = tag 4b ‖ builtinIndex (7 bits)
 *   CONSTR(8)  = tag 4b ‖ tag (natural) ‖ [* term]
 * </pre>
 *
 * <p>Natural numbers are encoded as a sequence of 7-bit chunks: each chunk = 1 continuation bit + 7
 * data bits, LSB first.
 *
 * <p>De Bruijn indices are 1-based (0 is invalid).
 */
public final class UplcFlatDecoder {

  private UplcFlatDecoder() {}

  /**
   * Decode a flat-encoded UPLC program <b>without</b> the per-language builtin-availability gate.
   *
   * <p>This accepts every canonical builtin tag regardless of which Plutus ledger language and
   * protocol version the script was submitted under, so it is <b>not</b> the on-chain decode.
   * Consensus callers must use {@link #decode(byte[], CostModelParamOrder.PlutusLanguage, int)},
   * which additionally enforces upstream's {@code builtinsAvailableIn} check. Retained for the
   * textual/round-trip tooling and the conformance corpus, which are language-agnostic by
   * construction.
   *
   * @param bytes the flat-encoded program bytes
   * @return the decoded AST program (names are de Bruijn indices)
   */
  public static UplcAst.Program decode(byte[] bytes) {
    return decode(bytes, null, 0);
  }

  /**
   * Decode a flat-encoded UPLC program as the given Plutus ledger language at the given major
   * protocol version, rejecting any builtin that language/version does not yet enable.
   *
   * <p>cardano-node applies exactly this check inside script deserialisation (upstream {@code
   * PlutusLedgerApi.Common.SerialisedScript.scriptCBORDecoder}'s {@code checkBuiltin} over {@code
   * builtinsAvailableIn ll pv}), so a script naming an unavailable builtin is rejected there —
   * without the gate bean decodes and evaluates it and can return a <em>valid</em> verdict for a
   * transaction the network refuses. See {@link BuiltinAvailability} for the pinned table and its
   * provenance.
   *
   * @param bytes the flat-encoded program bytes
   * @param language the script's Plutus ledger language, or {@code null} to skip the gate (the
   *     ungated tooling behaviour of {@link #decode(byte[])})
   * @param protocolMajor the major protocol version the script is being validated under, as the
   *     plutus release reads its tables at it ({@link PlutusRules#protocolVersion} of the
   *     ledger's): the builtin, Plutus Core version and decode-bound tables are read at this
   *     version; the Plutus Core version table is plutus 1.68's ({@link PlutusRules#LEGACY_1_68})
   * @return the decoded AST program (names are de Bruijn indices)
   */
  public static UplcAst.Program decode(
      byte[] bytes, CostModelParamOrder.PlutusLanguage language, int protocolMajor) {
    return decode(bytes, language, protocolMajor, PlutusRules.LEGACY_1_68);
  }

  /**
   * As {@link #decode(byte[], CostModelParamOrder.PlutusLanguage, int)}, reading the Plutus Core
   * version table of the release {@code rules} ({@link PlcVersionAvailability#isAvailable(
   * UplcAst.Version, CostModelParamOrder.PlutusLanguage, int, PlutusRules)}): plutus 1.71.0.0 lets
   * every language declare 1.2.0 from protocol version 12, 1.68.0.0 never.
   *
   * @param rules the plutus release whose Plutus Core version table applies
   */
  public static UplcAst.Program decode(
      byte[] bytes,
      CostModelParamOrder.PlutusLanguage language,
      int protocolMajor,
      PlutusRules rules) {
    java.util.Objects.requireNonNull(rules, "rules");
    // Run the recursive-descent decode on a worker with a large, FIXED stack so the explicit
    // MAX_TERM_DEPTH cap (not the caller's -Xss) bounds nesting. The flat term decoder recurses per
    // Delay/Lambda/Apply/Force/Constr/Case; on a default ~512 KiB stack a ~5 KiB adversarial script
    // of nested Force overflows the native stack with an uncatchable StackOverflowError BEFORE the
    // evaluator's budget ever runs — a cheap phase-2 DoS, and -Xss-dependent ⇒ a consensus
    // divergence. The big worker stack guarantees the cap fires first, failing closed with a clean
    // exception. (lode/research/fuzzing/uplc-attack-surface.md U-1.)
    return DeepStack.run(
        "uplc-flat-decode", () -> decodeProgram(bytes, language, protocolMajor, rules));
  }

  /**
   * The maximum term-nesting depth the decoder descends before failing closed. Far above any real
   * compiled script (a 100 000-deep term is ~50 KiB of pure Force/Apply spine) yet bounded so the
   * worker stack cannot overflow — an explicit, platform-independent boundary.
   */
  static final int MAX_TERM_DEPTH = 100_000;

  /**
   * P-FLAT: the protocol version from which the ledger decoder bounds constr fields and constant
   * types — plutus {@code 252301cb}, {@code PlutusLedgerApi/Common/Versions.hs maxBoundsByPV}:
   * {@code if pv >= vanRossemPV then MaxBounds {mbHeader = 32, mbConstr = 1024} else maxBound}.
   * {@code SerialisedScript.hs scriptCBORDecoder} applies them ({@code checkConstr} on the field
   * count, {@code checkConstant} on {@code defaultUniSize} of the constant's type). Only the gated
   * (ledger) decode applies them, as only the ledger decoder does upstream.
   */
  private static final int VAN_ROSSEM_PV = 11;

  /** {@code mbConstr} from {@link #VAN_ROSSEM_PV}: the most fields a constr may carry. */
  static final int MAX_CONSTR_FIELDS = 1024;

  /**
   * {@code mbHeader} from {@link #VAN_ROSSEM_PV}: the largest {@code defaultUniSize} of a
   * constant's type. {@code defaultUniSize} counts one per type constructor plus one per
   * application, which is exactly the number of 4-bit tags in the flat type list.
   */
  static final int MAX_CONSTANT_TYPE_SIZE = 32;

  /**
   * The program decodes as a whole (version header, term and end of input) but fails a check
   * upstream makes in PHASE 2, never in {@code deserialiseScript}. Script well-formedness (phase 1)
   * therefore accepts it. A subtype of {@link IllegalArgumentException}: every caller that catches
   * the latter is unchanged.
   */
  public abstract static sealed class Phase2DecodeFailure extends IllegalArgumentException
      permits PlcVersionUnavailableException, FreeVariableException {
    private static final long serialVersionUID = 1L;

    Phase2DecodeFailure(String message) {
      super(message);
    }
  }

  /**
   * The program decodes as a whole but declares a Plutus Core language version its ledger language
   * does not enable at the protocol version. Upstream makes this a PHASE-2 failure ({@code
   * mkTermToEvaluate}, {@code PlutusLedgerApi/Common/Eval.hs:113-122}; Note [Checking the Plutus
   * Core language version] {@code :311-316}). A version component above {@code Integer.MAX_VALUE}
   * is also this case: upstream's {@code Version} holds three unbounded {@code Natural}s ({@code
   * PlutusCore/FlatInstances.hs:176-178}), such a version is in no {@code plcVersionsAvailableIn}
   * set, and the decode itself is fine.
   */
  public static final class PlcVersionUnavailableException extends Phase2DecodeFailure {
    private static final long serialVersionUID = 1L;

    PlcVersionUnavailableException(String message) {
      super(message);
    }
  }

  /**
   * The program decodes as a whole but names a de Bruijn index that does not fit bean's {@code int}
   * index (above {@code Integer.MAX_VALUE}). Upstream's {@code Index} is a {@code Word64} ({@code
   * PlutusCore/DeBruijn/Internal.hs:102}), so such an index decodes, and the term is refused only
   * by {@code checkScope} in {@code mkTermToEvaluate} ({@code Eval.hs:123-125}): PHASE 2. No real
   * term can bind 2^31 lambdas ({@link #MAX_TERM_DEPTH}), so the variable is always free.
   */
  public static final class FreeVariableException extends Phase2DecodeFailure {
    private static final long serialVersionUID = 1L;

    FreeVariableException(String message) {
      super(message);
    }
  }

  private static UplcAst.Program decodeProgram(
      byte[] bytes,
      CostModelParamOrder.PlutusLanguage language,
      int protocolMajor,
      PlutusRules rules) {
    FlatReader r = new FlatReader(bytes);
    r.language = language;
    r.protocolMajor = protocolMajor;
    UplcAst.Version version = decodeVersion(r);
    if (r.versionOutOfRange != null && language == null) {
      // Ungated tooling path: no availability judgement to defer the version to, and a saturated
      // component would be a wrong version. Fail closed, as before.
      throw new IllegalArgumentException(r.versionOutOfRange);
    }
    // AR2-05: the declared PLC language version must be one this ledger language ENABLES at this
    // protocol version. Upstream checks exactly this in `mkTermToEvaluate`
    // (PlutusLedgerApi/Common/Eval.hs:118-121, `v `Set.member` plcVersionsAvailableIn ll pv` →
    // PlutusCoreLanguageNotAvailableError), and its own Note [Checking the Plutus Core language
    // version] (Eval.hs:311-316) records that this makes it a PHASE-2 failure — which is precisely
    // what throwing here yields, because Phase2Validator runs the decode inside the per-redeemer
    // try/catch. Ungated (language == null) this is the tooling path, exactly as for builtins.
    // Without it a script declaring 2.0.0 / 0.0.0 / 999.0.0 — rejected upstream at every protocol
    // version — decoded and evaluated in bean, and a V1/V2 1.1.0 script was additionally granted
    // Constr/Case on a pre-vanRossem chain. See PlcVersionAvailability for the pinned table, which
    // is the release's: 1.2.0 exists only in plutus 1.71's.
    String unavailable = null;
    if (language != null
        && (r.versionOutOfRange != null
            || !PlcVersionAvailability.isAvailable(version, language, protocolMajor, rules))) {
      unavailable =
          "flat: Plutus Core language version "
              + r.versionText()
              + " is not available in language "
              + language
              + " at protocol version "
              + protocolMajor;
    }
    // Term decoding is version-sensitive (Constr/Case are 1.1.0+), so publish the header version on
    // the reader before descending. Reading it and then discarding it let the on-chain path accept
    // sums-of-products terms in a 1.0.0 program that cardano-node rejects.
    r.version = version;
    if (unavailable != null) {
      // NDC-2: the version is judged in PHASE 2 upstream, but the rest of the script is judged by
      // `deserialiseScript` in PHASE 1. Finish the decode so a caller can tell "decodes, but its
      // declared version is unavailable" (PlcVersionUnavailableException, a well-formed script)
      // from "does not even decode" (a plain IllegalArgumentException, a malformed one). Every
      // caller of the unchanged contract still sees one IllegalArgumentException carrying the
      // version message, so phase 2 behaves exactly as before.
      try {
        decodeTerm(r);
        r.requireEndAfterFiller();
      } catch (RuntimeException brokenToo) {
        IllegalArgumentException both = new IllegalArgumentException(unavailable);
        both.addSuppressed(brokenToo);
        throw both;
      }
      if (r.freeIndex != null) {
        unavailable += "; " + r.freeIndex;
      }
      throw new PlcVersionUnavailableException(unavailable);
    }
    UplcAst.Term term = decodeTerm(r);
    r.requireEndAfterFiller(); // U-4: reject trailing bytes (RemainderError)
    if (r.freeIndex != null) {
      // Decoded whole, so only now: an index too wide for the AST is a phase-2 (checkScope)
      // failure.
      throw new FreeVariableException(r.freeIndex);
    }
    return new UplcAst.Program(version, term);
  }

  // ---- FlatReader -----------------------------------------------------------

  private static final class FlatReader {
    final byte[] buf;
    int bytePos;
    int bitPos; // 0-7
    int termDepth; // current term-nesting depth (U-1 guard)

    /**
     * The program's declared UPLC version, set once the header is decoded. Term decoding needs it
     * because the sums-of-products terms (Constr/Case) exist only from 1.1.0 — see {@link
     * #supportsSumsOfProducts()}.
     */
    UplcAst.Version version;

    /**
     * The Plutus ledger language the script is being decoded as, or {@code null} for the ungated
     * tooling path. Builtin availability is a function of this AND {@link #protocolMajor} — see
     * {@link BuiltinAvailability}.
     */
    CostModelParamOrder.PlutusLanguage language;

    /** The major protocol version the script is being validated under. Ignored when ungated. */
    int protocolMajor;

    /**
     * Non-null when a version component exceeded {@code Integer.MAX_VALUE} (the message). The
     * component was saturated to {@code Integer.MAX_VALUE}, which keeps every comparison the
     * decoder makes (the {@code >= 1.1.0} Constr/Case gate, availability: a saturated version
     * equals no known version) the same as for the unbounded value. The saturated {@link #version}
     * is never returned: {@link #decodeProgram} throws once the term has been decoded.
     */
    String versionOutOfRange;

    /** The version components as written, unsaturated; {@link #versionText} renders them. */
    BigInteger[] versionParts;

    /**
     * The version as written, for messages: built on demand (the error path only) and bounded, see
     * {@link UplcFlatDecoder#renderComponent}.
     */
    String versionText() {
      return renderComponent(versionParts[0])
          + "."
          + renderComponent(versionParts[1])
          + "."
          + renderComponent(versionParts[2]);
    }

    /** Non-null when a de Bruijn index did not fit an {@code int}: the first such index. */
    String freeIndex;

    /**
     * Reusable constant-type tag buffer: the 4-bit tags of the constant type under decode. Reset
     * ({@code typeTagLen = 0}) at the start of every {@code decodeConstType} call — the reader
     * decodes many constants, and a previous constant's tags must never leak into the next one.
     */
    int[] typeTags = new int[16];

    /** The number of valid tags in {@link #typeTags}. */
    int typeTagLen;

    /** The read cursor into {@link #typeTags} while parsing one constant type. */
    int typeTagPos;

    /**
     * Reusable 7-bit-chunk scratch for {@link #readNatural}: one flat program decodes many naturals
     * (versions, indices, tags, constants), and a fresh array per call is pure churn. The valid
     * prefix is always {@code [0, n)} for the current call — no state leaks between calls.
     */
    private byte[] naturalChunks = new byte[16];

    FlatReader(byte[] buf) {
      this.buf = buf;
    }

    /** Whether the vanRossem decode bounds apply: the gated ledger decode at protocol 11 on. */
    boolean vanRossemBounds() {
      return language != null && protocolMajor >= VAN_ROSSEM_PV;
    }

    /**
     * P-FLAT: consume a flat filler — zero bits up to and including a one bit ({@code
     * PlutusCore/Flat/Decoder/Strict.hs dFiller}, the {@code 0*1} of {@code Filler.hs}). It may run
     * over a byte boundary; running out of input is a failure.
     */
    void readFiller() {
      while (readBit() == 0) {
        // zero bits of padding
      }
    }

    /**
     * Whether the declared version admits Constr/Case. The textual parser enforces the same rule
     * (UplcParser.parseConstr); before this, the flat path — the ON-CHAIN path — did not, so a
     * 1.0.0 script carrying Constr decoded and evaluated here while cardano-node rejected it at
     * script deserialization.
     */
    boolean supportsSumsOfProducts() {
      return version != null
          && (version.major() > 1 || (version.major() == 1 && version.minor() >= 1));
    }

    void requireSumsOfProducts(String term) {
      if (!supportsSumsOfProducts()) {
        throw new IllegalArgumentException(
            "flat: " + term + " requires UPLC version >= 1.1.0, got " + version);
      }
    }

    /** Enter a nested term; fail closed past {@link #MAX_TERM_DEPTH}. */
    void enterTerm() {
      if (++termDepth > MAX_TERM_DEPTH) {
        throw new IllegalArgumentException("flat: term nesting depth exceeds " + MAX_TERM_DEPTH);
      }
    }

    void exitTerm() {
      termDepth--;
    }

    int readBit() {
      if (bytePos >= buf.length) throw new IllegalArgumentException("flat: unexpected end");
      int bit = (buf[bytePos] >> (7 - bitPos)) & 1;
      bitPos++;
      if (bitPos >= 8) {
        bitPos = 0;
        bytePos++;
      }
      return bit;
    }

    /**
     * P-FLAT: read an n-bit big-endian integer. Multi-bit extraction that is bit-exact with the old
     * bit-by-bit loop (same values, same {@code IllegalArgumentException("flat: unexpected end")}
     * on the same truncation boundary): each step consumes up to the rest of the current byte, so
     * an 8-bit read is at most two shifts instead of eight method calls.
     */
    int readBits(int n) {
      int v = 0;
      int remaining = n;
      while (remaining > 0) {
        if (bytePos >= buf.length) throw new IllegalArgumentException("flat: unexpected end");
        int avail = 8 - bitPos;
        int take = Math.min(avail, remaining);
        int bits = ((buf[bytePos] & 0xFF) >> (avail - take)) & ((1 << take) - 1);
        v = (v << take) | bits;
        bitPos += take;
        if (bitPos >= 8) {
          bitPos = 0;
          bytePos++;
        }
        remaining -= take;
      }
      return v;
    }

    /**
     * Decode a variable-length natural: 7-bit chunks, least significant first, each preceded by a
     * "more" bit ({@code PlutusCore/Flat/Decoder/Strict.hs dUnsigned}).
     *
     * <p><b>No width cap</b> (P-FLAT, owner decision 2026-09-26). Upstream decodes an {@code
     * Integer} or {@code Natural} with {@code dUnsigned}, whose only bound is {@code bitSizeMaybe}
     * — {@code Nothing} for these types — so any literal the script's bytes can hold is legal. The
     * former 4096-bit cap refused such literals. What the cap really guarded against (C-HIGH-02)
     * was work, not size: the old loop multiplied a growing {@code BigInteger} per chunk, O(n^2).
     * This one collects the chunks and builds the value once, O(n), and every chunk consumes 8
     * input bits, so both work and memory are bounded by the script's own length — itself bounded
     * by the transaction size, as upstream's is. Fixed-width fields narrow afterwards ({@link
     * #readNaturalWord64}).
     */
    BigInteger readNatural() {
      // Single-chunk fast path: values < 128 are one more-bit + 7 data bits.
      int b0 = readBits(8);
      if ((b0 & 0x80) == 0) {
        return BigInteger.valueOf(b0 & 0x7F);
      }
      byte[] chunks = this.naturalChunks;
      chunks[0] = (byte) (b0 & 0x7F);
      int n = 1;
      boolean more = true;
      while (more) {
        more = readBit() == 1;
        if (n == chunks.length) {
          chunks = java.util.Arrays.copyOf(chunks, n * 2);
          this.naturalChunks = chunks;
        }
        chunks[n++] = (byte) readBits(7);
      }
      if (n <= 9) { // up to 63 bits: fits a long
        long v = 0;
        for (int i = n - 1; i >= 0; i--) {
          v = (v << 7) | chunks[i];
        }
        return BigInteger.valueOf(v);
      }
      // Pack the 7-bit chunks into a big-endian magnitude in one pass.
      int bits = 7 * n;
      byte[] magnitude = new byte[(bits + 7) / 8];
      for (int i = 0; i < n; i++) {
        int chunk = chunks[i];
        for (int b = 0; b < 7; b++) {
          if (((chunk >> b) & 1) != 0) {
            int bit = 7 * i + b;
            magnitude[magnitude.length - 1 - (bit >>> 3)] |= (byte) (1 << (bit & 7));
          }
        }
      }
      return new BigInteger(1, magnitude);
    }

    /**
     * Read an unsigned 64-bit field exactly as upstream's {@code dWord64} does ({@code
     * PlutusCore/Flat/Decoder/Strict.hs:165-183}: nine {@code wordStep}s, then {@code lastStep 63},
     * {@code :228-239}). A de Bruijn index ({@code Index = Word64}, {@code
     * DeBruijn/Internal.hs:102}) and a Constr tag ({@code Constr !ann !Word64}) are both read this
     * way. The rule is NOT "any chunk sequence whose value fits 64 bits": the tenth chunk must be
     * the last ({@code "Unexpected extra byte"} otherwise, so an eleventh, zero-padded chunk is a
     * decode failure) and its payload may carry only bit 63 ({@code countLeadingZeros w < 63}
     * fails, so a tenth payload above 1 is a decode failure, while a zero tenth payload, i.e. a
     * ten-chunk zero-padded encoding of a small value, decodes). The former {@code bitLength() <=
     * 64} check accepted a zero-padded 11+-chunk encoding upstream refuses in {@code
     * deserialiseScript}: a phase-1 (NDC-2 script well-formedness) false accept at admission. A tag
     * in [2^63, 2^64) stays legal — bean rejecting a script the reference evaluates is as much a
     * divergence as accepting one — so {@link #readNaturalWord64()} admits the full unsigned range.
     */
    BigInteger readNaturalWord64() {
      long low = 0; // bits 0..62: the first nine chunks
      for (int i = 0; i < 9; i++) {
        boolean more = readBit() == 1;
        long chunk = readBits(7);
        low |= chunk << (7 * i);
        if (!more) {
          return BigInteger.valueOf(low); // < 2^63, never negative
        }
      }
      // lastStep 63: the tenth chunk must end the field and may hold only bit 63.
      boolean more = readBit() == 1;
      int chunk = readBits(7);
      if (more) {
        throw new IllegalArgumentException(
            "flat: unexpected extra byte in an unsigned 64-bit field (more than ten chunks)");
      }
      if (chunk > 1) {
        throw new IllegalArgumentException(
            "flat: unsigned 64-bit field overflows: tenth chunk payload " + chunk);
      }
      BigInteger value = BigInteger.valueOf(low);
      return chunk == 1 ? value.setBit(63) : value;
    }

    /**
     * Primitive-{@code long} variant of {@link #readNaturalWord64}: the same ten-chunk unsigned
     * 64-bit field, returned as the raw bits (a value ≥ 2<sup>63</sup> comes back negative) without
     * a {@link BigInteger} allocation. Callers needing the magnitude compare unsigned or widen with
     * {@code Long.toUnsignedString}.
     */
    long readNaturalWord64Bits() {
      long low = 0; // bits 0..62: the first nine chunks
      for (int i = 0; i < 9; i++) {
        boolean more = readBit() == 1;
        long chunk = readBits(7);
        low |= chunk << (7 * i);
        if (!more) {
          return low; // < 2^63, never negative
        }
      }
      // lastStep 63: the tenth chunk must end the field and may hold only bit 63.
      boolean more = readBit() == 1;
      int chunk = readBits(7);
      if (more) {
        throw new IllegalArgumentException(
            "flat: unexpected extra byte in an unsigned 64-bit field (more than ten chunks)");
      }
      if (chunk > 1) {
        throw new IllegalArgumentException(
            "flat: unsigned 64-bit field overflows: tenth chunk payload " + chunk);
      }
      return chunk == 1 ? (low | Long.MIN_VALUE) : low;
    }

    /**
     * U-4 / P-FLAT: consume the trailing filler and require the input to end exactly there. The
     * pinned decoder reads the program with {@code postAlignedDecoder} (a {@link #readFiller
     * filler}) under {@code strictDecoder}, which fails unless the cursor then sits at the end of
     * the input on a byte boundary ({@code PlutusCore/Flat/Decoder/Run.hs}). So a filler of ones, a
     * filler that stops short of the boundary, a missing filler and trailing bytes all fail.
     */
    void requireEndAfterFiller() {
      readFiller();
      if (bitPos != 0) {
        throw new IllegalArgumentException("flat: filler does not end on a byte boundary");
      }
      if (bytePos != buf.length) {
        throw new IllegalArgumentException(
            "flat: " + (buf.length - bytePos) + " trailing byte(s) after program");
      }
    }
  }

  // ---- Version --------------------------------------------------------------

  private static UplcAst.Version decodeVersion(FlatReader r) {
    BigInteger major = r.readNatural();
    BigInteger minor = r.readNatural();
    BigInteger patch = r.readNatural();
    r.versionParts = new BigInteger[] {major, minor, patch};
    return new UplcAst.Version(
        versionComponent(r, "major", major),
        versionComponent(r, "minor", minor),
        versionComponent(r, "patch", patch));
  }

  /** Components of up to this many bits are printed as decimals; wider ones by bit length. */
  private static final int RENDER_DECIMAL_MAX_BITS = 64;

  /**
   * NDC-A15: a bounded rendering of a version component for an error message. Formatting an
   * unbounded natural as decimal text is quadratic-ish in its size (13.5 ms for a 112,000-bit
   * component in a 16 KB script, 27 times a normal decode, and the text then travelled into the
   * redeemer error and the N2C reject reason), so a component wider than {@value
   * #RENDER_DECIMAL_MAX_BITS} bits is named by its bit length only.
   */
  static String renderComponent(BigInteger value) {
    int bits = value.bitLength();
    return bits <= RENDER_DECIMAL_MAX_BITS ? value.toString() : "<" + bits + "-bit natural>";
  }

  /**
   * One version component, SATURATED at {@code Integer.MAX_VALUE} (never wrapped). Upstream's
   * {@code PlutusCore.Version} carries three unbounded {@code Natural}s (Version.hs:44-45; decoded
   * at {@code FlatInstances.hs:176-178}), so a component above {@code Integer.MAX_VALUE} is a
   * version upstream decodes and then simply never admits ({@code plcVersionsAvailableIn}). {@code
   * (int)} narrowing WRAPS it: {@code 4294967297.1.0} became {@code 1.1.0}, which both flipped the
   * Constr/Case gate open and (post-AR2-05) would have satisfied the availability check for a
   * version upstream rejects. Saturation keeps the ordering against every known version (a
   * saturated component exceeds, and equals, none of them), and {@link
   * FlatReader#versionOutOfRange} makes {@link #decodeProgram} refuse the program as a
   * version-unavailable one, not as an undecodable one.
   */
  private static int versionComponent(FlatReader r, String which, BigInteger value) {
    if (value.bitLength() > 31) {
      if (r.versionOutOfRange == null) {
        r.versionOutOfRange =
            "flat: version " + which + " component too large: " + renderComponent(value);
      }
      return Integer.MAX_VALUE;
    }
    return value.intValue();
  }

  // ---- Term -----------------------------------------------------------------

  /** Decode one term, dispatching on its 4-bit tag. */
  static UplcAst.Term decodeTerm(FlatReader r) {
    r.enterTerm(); // U-1: bound recursion depth (fail closed before any StackOverflow)
    try {
      return decodeTermBody(r);
    } finally {
      r.exitTerm();
    }
  }

  private static UplcAst.Term decodeTermBody(FlatReader r) {
    // Read the 4-bit term tag
    int tag;
    try {
      tag = r.readBits(4);
    } catch (IllegalArgumentException e) {
      // End of stream in list context — malformed input
      throw new IllegalArgumentException("flat: unexpected end of stream in term list", e);
    }

    return switch (tag) {
      case 0 -> { // VAR
        // De Bruijn index: 1-based in flat format, kept 1-based in our AST. Upstream's Index is a
        // Word64 (DeBruijn/Internal.hs:102, decoded by dWord64): a wider value fails to decode
        // (phase 1), a value above Integer.MAX_VALUE decodes and is refused only by checkScope in
        // phase 2 (Eval.hs:123-125). Never (int)-truncate it into an unrelated in-range index (a
        // determinism hazard, PLUTUS-2 / review C3): remember it, keep decoding with a placeholder
        // that is never returned, and let decodeProgram throw FreeVariableException at the end.
        // The primitive 64-bit read avoids a BigInteger per variable; the range check is the
        // same (an unsigned value >= 2^31 comes back as a negative long or above MAX_VALUE).
        long idx = r.readNaturalWord64Bits();
        if (idx < 0 || idx > Integer.MAX_VALUE) {
          if (r.freeIndex == null) {
            r.freeIndex =
                "flat: de Bruijn variable index out of range: " + Long.toUnsignedString(idx);
          }
          yield new UplcAst.Term.Variable(UplcAst.Name.deBruijn(Integer.MAX_VALUE));
        }
        yield new UplcAst.Term.Variable(UplcAst.Name.deBruijn((int) idx));
      }
      case 1 -> // DELAY
          new UplcAst.Term.Delay(decodeTerm(r));
      case 2 -> // LAMBDA
          new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), decodeTerm(r));
      case 3 -> { // APPLY
        UplcAst.Term fn = decodeTerm(r);
        UplcAst.Term arg = decodeTerm(r);
        yield new UplcAst.Term.Apply(fn, arg);
      }
      case 4 -> { // CONST
        yield new UplcAst.Term.Constant(decodeConstant(r));
      }
      case 5 -> // FORCE
          new UplcAst.Term.Force(decodeTerm(r));
      case 6 -> // ERROR
          new UplcAst.Term.Error();
      case 7 -> { // BUILTIN
        int builtinIdx = decodeBuiltinIndex(r);
        yield new UplcAst.Term.Builtin(builtinIdx);
      }
      case 8 -> { // CONSTR
        r.requireSumsOfProducts("constr");
        // Word64, not a signed long: a tag in [2^63, 2^64) is legal upstream.
        BigInteger constrTag = r.readNaturalWord64();
        List<UplcAst.Term> fields = decodeTermList(r);
        if (r.vanRossemBounds() && fields.size() > MAX_CONSTR_FIELDS) {
          throw new IllegalArgumentException(
              "flat: constr with "
                  + fields.size()
                  + " fields is not available in protocol version "
                  + r.protocolMajor);
        }
        yield new UplcAst.Term.Constr(constrTag, fields);
      }
      case 9 -> { // CASE
        r.requireSumsOfProducts("case");
        // Upstream `Flat`: Case arg cs = tag9 ‖ encode arg ‖ encode cs, where cs :: [Term] is the
        // ordinary cons-bit list (1‖term … 0) — exactly a Constr's field list, NOT a
        // length-prefixed
        // or per-branch-tagged sequence. Branches are positional: branch i handles constr tag i, so
        // assign constrTag = list index (matching the textual parser and the CEK's by-tag select).
        UplcAst.Term scrutinee = decodeTerm(r);
        List<UplcAst.Term.Branch> branches = decodeCaseBranches(r);
        yield new UplcAst.Term.Case(scrutinee, branches);
      }
      default -> throw new IllegalArgumentException("flat: unknown term tag " + tag);
    };
  }

  // ---- Constant -------------------------------------------------------------

  // A constant is its type (the Plutus flat encoding of a `DefaultUni`: a list of 4-bit tags, a
  // pre-order traversal where tag 7 = type application) followed by the value. The type is kept:
  // a list constant carries its element type (UplcAst.Const.ProtoList), as upstream keeps the
  // decoded type with the value (`Some (ValueOf uni x)`, plutus-core
  // PlutusCore/FlatInstances.hs:153-161 at 1.67.0.0), so that `mkCons` can check its head.

  private static UplcAst.Const decodeConstant(FlatReader r) {
    return decodeConstValue(r, decodeConstType(r));
  }

  /** Decode the constant type: a flat list (1-prefixed elements, 0-terminated) of 4-bit tags. */
  private static UplcAst.Type decodeConstType(FlatReader r) {
    // Reset the reusable tag buffer (a previous constant's tags must not leak into this one) and
    // fill it straight from the bitstream: no per-constant ArrayList or cursor array.
    r.typeTagLen = 0;
    while (r.readBit() == 1) {
      // Bound the constant-type tag list (and hence parseConstType's recursion depth): no real
      // constant type nests anywhere near this. Fail closed on a pathological nested type (U-1).
      if (r.typeTagLen >= MAX_TERM_DEPTH) {
        throw new IllegalArgumentException(
            "flat: constant type tag list exceeds " + MAX_TERM_DEPTH);
      }
      if (r.typeTagLen == r.typeTags.length) {
        r.typeTags = Arrays.copyOf(r.typeTags, Math.min(r.typeTags.length * 2, MAX_TERM_DEPTH));
      }
      r.typeTags[r.typeTagLen++] = r.readBits(4);
    }
    if (r.vanRossemBounds() && r.typeTagLen > MAX_CONSTANT_TYPE_SIZE) {
      throw new IllegalArgumentException(
          "flat: constant type of size "
              + r.typeTagLen
              + " is not available in protocol version "
              + r.protocolMajor);
    }
    r.typeTagPos = 0;
    UplcAst.Type t = parseConstType(r);
    if (r.typeTagPos != r.typeTagLen) {
      throw new IllegalArgumentException("flat: trailing constant type tags");
    }
    return t;
  }

  /** Parse one type from the pre-order 4-bit tag list. Tag 7 is type application. */
  private static UplcAst.Type parseConstType(FlatReader r) {
    int tag = nextTypeTag(r);
    return switch (tag) {
      case 0 -> UplcAst.Type.INTEGER;
      case 1 -> UplcAst.Type.BYTESTRING;
      case 2 -> UplcAst.Type.STRING;
      case 3 -> UplcAst.Type.UNIT;
      case 4 -> UplcAst.Type.BOOL;
      case 8 -> UplcAst.Type.DATA;
      case 9 -> UplcAst.Type.BLS12_381_G1_ELEMENT;
      case 10 -> UplcAst.Type.BLS12_381_G2_ELEMENT;
      case 11 -> UplcAst.Type.BLS12_381_ML_RESULT;
      case 13 -> UplcAst.Type.VALUE; // CIP-153, DefaultUniValue (Universe.hs:990, 1014 at 1.68)
      case 7 -> { // type application: (list a) = [7,5,a]; (pair a b) = [7,7,6,a,b]; (array a) =
        // [7,12,a]
        int ctor = nextTypeTag(r);
        yield switch (ctor) {
          case 5 -> new UplcAst.Type.ListOf(parseConstType(r));
          case 12 -> new UplcAst.Type.ArrayOf(parseConstType(r));
          case 7 -> {
            int pairTag = nextTypeTag(r);
            if (pairTag != 6) {
              throw new IllegalArgumentException("flat: expected pair tag 6 but got " + pairTag);
            }
            yield new UplcAst.Type.PairOf(parseConstType(r), parseConstType(r));
          }
          default ->
              throw new IllegalArgumentException("flat: unexpected type-application tag " + ctor);
        };
      }
      default -> throw new IllegalArgumentException("flat: unknown constant type tag " + tag);
    };
  }

  /**
   * The next tag of the constant type under parse. A truncated type-application reads past the tags
   * the bitstream provided; the old list-backed parse threw there, and so does this one.
   */
  private static int nextTypeTag(FlatReader r) {
    if (r.typeTagPos >= r.typeTagLen) {
      throw new IllegalArgumentException("flat: truncated constant type");
    }
    return r.typeTags[r.typeTagPos++];
  }

  /** Decode a constant value given its (already-decoded) type. */
  private static UplcAst.Const decodeConstValue(FlatReader r, UplcAst.Type type) {
    return switch (type) {
      case UplcAst.Type.Ground ground ->
          switch (ground) {
            case INTEGER -> new UplcAst.Const.IntegerValue(decodeZigzag(r));
            case BYTESTRING -> new UplcAst.Const.ByteStringValue(readChunkedBytes(r));
            case STRING -> new UplcAst.Const.StringValue(utf8(readChunkedBytes(r)));
            case UNIT -> new UplcAst.Const.UnitValue();
            case BOOL -> UplcAst.Const.BoolValue.of(r.readBit() == 1);
            // AR2-25: upstream validates a `con data` constant's CBOR right here, at flat decode —
            // Data's Flat instance is `deriving via FlatViaSerialise` (FlatInstances.hs:126), whose
            // decode runs the full PlutusCore.Data.decodeData (Data.hs:208-307). bean used to store
            // the bytes raw and only look when a un*Data builtin did, so a constant carrying a
            // >64-byte leaf, an oversized bignum limb or a tag-102 index beyond Word64 evaluated
            // here while every other node refused the script outright.
            case DATA -> {
              byte[] d = readChunkedBytes(r);
              PlutusDataValidator.validateFlatConstant(d);
              yield new UplcAst.Const.DataValue(d); // CBOR bytes
            }
            // DEF-05 (CB-1): Upstream refuses to flat-decode BLS constants at all
            // (PlutusCore/Crypto/BLS12_381/G1.hs:75-79: "decode = fail 'decoding BLS constants is
            // not supported'").
            // On-chain, BLS group elements and pairing results can only arise via builtins
            // (e.g. bls12_381_G*_uncompress), never as flat-encoded literals.
            case BLS12_381_G1_ELEMENT ->
                throw new IllegalArgumentException(
                    "flat: decoding BLS12-381 G1 constants is not supported");
            case BLS12_381_G2_ELEMENT ->
                throw new IllegalArgumentException(
                    "flat: decoding BLS12-381 G2 constants is not supported");
            case BLS12_381_ML_RESULT ->
                throw new IllegalArgumentException(
                    "flat: decoding BLS12-381 MlResult constants is not supported");
            case VALUE -> decodeValue(r);
          };
      // The list and the array keep the element type they were decoded with, also when they have
      // no elements.
      case UplcAst.Type.ListOf(var elem) ->
          new UplcAst.Const.ProtoList(elem, decodeConstList(r, elem));
      case UplcAst.Type.ArrayOf(var elem) ->
          new UplcAst.Const.ProtoArray(elem, decodeConstList(r, elem));
      case UplcAst.Type.PairOf(var a, var b) ->
          new UplcAst.Const.ProtoPair(decodeConstValue(r, a), decodeConstValue(r, b));
    };
  }

  /** Decode a flat list of constants of the given element type (1-prefixed, 0-terminated). */
  private static List<UplcAst.Const> decodeConstList(FlatReader r, UplcAst.Type elem) {
    List<UplcAst.Const> elems = new ArrayList<>();
    while (r.readBit() == 1) {
      elems.add(decodeConstValue(r, elem));
    }
    return elems;
  }

  /**
   * Read a byte string: align to the next byte boundary, then a sequence of blocks — each a 1-byte
   * length (0–255) followed by that many bytes — terminated by a zero-length block. Used for
   * bytestring / string / data values (BLS elements have no flat literal form — their decode
   * refuses, matching upstream plutus).
   */
  private static byte[] readChunkedBytes(FlatReader r) {
    // P-FLAT: the pre-alignment is a real filler (dByteString = dFiller >> dByteString_), and the
    // chunks must then start on a byte boundary (Decoder/Prim.hs getChunksInfo: "usedBits /= 0").
    r.readFiller();
    if (r.bitPos != 0) {
      throw new IllegalArgumentException("flat: byte string does not start on a byte boundary");
    }
    // Fast paths: an empty string allocates nothing but the result, and a single-chunk string is
    // sliced out directly — the ByteArrayOutputStream is only for genuinely chunked values.
    if (r.bytePos >= r.buf.length) {
      throw new IllegalArgumentException("flat: truncated byte-string block length");
    }
    int firstLen = r.buf[r.bytePos++] & 0xFF;
    if (firstLen == 0) {
      return new byte[0];
    }
    if (r.bytePos + firstLen > r.buf.length) {
      throw new IllegalArgumentException("flat: truncated byte-string chunk");
    }
    int firstStart = r.bytePos;
    r.bytePos += firstLen;
    if (r.bytePos >= r.buf.length) {
      throw new IllegalArgumentException("flat: truncated byte-string block length");
    }
    int secondLen = r.buf[r.bytePos++] & 0xFF;
    if (secondLen == 0) {
      return java.util.Arrays.copyOfRange(r.buf, firstStart, firstStart + firstLen);
    }
    // Two-pass exact-size multi-chunk decode: scan the chunk lengths first (validating bounds as
    // the stream would), then copy each chunk once into a single exact array — no growable buffer.
    int scanPos = r.bytePos;
    int len = secondLen;
    int total = firstLen;
    while (len != 0) {
      if (scanPos + len > r.buf.length) {
        throw new IllegalArgumentException(
            "flat bytes chunk overruns buffer: pos="
                + scanPos
                + " len="
                + len
                + " buf="
                + r.buf.length);
      }
      scanPos += len;
      total += len;
      if (scanPos >= r.buf.length) {
        throw new IllegalArgumentException("unexpected end of flat input in byte chunks");
      }
      len = r.buf[scanPos++] & 0xFF;
    }
    byte[] out = new byte[total];
    System.arraycopy(r.buf, firstStart, out, 0, firstLen);
    int dst = firstLen;
    int copyPos = r.bytePos;
    len = secondLen;
    while (len != 0) {
      System.arraycopy(r.buf, copyPos, out, dst, len);
      copyPos += len;
      dst += len;
      len = r.buf[copyPos++] & 0xFF;
    }
    r.bytePos = scanPos;
    return out;
  }

  /**
   * P-FLAT: decode a {@code string} constant's UTF-8, failing on malformed input as the pinned
   * decoder does ({@code PlutusCore/Flat/Decoder/Strict.hs dUTF8}: {@code decodeUtf8'} → {@code
   * fail}) instead of substituting U+FFFD.
   */
  private static String utf8(byte[] bytes) {
    try {
      return Builtins.STRICT_UTF8_DECODER.get().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    } catch (java.nio.charset.CharacterCodingException e) {
      throw new IllegalArgumentException("flat: string constant is not valid UTF-8", e);
    }
  }

  /** The longest currency symbol or token name a Value key may be ({@code Value.hs maxKeyLen}). */
  private static final int VALUE_MAX_KEY_LENGTH = 32;

  /** The bounds of a Value quantity, a signed 128-bit integer ({@code Value.hs Quantity}). */
  private static final BigInteger VALUE_QUANTITY_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);

  private static final BigInteger VALUE_QUANTITY_MIN = BigInteger.ONE.shiftLeft(127).negate();

  /**
   * X64: decode the body of a {@code value} constant (universe tag 13) as plutus does. Its {@code
   * Flat} instance encodes the nested map itself, with no type tags: a flat list (a 1 bit before
   * each element, a 0 bit after the last) of currencies, each a currency symbol (a byte string)
   * followed by a flat list of (token name, quantity) pairs, the quantity a zigzag integer.
   * Decoding reads the keys and quantities with their own checks and builds the Value through
   * {@code buildValueWith}, which refuses what is not canonical (plutus 1.68.0.0 {@code
   * plutus-core/plutus-core/src/PlutusCore/Value.hs:217-228}, {@code :564-621}; the same at
   * 1.63.0.0 {@code :209-220}, {@code :549-606} and 1.71.0.0 {@code :229-240}, {@code :692-757}).
   * The ledger's script decoder admits the constant in every language at every protocol version: it
   * bounds only the size of a constant's type from protocol version 11 ({@code
   * plutus-ledger-api/src/PlutusLedgerApi/Common/SerialisedScript.hs:195-239}, identical at
   * 1.68.0.0 and 1.63.0.0). The Value decode refuses:
   *
   * <ul>
   *   <li>a key longer than 32 bytes ({@code instance Flat K}, {@code :97-103});
   *   <li>a quantity outside [-2^127, 2^127-1] ({@code instance Flat Quantity}, {@code :131-139});
   *   <li>currency symbols not strictly ascending, token names of one currency not strictly
   *       ascending (byte order, a shorter prefix first: the {@code Ord} of {@code ByteString});
   *   <li>a currency with no tokens, and a zero quantity.
   * </ul>
   *
   * <p>Any of these fails the decode, so the script does not deserialise. bean used to read a
   * nested typed constant here, which neither reads upstream's bytes nor checks the Value.
   */
  private static UplcAst.Const decodeValue(FlatReader r) {
    var assets = UplcAst.Const.ValueValue.newOwnedOuter();
    byte[] previousCurrency = null;
    while (r.readBit() == 1) {
      byte[] currency = decodeValueKey(r);
      if (previousCurrency != null
          && java.util.Arrays.compareUnsigned(previousCurrency, currency) >= 0) {
        throw new IllegalArgumentException("flat: Value currency symbols not strictly ascending");
      }
      previousCurrency = currency;
      var tokens = new java.util.TreeMap<String, BigInteger>();
      byte[] previousToken = null;
      while (r.readBit() == 1) {
        byte[] token = decodeValueKey(r);
        BigInteger quantity = decodeZigzag(r);
        if (quantity.compareTo(VALUE_QUANTITY_MIN) < 0
            || quantity.compareTo(VALUE_QUANTITY_MAX) > 0) {
          throw new IllegalArgumentException(
              "flat: Value quantity out of signed 128-bit integer bounds: " + quantity);
        }
        if (previousToken != null && java.util.Arrays.compareUnsigned(previousToken, token) >= 0) {
          throw new IllegalArgumentException("flat: Value token names not strictly ascending");
        }
        if (quantity.signum() == 0) {
          throw new IllegalArgumentException("flat: Value zero quantity");
        }
        previousToken = token;
        tokens.put(java.util.HexFormat.of().formatHex(token), quantity);
      }
      if (tokens.isEmpty()) {
        throw new IllegalArgumentException("flat: Value empty inner map");
      }
      assets.put(java.util.HexFormat.of().formatHex(currency), tokens);
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  /** A Value key: a flat byte string of at most {@link #VALUE_MAX_KEY_LENGTH} bytes. */
  private static byte[] decodeValueKey(FlatReader r) {
    byte[] key = readChunkedBytes(r);
    if (key.length > VALUE_MAX_KEY_LENGTH) {
      throw new IllegalArgumentException("flat: invalid Value key of " + key.length + " bytes");
    }
    return key;
  }

  /** Decode a zigzag-encoded integer: positive n → 2n, negative n → -2n-1. */
  private static BigInteger decodeZigzag(FlatReader r) {
    BigInteger encoded = r.readNatural();
    if (encoded.bitLength() <= 63) {
      // Fits a signed long: decode with shifts instead of BigInteger arithmetic.
      long e = encoded.longValue();
      return BigInteger.valueOf((e >>> 1) ^ -(e & 1L));
    }
    // zigzag: if even → n/2, if odd → -(n+1)/2
    if (encoded.testBit(0)) {
      // odd → negative
      return encoded.add(BigInteger.ONE).negate().shiftRight(1);
    } else {
      return encoded.shiftRight(1);
    }
  }

  // ---- Builtin --------------------------------------------------------------

  private static int decodeBuiltinIndex(FlatReader r) {
    // Builtins: exactly 7 bits, no escape. Upstream plutus-core decodes the tag with
    // `decodeBuiltin = dBEBits8 builtinTagWidth` (`builtinTagWidth = 7`), so tag 127 is a decode
    // failure there — while the removed `127 + r.readNaturalLong()` escape additionally overflowed
    // signed 64-bit `long` (a 63-bit natural `N = 2^63 - 127 + k` wrapped to `Long.MIN_VALUE + k`
    // and narrowed to a valid index `k`). Resolve the raw 7-bit tag directly.
    int tag = r.readBits(7);
    int idx = tag;
    // U-3: reject a builtin tag that is not a canonical DefaultFun at DECODE (cardano-node rejects
    // an unknown/unavailable builtin tag at script deserialization). This throws for the
    // non-canonical sentinel-tagged *_AGGREGATE helpers (≥200) and any unassigned tag, so a flat
    // script can never run an uncosted, network-rejected builtin.
    UplcAst.BuiltinFunction fn = UplcAst.BuiltinFunction.byIndex(idx);
    // A-MED-26: a canonical tag is not enough — the builtin must also be ENABLED for this script's
    // Plutus ledger language at this protocol version. cardano-node checks exactly this inside
    // script deserialisation (PlutusLedgerApi.Common.SerialisedScript.scriptCBORDecoder's
    // `checkBuiltin` over `builtinsAvailableIn ll pv`), making it a PHASE-1 rejection: a PlutusV1
    // script naming serialiseData (batch 2, PlutusV1-only from PV11) or a BLS builtin never reaches
    // evaluation on the network at all. Ungated, bean decoded and evaluated such a script and could
    // report the transaction VALID. See BuiltinAvailability for the pinned upstream table.
    if (r.language != null && !BuiltinAvailability.isAvailable(fn, r.language, r.protocolMajor)) {
      throw new IllegalArgumentException(
          "flat: builtin "
              + fn
              + " (tag "
              + idx
              + ") is not available in language "
              + r.language
              + " at protocol version "
              + r.protocolMajor);
    }
    return idx;
  }

  // ---- Term list ------------------------------------------------------------

  private static List<UplcAst.Term> decodeTermList(FlatReader r) {
    // Lists in flat format use nil/cons encoding:
    //   nil  = 1 bit (0 followed by nothing → actually just tag 6? No.)
    // Actually: lists are encoded as a sequence with a "more" bit:
    //   hasMore (1 bit) ‖ if hasMore: term ‖ rest
    List<UplcAst.Term> terms = new ArrayList<>();
    while (true) {
      int more = r.readBit();
      if (more == 0) break;
      terms.add(decodeTerm(r));
    }
    return terms;
  }

  /**
   * Decode a case-branch list: the ordinary cons-bit term list, but assigning each branch its
   * positional constr tag inline (branch {@code i} handles constr tag {@code i}) instead of
   * materialising an intermediate term list and re-tagging it afterwards.
   */
  static final class PositionalBranches extends ArrayList<UplcAst.Term.Branch> {}

  private static List<UplcAst.Term.Branch> decodeCaseBranches(FlatReader r) {
    PositionalBranches branches = new PositionalBranches();
    int tag = 0;
    while (true) {
      int more = r.readBit();
      if (more == 0) break;
      branches.add(new UplcAst.Term.Branch(tag++, List.of(), decodeTerm(r)));
    }
    return branches;
  }
}
